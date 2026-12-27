"""Tests for the 37 specialist agents + coordinator (no model, no network)."""
import json
import tempfile
import threading
import time
import unittest
from pathlib import Path

import peacock_agents37 as a37


def make_coord(tmp, tool_out="ok", classify=None, gate=None, model=None):
    calls = []

    def run_tool(name, args, **kw):
        calls.append((name, args))
        return tool_out(name, args) if callable(tool_out) else tool_out

    coord = a37.Coordinator(
        run_tool=run_tool,
        classify=classify or (lambda name, args: "A"),
        permission_check=gate or (lambda name, args, **kw: {"allowed": True}),
        call_model=model or (lambda msgs, n, label: {"content": "تمام", "latency_s": 0.1}),
        audit=lambda msg: None,
        stopped=lambda: False,
        state_dir=Path(tmp),
    )
    return coord, calls


class RegistryTest(unittest.TestCase):
    def test_exactly_37_unique_with_roles(self):
        self.assertEqual(len(a37.AGENTS), 37)
        names = [a["name_ar"] for a in a37.AGENTS.values()]
        self.assertEqual(len(set(names)), 37)
        for required in ("gmail", "github", "internet", "file_inspector",
                         "reviewer", "debugger", "app_builder", "tester",
                         "drive", "calendar", "word", "excel", "powerpoint",
                         "pdf", "android", "desktop", "frontend", "backend",
                         "database", "devops", "security", "memory",
                         "scheduler", "facebook", "messaging", "translator",
                         "marketing", "jobs", "finance", "customer_support"):
            self.assertIn(required, a37.AGENTS)
        for a in a37.AGENTS.values():
            self.assertIn(a["max_level"], "ABC")  # nobody gets D
            self.assertTrue(a["tools"])
            self.assertIn(a["id"], a37.PROBES)

    def test_specialists_dict_keeps_old_aliases(self):
        d = a37.specialists_dict()
        for old in ("researcher", "planner", "executor", "tester",
                    "reviewer", "browser", "integrator", "summarizer"):
            self.assertIn(old, d)


class CoordinatorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()

    def test_every_agent_probe_runs_real_handler(self):
        coord, calls = make_coord(self.tmp)
        results = coord.probe_all()
        self.assertEqual(len(results), 37)
        failed = {k: v for k, v in results.items() if v["status"] != "done"}
        self.assertEqual(failed, {})
        self.assertTrue(calls)  # real bridge tools were invoked

    def test_allowlist_and_ceiling_enforced(self):
        coord, _ = make_coord(self.tmp)
        agent = a37.AGENTS["file_inspector"]  # ceiling A
        task = {"id": "t", "approved": True, "explicit_approved": True}
        with self.assertRaises(PermissionError):
            coord.call_tool(agent, task, "write_file", {})  # not allowlisted
        coord2, _ = make_coord(self.tmp, classify=lambda n, a: "C")
        with self.assertRaises(PermissionError):
            coord2.call_tool(agent, task, "read_file", {})  # above ceiling

    def test_approval_parks_then_approve_runs(self):
        state = {"allowed": False}
        coord, _ = make_coord(
            self.tmp, classify=lambda n, a: "C",
            gate=lambda n, a, **kw: {"allowed": state["allowed"] or kw.get("approved")})
        code, out = coord.submit({"agent": "executor",
                                  "args": {"command": "echo hi"}}, run_now=True)
        self.assertEqual(out["task"]["status"], "blocked_approval")
        state["allowed"] = True
        code, out = coord.approve({"id": out["task"]["id"], "approved": True})
        self.assertEqual(code, 200)
        for _ in range(50):
            if coord.get(out["task"]["id"])["status"] == "done":
                break
            time.sleep(0.05)
        self.assertEqual(coord.get(out["task"]["id"])["status"], "done")

    def test_dependencies_and_priority(self):
        order = []
        coord, _ = make_coord(
            self.tmp,
            tool_out=lambda name, args: order.append(args.get("command")) or "ok")
        code, out = coord.submit_plan({"steps": [
            {"ref": "low", "agent": "tester", "priority": 0,
             "args": {"command": "low"}},
            {"ref": "high", "agent": "tester", "priority": 9,
             "args": {"command": "high"}},
            {"ref": "after", "agent": "tester", "depends_on": ["high"],
             "args": {"command": "after"}},
        ]})
        self.assertEqual(code, 201)
        coord.tick()
        self.assertEqual(order[0], "high")          # priority first
        self.assertLess(order.index("high"), order.index("after"))  # dep order
        self.assertEqual({t["status"] for t in coord.list_tasks()}, {"done"})

    def test_failed_dependency_blocks_dependent(self):
        coord, _ = make_coord(self.tmp, tool_out="error: boom")
        code, out = coord.submit_plan({"steps": [
            {"ref": "a", "agent": "tester", "args": {"command": "x"}},
            {"ref": "b", "agent": "tester", "depends_on": ["a"],
             "args": {"command": "y"}},
        ]})
        coord.tick()
        statuses = sorted(t["status"] for t in coord.list_tasks())
        self.assertEqual(statuses, ["error", "error"])

    def test_write_conflict_serialises_same_project(self):
        running, peak = [], [0]
        lock = threading.Lock()

        def slow_tool(name, args):
            with lock:
                running.append(1)
                peak[0] = max(peak[0], len(running))
            time.sleep(0.15)
            with lock:
                running.pop()
            return "ok"

        coord, _ = make_coord(self.tmp, tool_out=slow_tool)
        for i in range(3):
            coord.submit({"agent": "tester", "project_id": "p1",
                          "mutating": True, "write_paths": ["same.txt"],
                          "args": {"command": f"c{i}"}}, run_now=False)
        coord.tick()
        self.assertEqual(peak[0], 1)  # never two writers together
        self.assertEqual({t["status"] for t in coord.list_tasks()}, {"done"})

    def test_model_calls_serialised(self):
        active, peak = [], [0]
        lock = threading.Lock()

        def model(msgs, n, label):
            with lock:
                active.append(1)
                peak[0] = max(peak[0], len(active))
            time.sleep(0.1)
            with lock:
                active.pop()
            return {"content": "رد", "latency_s": 0.1}

        coord, _ = make_coord(self.tmp, model=model)
        for i in range(3):
            coord.submit({"agent": "summarizer", "input": "نص. جملة تانية.",
                          "use_model": True}, run_now=False)
        coord.tick()
        self.assertEqual(peak[0], 1)
        done = [t for t in coord.list_tasks() if t["status"] == "done"]
        self.assertEqual(len(done), 3)
        self.assertIn("model_reply", done[0]["result"])

    def test_unknown_agent_rejected(self):
        coord, _ = make_coord(self.tmp)
        code, out = coord.submit({"agent": "nope"})
        self.assertEqual(code, 400)

    def test_security_scan_never_leaks_value(self):
        coord, _ = make_coord(self.tmp)
        code, out = coord.submit(
            {"agent": "security",
             "args": {"code": "password = '" + "super" + "-secret-value'\n"}},
            run_now=True)
        blob = json.dumps(out, ensure_ascii=False)
        self.assertNotIn("super-secret-value", blob)
        self.assertEqual(out["task"]["result"]["count"], 1)


if __name__ == "__main__":
    unittest.main()
