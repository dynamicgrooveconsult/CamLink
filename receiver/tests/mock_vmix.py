import http.server, sys
active = {"n": "1", "p": "2"}
XML = lambda: f"""<vmix><version>27</version><inputs><input key="a" number="1" type="Capture" title="CamA main"/><input key="b" number="2" type="Capture" title="Cam B wide" shortTitle="CamB"/></inputs><active>{active['n']}</active><preview>{active['p']}</preview></vmix>"""
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self,*a): pass
    def do_GET(self):
        if self.path.startswith("/swap"): active["n"], active["p"] = active["p"], active["n"]; b=b"ok"
        else: b = XML().encode()
        self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
http.server.HTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
