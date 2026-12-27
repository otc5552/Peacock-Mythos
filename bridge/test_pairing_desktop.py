#!/usr/bin/env python3
"""Pairing/desktop/security-contract tests. Loopback HTTP only, temp state."""
import base64
import importlib.util
import json
import os
import socket
import ssl
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from http.server import ThreadingHTTPServer
from pathlib import Path

TMP = Path(tempfile.mkdtemp(prefix="peacock-pair-"))
os.environ["PEACOCK_MEMORY_DIR"] = str(TMP / "memory")
os.environ["PEACOCK_ECO_DIR"] = str(TMP / "eco")
os.environ["PEACOCK_AGENT_DIR"] = str(TMP / "agent")
os.environ["PEACOCK_SCHEDULER_FILE"] = str(TMP / "agent" / "scheduler.json")
os.environ["PEACOCK_PROJECTS_DIR"] = str(TMP / "projects")
os.environ["PEACOCK_DEVICES_FILE"] = str(TMP / "devices.json")
os.environ["PEACOCK_BRIDGE_TOKEN_FILE"] = str(TMP / "bridge-token")
os.environ["no_proxy"] = "*"
for k in ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY"):
    os.environ.pop(k, None)

import peacock_pairing as pairing
import peacock_agents37 as a37

spec = importlib.util.spec_from_file_location(
    "bridge_pair", os.path.join(os.path.dirname(__file__), "peacock_bridge.py"))
b = importlib.util.module_from_spec(spec)
spec.loader.exec_module(b)
b.LOG = TMP / "audit.log"
b.HOME = TMP / "home"
b.HOME.mkdir(parents=True, exist_ok=True)


class SecurityFixesTest(unittest.TestCase):
    def test_source_agent_approve_grants_nothing(self):
        denied = b.hard_deny("integration_send",
                             {"integration": "gmail", "action": "send_email"},
                             source="agent-approve")
        self.assertIsNotNone(denied)
        self.assertIsNone(b.hard_deny(
            "integration_send", {"integration": "gmail", "action": "send_email"},
            source="whatever", approved=True))
        self.assertIsNotNone(b.hard_deny(
            "integration_delete", {"integration": "gmail", "action": "delete"},
            source="agent-approve", approved=True))  # D needs explicit
        self.assertIsNone(b.hard_deny(
            "integration_delete", {"integration": "gmail", "action": "delete"},
            explicit_approved=True))

    def test_integration_action_ignores_client_source(self):
        code, out = b.integration_action({
            "integration": "gmail", "action": "send_email",
            "args": {"to": "a@b.c"}, "approved": True,
            "source": "agent-approve"})
        # Approved send reaches setup_required (not hard-denied, not fake).
        self.assertEqual(code, 409)
        self.assertEqual(out["status"], "setup_required")

    def test_agents37_client_cannot_preapprove(self):
        coord = a37.Coordinator(
            run_tool=lambda n, a, **kw: "ok",
            classify=lambda n, a: "A",
            permission_check=lambda n, a, **kw: {"allowed": True},
            call_model=lambda m, n, label: {"content": "x"},
            audit=lambda msg: None, stopped=lambda: False,
            state_dir=TMP / "a37")
        code, out = coord.submit({
            "agent": "summarizer", "input": "لخص", "approved": True,
            "explicit_approved": True,
            "args": {"approved": True, "source": "agent-approve"}})
        self.assertEqual(code, 201)
        self.assertFalse(out["task"]["approved"])
        self.assertFalse(out["task"]["explicit_approved"])
        self.assertNotIn("approved", out["task"]["args"])
        self.assertNotIn("source", out["task"]["args"])

    def test_tls_verified(self):
        self.assertEqual(b._SSL_CTX.verify_mode, ssl.CERT_REQUIRED)
        self.assertTrue(b._SSL_CTX.check_hostname)

    def test_android_secret_values_never_returned(self):
        apk = TMP / "fake.apk"
        secret = "supersecretvalue123456"
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("classes.dex",
                       f'api_key="{secret}" https://user:pw123@example.com/x?token=abc123456')
        info = b._apk_info(apk)
        blob = json.dumps(info)
        self.assertNotIn(secret, blob)
        self.assertNotIn("pw123", blob)
        self.assertNotIn("abc123456", blob)
        self.assertTrue(info["secret_like"])
        self.assertTrue(all(s["redacted"] for s in info["secret_like"]))

    def test_events_epoch_and_iso_cursor_forward_paging(self):
        for i in range(5):
            b.emit_event("test", f"حدث {i}")
        page1 = b.events_list(since_epoch=0, limit=2)
        self.assertEqual(len(page1["events"]), 2)
        self.assertTrue(page1["has_more"])
        self.assertIsInstance(page1["next_cursor"], float)
        page2 = b.events_list(since_epoch=page1["next_cursor"], limit=100)
        ids = {e["id"] for e in page1["events"]}
        self.assertFalse(ids & {e["id"] for e in page2["events"]})
        iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(0))
        self.assertGreaterEqual(
            len(b.events_list(since_epoch=iso, limit=100)["events"]), 5)


