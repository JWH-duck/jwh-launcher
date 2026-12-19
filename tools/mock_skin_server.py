"""皮肤站同步探针用的假 Yggdrasil 服务（只跑本机回环，不联网）。

模式由 mode.txt 决定：
  skin  -> profile 里带 SKIN 纹理，指向 /skin.png
  empty -> profile 里 textures 为空（模拟站点撤掉皮肤）
"""
import base64
import json
import os
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.abspath(__file__))
PORT = int(sys.argv[1])
UUID = "aaaaaaaabbbbccccddddeeeeeeeeeeee"


def mode():
    try:
        with open(os.path.join(ROOT, "mode.txt"), "r", encoding="utf-8-sig") as f:
            return f.read().strip() or "skin"
    except OSError:
        return "skin"


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.path.startswith("/api/yggdrasil/sessionserver/session/minecraft/profile/"):
            m = mode()
            textures = {}
            if m == "skin":
                textures = {"SKIN": {"url": "http://127.0.0.1:%d/skin.png" % PORT}}
            payload = {
                "timestamp": 1797636947648,
                "profileId": UUID,
                "profileName": "test",
                "textures": textures,
            }
            body = json.dumps({
                "id": UUID,
                "name": "test",
                "properties": [{
                    "name": "textures",
                    "value": base64.b64encode(json.dumps(payload).encode("utf-8")).decode("ascii"),
                }],
            }).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/skin.png"):
            with open(os.path.join(ROOT, "new-skin.png"), "rb") as f:
                body = f.read()
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(404)
        self.end_headers()


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
