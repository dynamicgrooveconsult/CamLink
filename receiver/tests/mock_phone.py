"""
Mock Groove CamLink phone: speaks the control protocol (PROTOCOL.md) and streams a test pattern whose timestamps follow
the same rule as the real apps (PTS = capture_clock - (epoch - offset) once the hub's `clock` message arrived).
  python mock_phone.py --name CamA --hub 127.0.0.1:8765 --video srt://127.0.0.1:9100 --sim-latency-ms 300
"""
import argparse, json, socket, subprocess, sys, threading, time

ap = argparse.ArgumentParser()
ap.add_argument("--name", required=True)
ap.add_argument("--hub", default="127.0.0.1:8765")
ap.add_argument("--pin", default="")
ap.add_argument("--video", default="")                 # srt://host:port  or  tcp-listen:PORT
ap.add_argument("--sim-latency-ms", type=int, default=0)
ap.add_argument("--serve", type=int, default=0, help="also listen as a control server on this port (hub dials us)")
ap.add_argument("--platform", default="android")
a = ap.parse_args()

t0 = time.monotonic()
def clock_us(): return int((time.monotonic() - t0) * 1e6) + 5_000_000_000      # arbitrary phone clock base
S = {"torch": False, "zoom": 1.0, "ev": 0.5, "lock": False, "mute": False, "rec": False, "lens": "0", "tally": "off"}
CLK = {}
procs = []

def hello():
    return {"t": "hello", "name": a.name, "platform": a.platform, "app": "0.2.0", "pin": a.pin, "video_port": 5000, "mode": "srt-caller",
            "cams": [{"id": "0", "label": "Back main"}, {"id": "1", "label": "Back ultra-wide"}, {"id": "2", "label": "Front"}],
            "res": "1280x720", "fps": 30, "streaming": True}

def start_video():
    if not a.video or procs: return
    # PTS rule from PROTOCOL.md
    origin = CLK["epoch_us"] - CLK["offset_us"] if CLK else clock_us()
    off = (clock_us() - origin) / 1e6 - a.sim_latency_ms / 1000 + 0.1
    base = ["ffmpeg", "-v", "error", "-re", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-bf", "0", "-g", "30", "-c:a", "aac", "-ac", "2",
            "-output_ts_offset", f"{off:.3f}", "-mpegts_copyts", "1", "-muxdelay", "0", "-muxpreload", "0", "-f", "mpegts"]
    if a.video.startswith("srt://"):
        procs.append(subprocess.Popen(base + [a.video + "?mode=caller&latency=200000&transtype=live"]))
    else:
        procs.append(subprocess.Popen(base + [f"tcp://127.0.0.1:{a.video.split(':')[1]}?listen=1"]))

def tel():
    return {"t": "tel", "battery": 87, "charging": False, "temp_c": 33.4, "thermal": "nominal", "torch": S["torch"], "zoom": S["zoom"], "ev": S["ev"],
            "lock": S["lock"], "mute": S["mute"], "rec": S["rec"], "rec_mb": 12.5 if S["rec"] else 0.0, "lens": S["lens"], "bitrate_kbps": 12000, "fps": 30.0,
            "streaming": True, "tally": S["tally"], "clock_synced": bool(CLK)}

def serve(sock):
    send_lock = threading.Lock()
    def send(o):
        with send_lock:
            try: sock.sendall((json.dumps(o) + "\n").encode())
            except OSError: pass
    def ticker():
        while True:
            time.sleep(1); send(tel())
    send(hello())
    threading.Thread(target=ticker, daemon=True).start()
    buf = b""
    while True:
        d = sock.recv(65536)
        if not d: break
        buf += d
        while b"\n" in buf:
            line, buf = buf.split(b"\n", 1)
            m = json.loads(line)
            t = m.get("t")
            if t == "ping": send({"t": "pong", "id": m["id"], "phone_us": clock_us()})
            elif t == "clock":
                first = not CLK
                CLK.update(m)
                if first: start_video()
            elif t == "set":
                for k in ("torch", "zoom", "ev", "lock", "mute", "lens", "tally"):
                    if k in m: S[k] = m[k]
                if "record" in m: S["rec"] = m["record"]
                print("SET", m, flush=True)
            elif t == "err": print("ERR", m, flush=True)
    print("session closed", flush=True)

if a.serve:
    srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); srv.bind(("127.0.0.1", a.serve)); srv.listen(2)
    while True:
        c, _ = srv.accept(); threading.Thread(target=serve, args=(c,), daemon=True).start()
else:
    h, p = a.hub.split(":")
    while True:
        try:
            c = socket.create_connection((h, int(p)), timeout=3); c.settimeout(None); serve(c)
        except OSError as e: print("retry", e, flush=True)
        time.sleep(2)