class PairingTest(unittest.TestCase):
    def test_pair_flow_hash_only_and_revoke(self):
        store = pairing.DeviceStore(TMP / "dev1.json")
        code = store.start_pairing()["code"]
        self.assertNotIn(code.replace("-", ""), (TMP / "dev1.json").read_text())
        bad, _ = store.confirm_pairing("AAAA-AAAA", "phone")
        self.assertEqual(bad, 403)
        ok, out = store.confirm_pairing(code.lower(), "هاتف مصطفى")
        self.assertEqual(ok, 201)
        self.assertTrue(out["ok"] and out["token"] == out["device_token"])
        self.assertEqual(out["device_id"], out["id"])
        self.assertNotIn(out["token"], (TMP / "dev1.json").read_text())
        self.assertIsNotNone(store.verify(out["token"]))
        again, _ = store.confirm_pairing(code, "phone")  # single use
        self.assertEqual(again, 409)
        self.assertEqual(store.revoke(out["device_id"])[0], 200)
        self.assertIsNone(store.verify(out["token"]))

    def test_code_expires_and_attempts_capped(self):
        store = pairing.DeviceStore(TMP / "dev2.json")
        code = store.start_pairing(now=1000)["code"]
        self.assertEqual(store.confirm_pairing(code, "p", now=1000 + 601)[0], 410)
        store.start_pairing()
        for _ in range(pairing.PAIR_MAX_ATTEMPTS):
            store.confirm_pairing("ZZZZ-ZZZZ", "p")
        self.assertEqual(store.confirm_pairing("ZZZZ-ZZZZ", "p")[0], 409)

    def test_upload_safe_and_contract_fields(self):
        code, out = pairing.save_upload(TMP / "up", "../تقرير.txt", "أهلًا".encode())
        self.assertEqual(code, 201)
        self.assertTrue(out["ok"] and out["name"] == out["file_name"] == out["file_id"])
        self.assertEqual(out["size"], out["bytes"])
        self.assertEqual(pairing.save_upload(TMP / "up", "x.exe", b"MZ")[0], 415)
        self.assertEqual(pairing.save_upload(TMP / "up", "x.txt", b"")[0], 400)


class HttpContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), b.H)
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()

    def req(self, method, path, body=None, headers=None, raw=None):
        data = raw if raw is not None else (
            json.dumps(body).encode() if body is not None else None)
        r = urllib.request.Request(
            f"http://127.0.0.1:{self.port}" + urllib.parse.quote(path, safe="/?=&%"), data=data, method=method,
            headers={"Content-Type": "application/json", **(headers or {})})
        try:
            with urllib.request.urlopen(r, timeout=20) as resp:
                return resp.status, resp.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode("utf-8", "replace")

    def test_discover_pair_upload_download_memory_desktop_sse(self):
        code, text = self.req("GET", "/discover")
        d = json.loads(text)
        self.assertEqual(code, 200)
        self.assertTrue(d["ok"] and d["name"] == "Peacock" and d["pairing"])
        self.assertIn("version", d)
        self.assertNotIn("token", json.dumps(
            {k: v for k, v in d.items() if k != "auth_mode"}).lower()
            .replace("pair", ""))

        code, text = self.req("POST", "/pair/start", {})
        pair_code = json.loads(text)["code"]
        code, text = self.req("POST", "/pair", {
            "pairing_code": pair_code, "device_name": "هاتف الاختبار"})
        paired = json.loads(text)
        self.assertEqual(code, 201)
        token = paired["device_token"]
        auth = {"Authorization": "Bearer " + token}

        # multipart upload (field file)
        boundary = "----peacocktest"
        raw = (f"--{boundary}\r\nContent-Disposition: form-data; "
               f'name="file"; filename="note.txt"\r\n'
               "Content-Type: text/plain\r\n\r\nhello upload\r\n"
               f"--{boundary}--\r\n").encode()
        code, text = self.req(
            "POST", "/agent/upload", raw=raw, headers={
                **auth,
                "Content-Type": f"multipart/form-data; boundary={boundary}"})
        up = json.loads(text)
        self.assertEqual(code, 201, text)
        self.assertTrue(up["ok"] and up["size"] == len("hello upload"))

        code, text = self.req("GET", f"/agent/file?name={up['name']}",
                              headers=auth)
        self.assertEqual((code, text), (200, "hello upload"))
        code, text = self.req("GET", f"/agent/download?name={up['name']}",
                              headers=auth)
        self.assertEqual((code, text), (200, "hello upload"))

        # memory add/update/delete aliases
        code, text = self.req("POST", "/memory/add",
                              {"text": "ذكرى اختبار الاقتران", "key": "pair-test"})
        mem = json.loads(text)["memory"]
        code, text = self.req("POST", "/memory/update",
                              {"id": mem["id"], "text": "ذكرى معدلة"})
        self.assertEqual(json.loads(text)["memory"]["text"], "ذكرى معدلة")
        code, text = self.req("GET", "/memory?q=معدلة")
        self.assertTrue(json.loads(text)["hits"])
        code, _ = self.req("POST", "/memory/delete", {"id": mem["id"]})
        self.assertEqual(code, 200)

        # desktop panel: RTL, black/gold, no forbidden UI words
        code, text = self.req("GET", "/desktop")
        self.assertEqual(code, 200)
        self.assertIn('dir="rtl"', text)
        self.assertIn("#050505", text)
        self.assertIn("#d4a020", text)
        for word in ("سيرفر", "لابتوب", "laptop", "server"):
            self.assertNotIn(word, text.lower())
        self.assertNotIn(token, text)

        # devices list has no hashes; revoke works
        code, text = self.req("GET", "/pair/devices", headers=auth)
        devices = json.loads(text)["devices"]
        self.assertTrue(devices)
        self.assertNotIn("token_hash", text)
        code, _ = self.req("POST", "/pair/revoke",
                           {"id": paired["device_id"]}, headers=auth)
        self.assertEqual(code, 200)

        # SSE: progress then final done event, same agent path
        code, text = self.req("POST", "/agent/chat",
                              {"message": "اسمك ايه؟", "stream": True},
                              headers={"Accept": "text/event-stream"})
        self.assertEqual(code, 200)
        self.assertIn('"delta"', text)
        self.assertIn('"done": true', text)

        # body size limit: headers only, server must refuse before reading
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as s:
            s.sendall((f"POST /agent/chat HTTP/1.1\r\nHost: x\r\n"
                       f"Content-Length: {b.MAX_BODY_BYTES + 1}\r\n"
                       "Content-Type: application/json\r\n\r\n").encode())
            resp = s.recv(4096).decode("utf-8", "replace")
        self.assertIn("413", resp.splitlines()[0])

        # events epoch cursor over HTTP
        code, text = self.req("GET", "/agent/events?limit=2&since=0")
        ev = json.loads(text)
        self.assertIn("next_cursor", ev)
        self.assertIsInstance(ev["next_cursor"], float)


if __name__ == "__main__":
    unittest.main(verbosity=2)
