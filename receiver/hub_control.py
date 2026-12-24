"""
Hub side of the Groove CamLink control channel (see ../PROTOCOL.md).
  * ControlServer  – accepts phones that dial the hub (TCP 8765)
  * CamLink        – one per camera: holds the live session (either direction), telemetry, clock sync, commands
"""
import json
import socket
import threading
import time


def now_us():
    return int(time.time() * 1_000_000)


class Session:
    def __init__(self, sock, addr, kind):
        self.sock, self.addr, self.kind = sock, addr, kind        # kind: "in" (phone dialled us) / "out" (we dialled)
        self.closed = False
        self._lock = threading.Lock()
        self._buf = b""
        self.pongs = {}
        self.sock.settimeout(1.0)
        try:
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

    def send(self, obj):
        if self.closed:
            return False
        data = (json.dumps(obj, separators=(",", ":")) + "\n").encode()
        try:
            with self._lock:
                self.sock.sendall(data)
            return True
        except OSError:
            self.close()
            return False

    def close(self):
        self.closed = True
        try:
            self.sock.close()
        except OSError:
            pass

    def read(self, idle_timeout=None):
        """yield decoded JSON objects until the socket closes"""
        last = time.time()
        while not self.closed:
            try:
                chunk = self.sock.recv(65536)
                if not chunk:
                    break
                last = time.time()
            except socket.timeout:
                if idle_timeout and time.time() - last > idle_timeout:
                    break
                continue
            except OSError:
                break
            self._buf += chunk
            while b"\n" in self._buf:
                line, self._buf = self._buf.split(b"\n", 1)
                if line.strip():
                    try:
                        yield json.loads(line.decode("utf-8", "replace"))
                    except ValueError:
                        pass
        self.close()


class CamLink:
    def __init__(self, name, pin, epoch_us, dial=None, log=print):
        self.name, self.pin, self.epoch_us, self.dial, self.log = name, pin, epoch_us, dial, log
        self.session = None
        self.hello = {}
        self.tel = {}
        self.tel_at = 0.0
        self.peer_ip = None
        self.offset_us = None
        self.rtt_ms = None
        self.err = ""
        self._pid = 0
        self._stop = False
        self._lock = threading.Lock()

    def start(self):
        """call once the owner is fully constructed (the dial callback may use it)"""
        if self.dial:
            threading.Thread(target=self._dial_loop, daemon=True).start()

    # ---- state
    def alive(self):
        return self.session is not None and not self.session.closed

    def connected(self):
        return self.alive() and time.time() - self.tel_at < 5

    def stop(self):
        self._stop = True
        if self.session:
            self.session.close()

    # ---- sessions
    def attach(self, s, first=None):
        with self._lock:
            old = self.session
            self.session = s
        if old and old is not s:
            old.close()
        self.peer_ip = s.addr[0] if s.kind == "in" or not self.peer_ip else self.peer_ip
        threading.Thread(target=self._reader, args=(s, first), daemon=True).start()

    def _reader(self, s, first):
        try:
            if first:
                self._handle(s, first)
            for m in s.read(idle_timeout=15):
                self._handle(s, m)
        finally:
            s.close()

    def _handle(self, s, m):
        t = m.get("t")
        if t == "hello":
            self.hello = m
            self.err = ""
            threading.Thread(target=self._sync_loop, args=(s,), daemon=True).start()
        elif t == "tel":
            self.tel, self.tel_at = m, time.time()
        elif t == "pong":
            ev = s.pongs.get(m.get("id"))
            if ev:
                ev["t1"], ev["phone_us"] = now_us(), m.get("phone_us")
                ev["e"].set()
        elif t == "err":
            self.err = str(m.get("msg", ""))

    def _sync_loop(self, s):
        first = True
        while not s.closed and not self._stop and self.session is s:
            best = None
            for _ in range(8):
                self._pid += 1
                pid = self._pid
                ev = {"e": threading.Event()}
                s.pongs[pid] = ev
                t0 = now_us()
                if not s.send({"t": "ping", "id": pid}):
                    return
                if ev["e"].wait(1.0) and ev.get("phone_us") is not None:
                    rtt = ev["t1"] - t0
                    off = (t0 + ev["t1"]) // 2 - int(ev["phone_us"])
                    if best is None or rtt < best[0]:
                        best = (rtt, off)
                s.pongs.pop(pid, None)
                time.sleep(0.05)
            if best:
                self.rtt_ms, self.offset_us = best[0] / 1000.0, best[1]
                s.send({"t": "clock", "offset_us": best[1], "epoch_us": self.epoch_us})
            for _ in range(60 if not first else 30):      # re-measure every 30-60 s
                if s.closed or self._stop:
                    return
                time.sleep(1)
            first = False

    def _dial_loop(self):
        while not self._stop:
            try:
                tgt = self.dial() if not self.alive() else None
            except Exception:
                tgt = None
            if tgt:
                try:
                    sock = socket.create_connection(tgt, timeout=3)
                    s = Session(sock, tgt, "out")
                    s.send({"t": "hello", "pin": self.pin, "hub": "groove-hub"})
                    self.attach(s)
                except OSError:
                    pass
            for _ in range(20):
                if self._stop:
                    return
                time.sleep(0.1)

    # ---- commands
    def send_set(self, **kw):
        s = self.session
        if s and not s.closed:
            return s.send({"t": "set", **kw})
        return False


class ControlServer:
    """Phones that dial the hub: first message must be `hello` with the camera name."""

    def __init__(self, port, pin, find_link, on_unknown=None, log=print):
        self.pin, self.find_link, self.on_unknown, self.log = pin, find_link, on_unknown, log
        self.srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("0.0.0.0", port))
        self.srv.listen(16)
        threading.Thread(target=self._loop, daemon=True).start()

    def _loop(self):
        while True:
            try:
                c, addr = self.srv.accept()
            except OSError:
                return
            threading.Thread(target=self._accept, args=(c, addr), daemon=True).start()

    def _accept(self, c, addr):
        s = Session(c, addr, "in")
        first = None
        t0 = time.time()
        for m in s.read(idle_timeout=5):
            first = m
            break
        if not first or first.get("t") != "hello":
            s.close()
            return
        if self.pin and str(first.get("pin", "")) != self.pin:
            s.send({"t": "err", "msg": "bad pin"})
            s.close()
            return
        link = self.find_link(str(first.get("name", "")))
        if link is None:
            added = False
            if self.on_unknown:
                try:
                    added = bool(self.on_unknown(str(first.get("name", "")), addr[0], first))
                except Exception as e:  # noqa
                    self.log("auto-add failed:", e)
            link = self.find_link(str(first.get("name", ""))) if added else None
            if link is None:
                s.send({"t": "err", "msg": "unknown camera name – add it in the hub"})
                s.close()
                return
        link.attach(s, first)
