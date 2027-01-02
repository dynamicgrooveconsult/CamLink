"""Tally sources: vMix (HTTP API) and OBS (obs-websocket v5, minimal built-in websocket client)."""
import base64
import hashlib
import json
import os
import socket
import struct
import threading
import time
import urllib.request
import xml.etree.ElementTree as ET


class VmixTally:
    """name -> 'program' / 'preview' by matching input titles that contain the camera name"""

    def __init__(self, host="127.0.0.1", port=8088):
        self.url = f"http://{host}:{port}/api"
        self.ok = False
        self.inputs = {}      # number -> title
        self.active = self.preview = None

    def poll(self, names):
        try:
            xml = urllib.request.urlopen(self.url, timeout=1.5).read()
            root = ET.fromstring(xml)
            self.inputs = {i.get("number"): (i.get("title") or "") + "|" + (i.get("shortTitle") or "")
                           for i in root.iter("input")}
            self.active = (root.findtext("active") or "").strip()
            self.preview = (root.findtext("preview") or "").strip()
            self.ok = True
        except Exception:
            self.ok = False
            return {}
        out = {}
        for n, match in names.items():
            state = "off"
            for num, title in self.inputs.items():
                if match.lower() in title.lower():
                    if num == self.active:
                        state = "program"
                        break
                    if num == self.preview:
                        state = "preview"
            out[n] = state
        return out


class _WS:
    """just enough RFC6455 for obs-websocket (text frames, client side)"""

    def __init__(self, host, port):
        self.s = socket.create_connection((host, port), timeout=3)
        key = base64.b64encode(os.urandom(16)).decode()
        self.s.sendall((f"GET / HTTP/1.1\r\nHost: {host}:{port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: obswebsocket.json\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            c = self.s.recv(1024)
            if not c:
                raise ConnectionError("handshake failed")
            buf += c
        if b" 101 " not in buf.split(b"\r\n")[0]:
            raise ConnectionError("websocket refused")
        self.rest = buf.split(b"\r\n\r\n", 1)[1]

    def send(self, text):
        d = text.encode()
        hdr = bytes([0x81])
        n = len(d)
        mask = os.urandom(4)
        if n < 126:
            hdr += bytes([0x80 | n])
        elif n < 65536:
            hdr += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            hdr += bytes([0x80 | 127]) + struct.pack(">Q", n)
        self.s.sendall(hdr + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(d)))

    def _need(self, n):
        while len(self.rest) < n:
            c = self.s.recv(65536)
            if not c:
                raise ConnectionError("closed")
            self.rest += c
        out, self.rest = self.rest[:n], self.rest[n:]
        return out

    def recv(self):
        while True:
            b0, b1 = self._need(2)
            n = b1 & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._need(2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._need(8))[0]
            payload = self._need(n)
            op = b0 & 0x0F
            if op == 8:
                raise ConnectionError("closed")
            if op == 1:
                return payload.decode()

    def close(self):
        try:
            self.s.close()
        except OSError:
            pass


class ObsTally:
    def __init__(self, host="127.0.0.1", port=4455, password=""):
        self.host, self.port, self.password = host, port, password
        self.ws = None
        self.ok = False
        self._n = 0

    def _connect(self):
        ws = _WS(self.host, self.port)
        hello = json.loads(ws.recv())
        ident = {"op": 1, "d": {"rpcVersion": 1, "eventSubscriptions": 0}}
        auth = hello["d"].get("authentication")
        if auth:
            secret = base64.b64encode(hashlib.sha256((self.password + auth["salt"]).encode()).digest()).decode()
            ident["d"]["authentication"] = base64.b64encode(hashlib.sha256((secret + auth["challenge"]).encode()).digest()).decode()
        ws.send(json.dumps(ident))
        if json.loads(ws.recv()).get("op") != 2:
            raise ConnectionError("OBS identify failed (wrong password?)")
        self.ws = ws

    def _req(self, rtype, data=None):
        self._n += 1
        rid = f"r{self._n}"
        self.ws.send(json.dumps({"op": 6, "d": {"requestType": rtype, "requestId": rid, "requestData": data or {}}}))
        while True:
            m = json.loads(self.ws.recv())
            if m.get("op") == 7 and m["d"].get("requestId") == rid:
                return m["d"]

    def _sources(self, scene):
        r = self._req("GetSceneItemList", {"sceneName": scene})
        if not r["requestStatus"].get("result"):
            return []
        return [i.get("sourceName", "") for i in r["responseData"]["sceneItems"] if i.get("sceneItemEnabled", True)]

    def poll(self, names):
        try:
            if self.ws is None:
                self._connect()
            prog = self._req("GetCurrentProgramScene")["responseData"]["currentProgramSceneName"]
            pv = self._req("GetCurrentPreviewScene")
            prev = pv["responseData"]["currentPreviewSceneName"] if pv["requestStatus"].get("result") else None
            ps = self._sources(prog)
            vs = self._sources(prev) if prev and prev != prog else []
            self.ok = True
        except Exception:
            if self.ws:
                self.ws.close()
            self.ws, self.ok = None, False
            return {}
        out = {}
        for n, match in names.items():
            m = match.lower()
            out[n] = "program" if any(m in s.lower() for s in ps) else "preview" if any(m in s.lower() for s in vs) else "off"
        return out
