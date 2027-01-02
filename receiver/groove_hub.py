#!/usr/bin/env python3
"""
Groove CamLink HUB – run many phones (Android + iPhone) as separate cameras, control them remotely.

    python groove_hub.py                       # uses ~/.groove-camlink/cameras.json (Windows: %APPDATA%\\GrooveCamLink)
    python groove_hub.py --config cameras.json
    python groove_hub.py --quick "Wide=wifi:192.168.1.50  Side=usb-ios  Roof=srt-listen:9100"

Camera in slot i:  OBS/vMix  udp://127.0.0.1:(9000+10*i)   |   SRT  srt://127.0.0.1:(9003+10*i)   (both include the camera's delay)
Dashboard: http://127.0.0.1:8080  – thumbnails, light/zoom/exposure/lens/record, tally, latency + auto-align, QR pairing,
add/remove cameras. Phones dial the hub's control port (default 8765); the hub dials phones on 5001.
"""
import argparse
import json
import os
import socket
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, urlparse

FROZEN = getattr(sys, "frozen", False)
HERE = os.path.dirname(sys.executable) if FROZEN else os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

if FROZEN and len(sys.argv) > 1 and sys.argv[1] == "--receiver":       # packaged exe doubles as the per-camera receiver
    import groove_receiver
    groove_receiver.main(sys.argv[2:])
    sys.exit(0)

import usbmux  # noqa: E402
from groove_receiver import find_tool  # noqa: E402
from hub_control import CamLink, ControlServer, now_us  # noqa: E402
from hub_relay import DelayRelay  # noqa: E402
from hub_tally import ObsTally, VmixTally  # noqa: E402

BASE_PORT = 9000
APP_DIR = os.path.join(os.environ.get("APPDATA") or os.path.expanduser("~"), "GrooveCamLink" if os.name == "nt" else ".groove-camlink")
STATE_DIR = os.path.join(APP_DIR, "state")
METHODS = ["wifi", "usb", "usb-ios", "srt-listen", "srt-call", "bonded"]


def lan_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except OSError:
        return "127.0.0.1"


def lan_ips():
    """Every usable IPv4 address of this PC (best guess first) so the phone can be pointed at the right one."""
    out = []
    first = lan_ip()
    if first and first != "127.0.0.1":
        out.append(first)
    try:
        for ai in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = ai[4][0]
            if ip not in out and not ip.startswith(("127.", "169.254.")):
                out.append(ip)
    except OSError:
        pass
    return out or ["127.0.0.1"]


def parse_quick(text):
    cams = []
    for item in text.split():
        name, _, spec = item.partition("=")
        method, _, arg = spec.partition(":")
        c = {"name": name, "method": method}
        if method in ("wifi", "srt-call"):
            if arg:
                c["phone"] = arg
        elif arg:
            c["port"] = int(arg)
        cams.append(c)
    return cams


