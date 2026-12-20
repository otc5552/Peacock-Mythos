import json, http.server

class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        n = int(self.headers.get('content-length', 0))
        body = json.loads(self.rfile.read(n) or b'{}')
        msgs = body.get('messages', [])
        joined = "\n".join(m.get('content', '') for m in msgs)
        n_search = joined.count('نتيجة الأداة web_search')
        n_report = joined.count('نتيجة الأداة write_report')
        if n_report >= 1:
            out = "خلصت. كتبت التقرير في مجلد العمل على اللابتوب، وده ملخص اللي لقيته: Muse وكيل شخصي من ميتا بيشتغل بالشات والواتساب والصوت، ومش دور-بدور."
        elif n_search >= 1:
            out = ('```json\n{"tool":"write_report","args":{"title":"Muse من ميتا — ملخص",'
                   '"markdown":"## اللي لقيته\\n- Muse وكيل شخصي من ميتا، نزل سبتمبر 2026.\\n'
                   '- بيشتغل من التطبيق وواتساب وبالصوت.\\n- مش دور-بدور: تقدر تبعت كذا رسالة ورا بعض.\\n'
                   '- فيه محادثات جانبية ونشاط وربط وموافقات قبل أي تصرف.\\n\\n'
                   '## المصادر\\n- https://ai.meta.com/muse/\\n- https://www.meta.com/help/superintelligence/1331373868832401/"}}\n```')
        else:
            out = '```json\n{"tool":"web_search","args":{"query":"Meta Muse personal agent features","limit":3}}\n```'
        resp = {"choices": [{"message": {"role": "assistant", "content": out}}]}
        b = json.dumps(resp, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def log_message(self, *a):
        pass

http.server.HTTPServer(('127.0.0.1', 8899), H).serve_forever()
