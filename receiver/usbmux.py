"""
Tiny usbmuxd client: tunnels a local TCP port to a TCP port inside an iPhone over the USB cable.
Needs Apple's usbmuxd service: on Windows it ships with iTunes / "Apple Devices" app (listens on 127.0.0.1:27015),
on macOS it is built in, on Linux install `usbmuxd`. Set USBMUXD_SOCKET_ADDRESS=host:port to override.
"""
import os
import plistlib
import socket
import struct
import sys
import threading


def _connect_mux():
    addr = os.environ.get("USBMUXD_SOCKET_ADDRESS")
    if addr:
        host, port = addr.rsplit(":", 1)
        return socket.create_connection((host, int(port)), timeout=5)
    if sys.platform.startswith("win"):
        return socket.create_connection(("127.0.0.1", 27015), timeout=5)
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(5)
    s.connect("/var/run/usbmuxd")
    return s


def _recv_exact(s, n):
    buf = b""
    while len(buf) < n:
        chunk = s.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("usbmuxd closed the connection")
        buf += chunk
    return buf


_tag = 0


def _request(s, payload):
    global _tag
    _tag += 1
    body = plistlib.dumps(payload)
    s.sendall(struct.pack("<IIII", 16 + len(body), 1, 8, _tag) + body)
    length, _ver, _typ, _t = struct.unpack("<IIII", _recv_exact(s, 16))
    return plistlib.loads(_recv_exact(s, length - 16))


def list_devices():
    s = _connect_mux()
    try:
        r = _request(s, {"MessageType": "ListDevices", "ClientVersionString": "groove", "ProgName": "groove"})
    finally:
        s.close()
    out = []
    for d in r.get("DeviceList", []):
        p = d.get("Properties", {})
        if p.get("ConnectionType", "USB") == "USB":
            out.append((d["DeviceID"], p.get("SerialNumber", "")))
    return out


def open_tunnel(device_id, port):
    """returns a connected socket whose bytes go straight to <port> inside the phone"""
    s = _connect_mux()
    r = _request(s, {"MessageType": "Connect", "ClientVersionString": "groove", "ProgName": "groove",
                     "DeviceID": device_id, "PortNumber": socket.htons(port)})
    if r.get("Number") != 0:
        s.close()
        raise ConnectionError(f"phone refused connection to port {port} (is the app streaming in Wi-Fi/USB mode?) code={r.get('Number')}")
    s.settimeout(None)
    return s


def _pipe(a, b):
    try:
        while True:
            d = a.recv(65536)
            if not d:
                break
            b.sendall(d)
    except OSError:
        pass
    finally:
        for x in (a, b):
            try:
                x.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            x.close()


def serve_forward(local_port, phone_port, serial=None, log=print):
    """Listen on 127.0.0.1:local_port; every client is tunnelled to phone_port on the iPhone."""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", local_port))
    srv.listen(4)

    def loop():
        while True:
            c, _ = srv.accept()
            try:
                devs = list_devices()
                if serial:
                    devs = [d for d in devs if d[1] == serial]
                if not devs:
                    raise ConnectionError("no iPhone found on USB (unlock it, tap 'Trust', install iTunes/Apple Devices)")
                t = open_tunnel(devs[0][0], phone_port)
            except Exception as e:  # noqa
                log(f"[usb-ios] {e}")
                c.close()
                continue
            threading.Thread(target=_pipe, args=(c, t), daemon=True).start()
            threading.Thread(target=_pipe, args=(t, c), daemon=True).start()

    threading.Thread(target=loop, daemon=True).start()
    return srv