class Camera:
    def __init__(self, hub, slot, cfg):
        self.hub, self.slot, self.cfg = hub, slot, cfg
        self.name = cfg["name"]
        self.base = BASE_PORT + 10 * slot
        self.thumb = os.path.join(STATE_DIR, f"cam{slot}.jpg")
        self.proc = self.srt_proc = None
        self.restarts = 0
        self.proc_args = None
        self.manual_tally = "auto"
        self.auto_tally = "off"
        self._pushed = (None, None)
        self.mbps, self._mark = 0.0, (time.time(), 0)
        self._adb_at = 0.0
        self.ctl_port = 7000 + slot
        if cfg["method"] == "usb-ios":
            usbmux.serve_forward(self.ctl_port, 5001, cfg.get("serial") or None, log=lambda m: None)
        outs = [self.base, self.base + 1, self.base + 2] + ([self.base + 5] if cfg.get("ndi") else [])
        self.relay = DelayRelay(self.base + 4, outs, hub.epoch_us)
        self.relay.delay_ms = int(cfg.get("delay_ms", 0))
        self.link = CamLink(self.name, hub.pin, hub.epoch_us, dial=self.dial_target)
        self.link.start()
        self.ndi = None
        if cfg.get("ndi"):
            from hub_ndi import NdiOut
            self.ndi = NdiOut(self.name, self.base + 5, find_tool("ffmpeg") or "ffmpeg")

    # ---- addressing
    def phone_ip(self):
        return self.cfg.get("phone") or (self.link.peer_ip if self.cfg["method"] in ("wifi", "srt-call") else None)

    def dial_target(self):
        m = self.cfg["method"]
        if m in ("wifi", "srt-call"):
            ip = self.phone_ip()
            return (ip, 5001) if ip else None
        if m == "usb":
            if time.time() - self._adb_at > 10:
                self._adb_at = time.time()
                adb = find_tool("adb")
                if adb:
                    sel = ["-s", self.cfg["serial"]] if self.cfg.get("serial") else []
                    subprocess.run([adb] + sel + ["forward", f"tcp:{self.ctl_port}", "tcp:5001"], capture_output=True, timeout=10)
            return ("127.0.0.1", self.ctl_port)
        if m == "usb-ios":
            return ("127.0.0.1", self.ctl_port)
        return None                                                   # srt-listen / bonded: the phone dials the hub

    # ---- receiver process
    def receiver_args(self):
        c, m = self.cfg, self.cfg["method"]
        a = [m, "--udp-out", str(self.base + 4)]
        port = int(c.get("port", {"srt-listen": 9100 + self.slot, "bonded": 5000 + 2 * self.slot}.get(m, 5000)))
        a += ["--port", str(port)]
        if m in ("wifi", "srt-call"):
            a += ["--phone", self.phone_ip()]
        if m in ("usb", "usb-ios"):
            a += ["--local-port", str(c.get("local_port", 6000 + self.slot))]
            if c.get("serial"):
                a += ["--serial", c["serial"]]
        for k, f in (("latency", "--latency"), ("passphrase", "--passphrase"), ("streamid", "--streamid")):
            if c.get(k):
                a += [f, str(c[k])]
        if int(c.get("audio_delay_ms", 0)) > 0:
            a += ["--audio-delay-ms", str(int(c["audio_delay_ms"]))]
        if c.get("vcam"):
            a += ["--vcam", "--vcam-size", c.get("vcam_size", "1920x1080"), "--vcam-fps", str(c.get("vcam_fps", 30))]
            if c.get("vcam_device"):
                a += ["--vcam-device", c["vcam_device"]]
        return a

    def ensure_running(self):
        if self.cfg["method"] in ("wifi", "srt-call") and not self.phone_ip():
            return "unpaired"
        args = self.receiver_args()
        if self.proc is not None and self.proc.poll() is None and args != self.proc_args:
            self.proc.terminate()                                      # settings changed -> restart
            self.proc.wait(timeout=5)
        if self.proc is None or self.proc.poll() is not None:
            if self.proc is not None:
                self.restarts += 1
                time.sleep(0.5)
            cmd = ([sys.executable, "--receiver"] if FROZEN else [sys.executable, "-u", os.path.join(HERE, "groove_receiver.py")]) + args
            self.proc, self.proc_args = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL), args
        if self.cfg.get("srt_out", True) and (self.srt_proc is None or self.srt_proc.poll() is not None):
            ff = find_tool("ffmpeg")
            if ff:
                self.srt_proc = subprocess.Popen(
                    [ff, "-hide_banner", "-loglevel", "error", "-nostats", "-fflags", "+nobuffer", "-probesize", "3000000", "-analyzeduration", "3000000",
                     "-i", f"udp://127.0.0.1:{self.base + 2}?fifo_size=5000000&overrun_nonfatal=1", "-map", "0", "-c", "copy", "-f", "mpegts",
                     f"srt://0.0.0.0:{self.base + 3}?mode=listener&transtype=live&latency=200000"],
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        r = self.relay
        return "live" if time.time() - r.last_rx < 3 else "waiting"

    def tick(self, state):
        now = time.time()
        t0, b0 = self._mark
        if now - t0 >= 1.5:
            self.mbps = (self.relay.rx_bytes - b0) * 8 / (now - t0) / 1e6
            self._mark = (now, self.relay.rx_bytes)
        eff = self.effective_tally()
        sid = id(self.link.session)
        if self.link.alive() and self._pushed != (eff, sid):
            if self.link.send_set(tally=eff):
                self._pushed = (eff, sid)

    def effective_tally(self):
        return self.auto_tally if self.manual_tally == "auto" else self.manual_tally

    # ---- live preview feed for the dashboard (continuous MJPEG, ~12 fps) ------------------------------
    def pv_alive(self):
        t = getattr(self, "_pv_thread", None)
        return t is not None and t.is_alive()

    def start_preview(self):
        self.jpeg, self.jpeg_seq = None, 0
        self.pv_cond = getattr(self, "pv_cond", None) or threading.Condition()
        self._pv_thread = threading.Thread(target=self._pv_run, daemon=True)
        self._pv_thread.start()

    def _pv_run(self):
        ff = find_tool("ffmpeg")
        if not ff:
            return
        flags = 0x08000000 if os.name == "nt" else 0          # no console window
        while not self.hub.stop_evt.is_set() and self.hub.state.get(self.name) == "live":
            cmd = [ff, "-v", "quiet", "-fflags", "nobuffer", "-flags", "low_delay", "-probesize", "300000", "-analyzeduration", "200000",
                   "-i", f"udp://127.0.0.1:{self.base + 1}?timeout=4000000&fifo_size=4000000&overrun_nonfatal=1",
                   "-an", "-vf", "fps=12,scale=640:-2", "-q:v", "6", "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1"]
            p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, creationflags=flags)
            buf = b""
            try:
                while not self.hub.stop_evt.is_set():
                    chunk = p.stdout.read1(65536)
                    if not chunk:
                        break
                    buf += chunk
                    while True:
                        a = buf.find(b"\xff\xd8")
                        if a < 0:
                            buf = b""
                            break
                        b = buf.find(b"\xff\xd9", a + 2)
                        if b < 0:
                            buf = buf[a:]
                            break
                        frame, buf = buf[a:b + 2], buf[b + 2:]
                        with self.pv_cond:
                            self.jpeg = frame
                            self.jpeg_seq += 1
                            self.pv_cond.notify_all()
            except Exception:  # noqa
                pass
            finally:
                try:
                    p.kill()
                except Exception:  # noqa
                    pass
            time.sleep(0.8)

    def snapshot(self):
        ff = find_tool("ffmpeg")
        if not ff:
            return
        tmp = self.thumb + ".tmp.jpg"
        subprocess.run([ff, "-v", "quiet", "-fflags", "nobuffer", "-probesize", "2000000", "-analyzeduration", "1500000",
                        "-i", f"udp://127.0.0.1:{self.base + 1}?timeout=4000000&fifo_size=2000000&overrun_nonfatal=1",
                        "-skip_frame", "nokey", "-an", "-frames:v", "1", "-vf", "scale=480:-2", "-y", tmp],
                       timeout=12, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if os.path.exists(tmp):
            os.replace(tmp, self.thumb)

    def stop(self):
        self.link.stop()
        self.relay.stop()
        if self.ndi:
            self.ndi.stop()
        for p in (self.proc, self.srt_proc):
            if p and p.poll() is None:
                p.terminate()

    def pair_url(self):
        m = self.cfg["method"]
        mode = {"wifi": "tcp", "usb": "tcp", "usb-ios": "tcp", "srt-listen": "srt-caller", "srt-call": "srt-listener", "bonded": "bonded"}[m]
        port = {"srt-listen": 9100 + self.slot, "bonded": 5000 + 2 * self.slot}.get(m, 5000)
        port = int(self.cfg.get("port", port))
        q = {"name": self.name, "mode": mode, "host": self.hub.host_ip, "port": port, "ctl": self.hub.ctl_port}
        if self.cfg.get("latency"):
            q["latency"] = self.cfg["latency"]
        if self.cfg.get("passphrase"):
            q["pass"] = self.cfg["passphrase"]
        if self.hub.pin:
            q["pin"] = self.hub.pin
        return "groove://pair?" + "&".join(f"{k}={quote(str(v), safe='')}" for k, v in q.items())

    def api(self, state):
        t, h, c = self.link.tel, self.link.hello, self.cfg
        lat = self.relay.latency_ms
        return {
            "slot": self.slot, "name": self.name, "method": c["method"], "state": state, "mbps": round(self.mbps, 1),
            "restarts": self.restarts, "udp": f"udp://127.0.0.1:{self.base}", "srt": f"srt://127.0.0.1:{self.base + 3}",
            "vcam": bool(c.get("vcam")), "ndi": (self.ndi.status if self.ndi else None),
            "ctl": {"connected": self.link.connected(), "platform": h.get("platform"), "rtt_ms": None if self.link.rtt_ms is None else round(self.link.rtt_ms, 1),
                    "err": self.link.err, "cams": h.get("cams", []), "res": h.get("res"), "fps": h.get("fps")},
            "tel": {k: t.get(k) for k in ("app", "frame", "battery", "charging", "temp_c", "thermal", "torch", "zoom", "ev", "lock", "mute", "rec", "rec_mb",
                                            "lens", "bitrate_kbps", "fps", "clock_synced")} if self.link.connected() else {},
            "latency_ms": None if lat is None else round(lat), "delay_ms": self.relay.delay_ms, "audio_delay_ms": int(c.get("audio_delay_ms", 0)),
            "tally": {"effective": self.effective_tally(), "manual": self.manual_tally, "auto": self.auto_tally},
        }


class Hub:
    def __init__(self, config_path, cams_cfg, pin="", ctl_port=8765, host_ip=None, tally_cfg=None):
        os.makedirs(STATE_DIR, exist_ok=True)
        self.config_path, self.pin, self.ctl_port = config_path, pin, ctl_port
        self.host_ip = host_ip or lan_ip()
        self.epoch_us = now_us()
        self.cams, self.state, self.unassigned = [], {}, {}
        self.lock = threading.RLock()
        self.stop_evt = threading.Event()
        self.tally_cfg = tally_cfg or {}
        self.vmix = VmixTally(self.tally_cfg["vmix"].get("host", "127.0.0.1"), self.tally_cfg["vmix"].get("port", 8088)) if "vmix" in self.tally_cfg else None
        o = self.tally_cfg.get("obs")
        self.obs = ObsTally(o.get("host", "127.0.0.1"), o.get("port", 4455), o.get("password", "")) if o else None
        for c in cams_cfg:
            self._add(c)
        self.server = ControlServer(ctl_port, pin, self.find_link, self._unknown)

    # ---- cameras
    def _add(self, cfg):
        with self.lock:
            used = {c.slot for c in self.cams}
            slot = cfg.get("slot")
            if slot is None or slot in used:
                slot = next(i for i in range(100) if i not in used)
            cfg["slot"] = slot
            cfg.setdefault("name", f"Cam{slot + 1}")
            cam = Camera(self, slot, cfg)
            self.cams.append(cam)
            return cam

    def add_camera(self, cfg):
        if cfg.get("method") not in METHODS:
            raise ValueError("unknown method")
        if any(c.name.lower() == cfg["name"].lower() for c in self.cams):
            raise ValueError("a camera with that name exists")
        cam = self._add(cfg)
        self.save()
        return cam

    def remove_camera(self, name):
        with self.lock:
            for c in list(self.cams):
                if c.name == name:
                    c.stop()
                    self.cams.remove(c)
        self.save()

    def cam(self, name):
        return next((c for c in self.cams if c.name == name), None)

    def find_link(self, name):
        c = next((c for c in self.cams if c.name.lower() == name.lower()), None)
        return c.link if c else None

    def _unknown(self, name, ip, hello):
        """A phone we have never seen says hello: add it automatically so pairing "just works"."""
        self.unassigned[name] = {"ip": ip, "platform": hello.get("platform"), "at": time.time()}
        name = "".join(ch for ch in (name or "").strip() if ch.isalnum() or ch in "-_ ").strip() or f"Cam{len(self.cams) + 1}"
        if self.cam(name):
            return True
        mode = str(hello.get("mode", "tcp"))
        method = {"tcp": "wifi", "srt-listener": "srt-call", "srt-caller": "srt-listen", "bonded": "bonded"}.get(mode, "wifi")
        cfg = {"name": name, "method": method}
        if method in ("wifi", "srt-call"):
            cfg["phone"] = ip
            vp = hello.get("video_port")
            if isinstance(vp, int) and vp != 5000:
                cfg["port"] = vp
        try:
            self.add_camera(cfg)
            self.unassigned.pop(name, None)
            print(f"  + new phone paired: {name} ({method}) from {ip}")
            return True
        except Exception as e:  # noqa
            print("  could not add phone:", e)
            return False

    def new_name(self):
        n = 1
        while self.cam(f"Cam{n}") or f"Cam{n}" in self.unassigned:
            n += 1
        return f"Cam{n}"

    def save(self):
        if not self.config_path:
            return
        os.makedirs(os.path.dirname(os.path.abspath(self.config_path)), exist_ok=True)
        data = {"pin": self.pin, "tally": self.tally_cfg, "cameras": [c.cfg for c in self.cams]}
        with open(self.config_path, "w") as f:
            json.dump(data, f, indent=2)

    # ---- actions
    def align(self):
        lats = {c.name: c.relay.latency_ms for c in self.cams if c.relay.latency_ms is not None and time.time() - c.relay.last_rx < 3}
        if len(lats) < 1:
            return {"ok": False, "error": "no camera has a measured latency (phones must be connected to the hub and streaming)"}
        target = max(lats.values())
        for c in self.cams:
            if c.name in lats:
                c.relay.delay_ms = int(max(0, min(3000, round(target - lats[c.name]))))
                c.cfg["delay_ms"] = c.relay.delay_ms
        self.save()
        return {"ok": True, "target_ms": round(target), "delays": {c.name: c.relay.delay_ms for c in self.cams}}

    # ---- loops
    def run(self):
        threading.Thread(target=self._snap_loop, daemon=True).start()
        threading.Thread(target=self._tally_loop, daemon=True).start()
        while not self.stop_evt.is_set():
            for c in list(self.cams):
                try:
                    self.state[c.name] = c.ensure_running()
                    c.tick(self.state[c.name])
                except Exception as e:  # noqa
                    self.state[c.name] = "error"
            time.sleep(0.5)

    def _snap_loop(self):
        while not self.stop_evt.is_set():
            for c in list(self.cams):
                if self.state.get(c.name) == "live" and not c.pv_alive():
                    try:
                        c.start_preview()
                    except Exception:
                        pass
            time.sleep(1)

    def _tally_loop(self):
        while not self.stop_evt.is_set():
            names = {c.name: c.cfg.get("tally_name") or c.name for c in self.cams}
            merged = {n: "off" for n in names}
            for src in (self.vmix, self.obs):
                if src:
                    for n, v in src.poll(names).items():
                        if v == "program" or (v == "preview" and merged[n] == "off"):
                            merged[n] = v
            for c in self.cams:
                c.auto_tally = merged.get(c.name, "off")
            time.sleep(1)

    def api(self):
        return {"cameras": [c.api(self.state.get(c.name, "starting")) for c in list(self.cams)],
                "hub": {"ip": self.host_ip, "ips": lan_ips(), "ctl_port": self.ctl_port, "pin": bool(self.pin)},
                "tally_src": {"vmix": (self.vmix.ok if self.vmix else None), "obs": (self.obs.ok if self.obs else None)},
                "unassigned": [{"name": n, **v} for n, v in self.unassigned.items() if time.time() - v["at"] < 120]}

    def shutdown(self):
        self.stop_evt.set()
        for c in self.cams:
            c.stop()


PAGE = r"""<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Groove CamLink Hub</title>
<style>
:root{--bg:#0f1115;--card:#181b22;--fg:#e8eaf0;--mut:#8b93a7;--ok:#2ecc71;--wait:#f1c40f;--bad:#e74c3c;--acc:#4f8cff}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:14px system-ui,sans-serif}
header{padding:12px 20px;border-bottom:1px solid #262a35;display:flex;gap:14px;align-items:center;flex-wrap:wrap}
header b{font-size:19px}header .sp{flex:1}
button,select,input{background:#222733;color:var(--fg);border:1px solid #333a4a;border-radius:7px;padding:6px 10px;font:inherit}
button{cursor:pointer}button.on{background:var(--acc);border-color:var(--acc)}button.dng{border-color:#7a2d2d}
#g{display:grid;grid-template-columns:repeat(auto-fill,minmax(340px,1fr));gap:16px;padding:20px}
.c{background:var(--card);border-radius:12px;overflow:hidden;border:3px solid transparent}
.c.program{border-color:var(--bad)}.c.preview{border-color:var(--ok)}
.t{aspect-ratio:16/9;background:#000;position:relative;display:flex;align-items:center;justify-content:center;color:var(--mut)}
.t img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.tl{position:absolute;top:8px;left:8px;font-weight:800;font-size:12px;padding:2px 8px;border-radius:5px;color:#fff;display:none}
.b{padding:12px 14px}.n{font-weight:700;font-size:17px;display:flex;justify-content:space-between;align-items:center}
.s{font-size:12px;padding:2px 9px;border-radius:99px;color:#000;font-weight:700}
.live{background:var(--ok)}.waiting,.unpaired{background:var(--wait)}.restarting,.starting,.error{background:var(--bad)}
.m{color:var(--mut);font-size:12.5px;margin:5px 0}.row{display:flex;gap:6px;align-items:center;margin:7px 0;flex-wrap:wrap}
.row label{color:var(--mut);width:64px;font-size:12.5px}.row input[type=range]{flex:1}.row input[type=number]{width:70px}
code{display:block;background:#10131a;padding:5px 8px;border-radius:6px;margin-top:5px;cursor:pointer;font-size:12px;word-break:break-all}
.off{opacity:.45;pointer-events:none}.warn{color:var(--wait)}.bad{color:var(--bad)}
#add{display:none;padding:0 20px 10px;gap:8px;flex-wrap:wrap}#add.show{display:flex}
</style>
<header><b>Groove CamLink Hub</b><span id=hubinfo class=m></span><span id=tsrc class=m></span><span class=sp></span>
<button id=align title="Delays the faster cameras so all angles match the slowest one">⏱ Align all cameras</button>
<button id=addb>＋ Add camera</button><button id=pairb class=on>📱 Pair a phone (QR)</button></header>
<div id=add><input id=an placeholder="Camera name"><select id=am></select><input id=ap placeholder="Phone IP (Wi-Fi / SRT-call)"><input id=ar placeholder="Port (optional)" size=8><button id=ago>Add</button><span id=un class=m></span></div>
<div id=empty style="display:none;padding:20px;text-align:center"><h2 style="margin:4px">No camera yet</h2><div class=m>Scan this QR with the phone app — the camera shows up here by itself.</div><iframe id=pf src="about:blank" style="width:100%;max-width:520px;height:620px;border:0;background:#0f1115"></iframe></div>
<div id=g></div>
<script>
const $=s=>document.querySelector(s),g=$('#g'),cards={};let t=0;
const post=(u,b)=>fetch(u,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(b)}).then(r=>r.json()).catch(()=>({}));
const cmd=(cam,set)=>post('/api/cmd',{cam,set});
['wifi','usb','usb-ios','srt-listen','srt-call','bonded'].forEach(m=>$('#am').add(new Option(m,m)));
$('#pairb').onclick=()=>window.open('/pair','_blank');
$('#addb').onclick=()=>$('#add').classList.toggle('show');
$('#ago').onclick=async()=>{const r=await post('/api/camera',{name:$('#an').value.trim(),method:$('#am').value,phone:$('#ap').value.trim(),port:$('#ar').value.trim()});if(r.error)alert(r.error);else{$('#an').value='';$('#add').classList.remove('show')}};
$('#align').onclick=async()=>{const r=await post('/api/align',{});alert(r.ok?'Aligned to '+r.target_ms+' ms':r.error)};
function mk(c){const d=document.createElement('div');d.className='c';d.innerHTML=`
<div class=t><span class=ns>no signal</span><img><div class=tl></div></div><div class=b>
<div class=n><span>${c.name}</span><span class=s></span></div><div class=m id=m></div><div class="m" id=tel></div>
<div class=ctl><div class=row><button data-b=torch>💡 Light</button><button data-b=lock>🔒 Lock AE/WB</button><button data-b=mute>🔇 Mute</button><button data-b=record>● Rec</button></div>
<div class=row><label>Zoom</label><input type=range min=1 max=10 step=0.1 value=1 data-r=zoom><span id=zv class=m>1.0x</span></div>
<div class=row><label>Exposure</label><input type=range min=0 max=1 step=0.02 value=0.5 data-r=ev></div>
<div class=row><label>Lens</label><select data-s=lens></select></div></div>
<div class=row><label>Tally</label><select data-s=tally><option value=auto>auto (vMix/OBS)</option><option value=program>ON AIR</option><option value=preview>preview</option><option value=off>off</option></select></div>
<div class=row><label>Delay ms</label><input type=number min=0 max=3000 data-n=delay><label>Audio +ms</label><input type=number min=0 max=500 data-n=adelay></div>
<code data-copy=udp></code><code data-copy=srt></code>
<div class=row><a href="/pair?cam=${encodeURIComponent(c.name)}" target=_blank style="color:var(--acc)">QR pairing</a><span class=sp></span><button class=dng data-rm>Remove</button></div></div>`;
const q=s=>d.querySelector(s);
d.querySelectorAll('[data-b]').forEach(b=>b.onclick=()=>{const k=b.dataset.b,cur=b.classList.contains('on');cmd(c.name,{[k]:!cur})});
d.querySelectorAll('[data-r]').forEach(r=>{r.onchange=()=>cmd(c.name,{[r.dataset.r]:parseFloat(r.value)});r.oninput=()=>{if(r.dataset.r=='zoom')q('#zv').textContent=(+r.value).toFixed(1)+'x'}});
q('[data-s=lens]').onchange=e=>cmd(c.name,{lens:e.target.value});
q('[data-s=tally]').onchange=e=>post('/api/tally',{cam:c.name,state:e.target.value});
q('[data-n=delay]').onchange=e=>post('/api/delay',{cam:c.name,delay_ms:+e.target.value});
q('[data-n=adelay]').onchange=e=>post('/api/audio_delay',{cam:c.name,ms:+e.target.value});
d.querySelectorAll('[data-copy]').forEach(x=>x.onclick=()=>navigator.clipboard.writeText(x.dataset.v||''));
q('[data-rm]').onclick=()=>{if(confirm('Remove '+c.name+'?'))post('/api/camera/delete',{name:c.name})};
return d}
function upd(c){let d=cards[c.name];if(!d){d=cards[c.name]=mk(c);g.appendChild(d)}
const q=s=>d.querySelector(s),act=document.activeElement,T=c.tel||{};
d.className='c '+(c.tally.effective=='program'?'program':c.tally.effective=='preview'?'preview':'');
const tl=q('.tl');tl.style.display=c.tally.effective=='off'?'none':'block';tl.textContent=c.tally.effective=='program'?'ON AIR':'PREVIEW';tl.style.background=c.tally.effective=='program'?'#e74c3c':'#2ecc71';
const st=q('.s');st.textContent=c.state.toUpperCase();st.className='s '+c.state;
const im=q('img');if(c.state=='live'){im.style.display='block';if(im.dataset.on!=c.slot+'|'+(c.restarts||0)){im.dataset.on=c.slot+'|'+(c.restarts||0);setTimeout(()=>{im.src='/mjpeg/'+c.slot+'?'+Date.now()},1500)}q('.ns').style.display='none'}else{im.style.display='none';im.dataset.on='';q('.ns').style.display='';q('.ns').textContent=c.state=='unpaired'?'waiting for the phone to pair':'no signal'}
q('#m').textContent=`${c.method} · ${c.mbps} Mbps`+(c.restarts?` · restarts ${c.restarts}`:'')+(c.latency_ms!=null?` · latency ${c.latency_ms} ms`:'')+(c.ctl.rtt_ms!=null?` · link ${c.ctl.rtt_ms} ms`:'')+(c.ndi?` · NDI ${c.ndi}`:'')+(c.vcam?' · webcam':'');
const th=T.thermal;q('#tel').innerHTML=c.ctl.connected?`📱 ${c.ctl.platform||''}${T.app?' v'+T.app:' (old app - update it)'}${T.frame?' · '+T.frame:''} · 🔋 ${T.battery??'?'}%${T.charging?' ⚡':''} · ${T.temp_c!=null?T.temp_c+'°C':''} <span class="${th=='serious'||th=='critical'?'bad':th=='fair'?'warn':''}">${th||''}</span>${T.rec?` · ● REC ${T.rec_mb} MB`:''}${T.bitrate_kbps?` · ${(T.bitrate_kbps/1000).toFixed(1)} Mbps enc`:''}${T.clock_synced?'':' · <span class=warn>clock not synced</span>'}`:'<span class=warn>phone control not connected</span>'+(c.ctl.err?` (${c.ctl.err})`:'');
q('.ctl').classList.toggle('off',!c.ctl.connected);
d.querySelectorAll('[data-b]').forEach(b=>b.classList.toggle('on',!!T[b.dataset.b==='record'?'rec':b.dataset.b]));
const z=q('[data-r=zoom]');if(act!==z&&T.zoom){z.value=T.zoom;q('#zv').textContent=(+T.zoom).toFixed(1)+'x'}
const e=q('[data-r=ev]');if(act!==e&&T.ev!=null)e.value=T.ev;
const ls=q('[data-s=lens]');if(act!==ls){const want=(c.ctl.cams||[]).map(x=>x.id+'|'+x.label).join(',');if(ls.dataset.k!==want){ls.dataset.k=want;ls.innerHTML=(c.ctl.cams||[]).map(x=>`<option value="${x.id}">${x.label}</option>`).join('')}if(T.lens!=null)ls.value=T.lens}
const ts=q('[data-s=tally]');if(act!==ts)ts.value=c.tally.manual;
const dl=q('[data-n=delay]');if(act!==dl)dl.value=c.delay_ms;const ad=q('[data-n=adelay]');if(act!==ad)ad.value=c.audio_delay_ms;
q('[data-copy=udp]').textContent='OBS/vMix: '+c.udp;q('[data-copy=udp]').dataset.v=c.udp;q('[data-copy=srt]').textContent='SRT (caller): '+c.srt;q('[data-copy=srt]').dataset.v=c.srt}
async function tick(){try{const r=await (await fetch('/api/status')).json();t++;
$('#hubinfo').textContent=`hub ${(r.hub.ips||[r.hub.ip]).join(' / ')} : ${r.hub.ctl_port}`;
const em=$('#empty');if(!r.cameras.length){if(em.style.display=='none'){em.style.display='block';$('#pf').src='/pair?embed=1'}}else em.style.display='none';
$('#tsrc').textContent=['vmix','obs'].filter(k=>r.tally_src[k]!==null).map(k=>k+(r.tally_src[k]?' ✔':' ✖')).join('  ');
$('#un').textContent=r.unassigned.length?'Unknown phones calling: '+r.unassigned.map(u=>u.name).join(', '):'';
const names=r.cameras.map(c=>c.name);Object.keys(cards).forEach(n=>{if(!names.includes(n)){cards[n].remove();delete cards[n]}});
r.cameras.forEach(upd)}catch(e){}}
tick();setInterval(tick,1500);
</script>"""


def generic_pair_url(hub, name, ip=None):
    q = {"name": name, "mode": "tcp", "host": ip or hub.host_ip, "port": 5000, "ctl": hub.ctl_port}
    if hub.pin:
        q["pin"] = hub.pin
    return "groove://pair?" + "&".join(f"{k}={quote(str(v), safe='')}" for k, v in q.items())


def pair_page(url, name, ips=None, cam=None, embed=False):
    qr = None
    try:
        import segno
        qr = segno.make(url, error="m").svg_inline(scale=6, dark="#000", light="#fff")
    except Exception as e:  # noqa
        qr = None
        err = str(e)
    body = qr or f"<p style='color:#000'>QR picture could not be drawn ({'' if qr else err}).<br>Type this into the phone instead:</p>"
    ipl = ""
    if ips and len(ips) > 1:
        q = f"&cam={quote(cam)}" if cam else ""
        ipl = "<p style='color:#8b93a7'>PC has several addresses. Wrong one? " + " · ".join(
            f"<a style='color:#4f8cff' href='?ip={i}{q}'>{i}</a>" for i in ips) + "</p>"
    pad = "padding:8px" if embed else "padding:30px"
    return f"""<!doctype html><meta charset=utf-8><title>Pair {name}</title>
<body style="font:16px system-ui;background:#0f1115;color:#e8eaf0;text-align:center;{pad}">
<h2 style="margin:6px 0">Pair a phone as “{name}”</h2><div style="background:#fff;display:inline-block;padding:12px;border-radius:12px">{body}</div>
<p style="margin:8px 0">On the phone: Groove CamLink → <b>Groove Hub Pairing</b> → <b>Scan pairing QR</b>.<br>The camera appears on this page by itself.</p>{ipl}
<p style="color:#8b93a7;word-break:break-all;font-size:12px">{url}</p>""".encode()


def make_handler(hub):
    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def _send(self, code, ctype, body):
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _json(self, obj, code=200):
            self._send(code, "application/json", json.dumps(obj).encode())

        def do_GET(self):
            u = urlparse(self.path)
            p = u.path
            if p == "/":
                self._send(200, "text/html; charset=utf-8", PAGE.encode())
            elif p == "/api/status":
                self._json(hub.api())
            elif p.startswith("/mjpeg/"):
                try:
                    cam = next(c for c in hub.cams if c.slot == int(p[7:].split(".")[0]))
                except Exception:
                    return self._send(404, "text/plain", b"")
                if not hasattr(cam, "pv_cond"):
                    return self._send(404, "text/plain", b"")
                self.send_response(200)
                self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=gcframe")
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                seq = -1
                try:
                    while not hub.stop_evt.is_set():
                        with cam.pv_cond:
                            cam.pv_cond.wait_for(lambda: cam.jpeg_seq != seq, timeout=5)
                            frame, seq = cam.jpeg, cam.jpeg_seq
                        if frame is None:
                            if hub.state.get(cam.name) != "live":
                                break
                            continue
                        self.wfile.write(b"--gcframe\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(frame) + frame + b"\r\n")
                except Exception:  # noqa
                    pass
            elif p.startswith("/thumb/") and p.endswith(".jpg"):
                try:
                    slot = int(p[7:-4])
                    cam = next(c for c in hub.cams if c.slot == slot)
                    self._send(200, "image/jpeg", open(cam.thumb, "rb").read())
                except Exception:
                    self._send(404, "text/plain", b"")
            elif p == "/pair":
                qs = parse_qs(u.query)
                ip = (qs.get("ip") or [None])[0]
                embed = "embed" in qs
                cam = hub.cam(qs.get("cam", [""])[0])
                if cam:
                    url = cam.pair_url()
                    if ip:
                        url = url.replace(quote(hub.host_ip, safe=""), quote(ip, safe=""))
                    self._send(200, "text/html; charset=utf-8", pair_page(url, cam.name, lan_ips(), cam.name, embed))
                else:
                    name = hub.new_name()
                    self._send(200, "text/html; charset=utf-8",
                               pair_page(generic_pair_url(hub, name, ip), name, lan_ips(), None, embed))
            else:
                self._send(404, "text/plain", b"")

        def do_POST(self):
            try:
                n = int(self.headers.get("Content-Length", 0))
                b = json.loads(self.rfile.read(n) or b"{}")
            except ValueError:
                return self._json({"error": "bad json"}, 400)
            p = self.path
            cam = hub.cam(b.get("cam") or b.get("name") or "")
            try:
                if p == "/api/cmd":
                    allowed = {"torch", "zoom", "ev", "lock", "mute", "record", "lens"}
                    set_ = {k: v for k, v in (b.get("set") or {}).items() if k in allowed}
                    ok = bool(cam and set_ and cam.link.send_set(**set_))
                    return self._json({"ok": ok})
                if p == "/api/tally" and cam:
                    cam.manual_tally = b.get("state", "auto") if b.get("state") in ("auto", "program", "preview", "off") else "auto"
                    return self._json({"ok": True})
                if p == "/api/delay" and cam:
                    cam.relay.delay_ms = int(max(0, min(3000, b.get("delay_ms", 0))))
                    cam.cfg["delay_ms"] = cam.relay.delay_ms
                    hub.save()
                    return self._json({"ok": True})
                if p == "/api/audio_delay" and cam:
                    cam.cfg["audio_delay_ms"] = int(max(0, min(500, b.get("ms", 0))))
                    hub.save()
                    return self._json({"ok": True})
                if p == "/api/align":
                    return self._json(hub.align())
                if p == "/api/camera":
                    name = str(b.get("name", "")).strip()
                    if not name:
                        return self._json({"error": "name required"})
                    cfg = {"name": name, "method": b.get("method", "wifi")}
                    if b.get("phone"):
                        cfg["phone"] = b["phone"]
                    if str(b.get("port", "")).strip().isdigit():
                        cfg["port"] = int(b["port"])
                    hub.add_camera(cfg)
                    return self._json({"ok": True})
                if p == "/api/camera/delete" and cam:
                    hub.remove_camera(cam.name)
                    return self._json({"ok": True})
            except ValueError as e:
                return self._json({"error": str(e)})
            self._json({"error": "not found"}, 404)
    return H


def main():
    ap = argparse.ArgumentParser(description="Groove CamLink multi-camera hub")
    ap.add_argument("--config", default=os.path.join(APP_DIR, "cameras.json"), help="cameras.json (created if missing)")
    ap.add_argument("--quick", help='e.g. "Wide=wifi:192.168.1.50 Side=usb-ios Roof=srt-listen:9100" (not saved)')
    ap.add_argument("--dash-port", type=int, default=8080)
    ap.add_argument("--ctl-port", type=int, default=8765, help="port phones dial for control")
    ap.add_argument("--pin", default=None, help="shared PIN phones must send (also set in the phone app)")
    ap.add_argument("--host-ip", default=None, help="PC address phones should use (default: auto-detected LAN IP)")
    ap.add_argument("--no-browser", action="store_true")
    a = ap.parse_args()

    tally, pin, cams = {}, a.pin or "", []
    cfg_path = a.config
    if a.quick:
        cams, cfg_path = parse_quick(a.quick), None
    elif os.path.exists(cfg_path):
        data = json.load(open(cfg_path))
        cams, tally = data.get("cameras", []), data.get("tally", {})
        pin = a.pin if a.pin is not None else data.get("pin", "")
    hub = Hub(cfg_path, cams, pin, a.ctl_port, a.host_ip, tally)
    srv = ThreadingHTTPServer(("127.0.0.1", a.dash_port), make_handler(hub))
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    url = f"http://127.0.0.1:{a.dash_port}"
    print(f"Groove CamLink Hub – {len(hub.cams)} camera(s). Dashboard: {url}   (phones: {hub.host_ip}:{a.ctl_port})")
    for c in hub.cams:
        print(f"  {c.name:<12} {c.cfg['method']:<11} OBS/vMix source: udp://127.0.0.1:{c.base}")
    if not a.no_browser and not a.quick:
        threading.Timer(1.0, lambda: webbrowser.open(url)).start()
    try:
        hub.run()
    except KeyboardInterrupt:
        pass
    finally:
        hub.shutdown()


if __name__ == "__main__":
    main()
