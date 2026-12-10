#!/usr/bin/env python3
"""
Groove CamLink PC receiver
===================
Takes the stream from the Groove CamLink phone app and gives it to your streaming software:

  * OBS / vMix / anything with a network source :  udp://127.0.0.1:9000   (default)
  * as a real webcam (Zoom, Teams, browsers, Restream Studio, OBS "Video Capture Device"):
        --vcam        (needs the free "Unity Capture" driver, see README)

Connection methods (pick one):
  wifi        PC connects to the phone over Wi-Fi          groove_receiver.py wifi --phone 192.168.1.50
  usb         USB cable (adb forward) – lowest latency     groove_receiver.py usb
  srt-listen  Phone pushes SRT to this PC                  groove_receiver.py srt-listen --port 9000
  srt-call    PC pulls SRT from the phone                  groove_receiver.py srt-call --phone 192.168.1.50
  usb-ios     iPhone over USB cable (needs iTunes/Apple Devices)  groove_receiver.py usb-ios
  bonded      Phone bonds Wi-Fi + mobile data (SRTLA)      groove_receiver.py bonded --port 5000

Run with no arguments for an interactive menu.
"""
import argparse
import os
import shutil
import signal
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(sys.executable) if getattr(sys, "frozen", False) else os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)


def find_tool(name):
    exe = name + (".exe" if os.name == "nt" else "")
    for cand in (os.path.join(HERE, exe), os.path.join(HERE, "ffmpeg", exe),
                 os.path.join(HERE, "platform-tools", exe)):
        if os.path.exists(cand):
            return cand
    return shutil.which(name)


# --------------------------------------------------------------------------- input builders
def build_input(args):
    """returns (ffmpeg input url, extra input options, optional background object)"""
    lat_us = int(args.latency) * 1000
    pw = f"&passphrase={args.passphrase}" if args.passphrase else ""
    sid = f"&streamid={args.streamid}" if args.streamid else ""

    if args.method == "wifi":
        return f"tcp://{args.phone}:{args.port}", [], None

    if args.method == "usb-ios":
        import usbmux
        lp = args.local_port or (args.port + 100)
        usbmux.serve_forward(lp, args.port, args.serial)
        print(f"[usb-ios] tunnel 127.0.0.1:{lp} -> iPhone:{args.port} over USB")
        return f"tcp://127.0.0.1:{lp}", [], None

    if args.method == "usb":
        adb = find_tool("adb")
        if not adb:
            sys.exit("adb not found. Install Android platform-tools and add adb to PATH "
                     "(or drop the platform-tools folder next to this script). See README.")
        print("[usb] waiting for phone (enable USB debugging, accept the prompt on the phone)…")
        sel = ["-s", args.serial] if args.serial else []
        lp = args.local_port or args.port
        subprocess.run([adb] + sel + ["wait-for-device"], timeout=120)
        subprocess.run([adb] + sel + ["forward", f"tcp:{lp}", f"tcp:{args.port}"], check=True)
        print(f"[usb] adb forward tcp:{lp} -> phone:{args.port} ok")
        return f"tcp://127.0.0.1:{lp}", [], None

    if args.method == "srt-listen":
        return (f"srt://0.0.0.0:{args.port}?mode=listener&latency={lat_us}{pw}{sid}&transtype=live", [], None)

    if args.method == "srt-call":
        return (f"srt://{args.phone}:{args.port}?mode=caller&latency={lat_us}{pw}{sid}&transtype=live", [], None)

    if args.method == "bonded":
        from srtla_rec import SrtlaReceiver
        inner = args.port + 1
        rec = SrtlaReceiver(args.port, ("127.0.0.1", inner))
        threading.Thread(target=rec.run, daemon=True).start()
        lat = max(int(args.latency), 1000) * 1000
        return (f"srt://127.0.0.1:{inner}?mode=listener&latency={lat}{pw}{sid}&transtype=live", [], rec)

    raise SystemExit("unknown method")


# --------------------------------------------------------------------------- ffmpeg pipeline
def build_ffmpeg(ffmpeg, url, in_opts, args):
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "warning", "-nostats",
           "-fflags", "+nobuffer+discardcorrupt", "-flags", "low_delay",
           "-probesize", "600000", "-analyzeduration", "300000"] + in_opts + ["-i", url]
    if args.progress_file:
        cmd += ["-progress", args.progress_file, "-stats_period", "1"]
    if not args.no_relay:
        if args.audio_delay_ms > 0:   # delay audio only (re-encodes just the audio, video stays untouched)
            cmd += ["-map", "0:v:0", "-c:v", "copy", "-map", "0:a:0?", "-c:a", "aac", "-b:a", "160k",
                    "-af", f"adelay={args.audio_delay_ms}:all=1"]
        else:
            cmd += ["-map", "0", "-c", "copy"]
        cmd += ["-copyts", "-mpegts_copyts", "1", "-muxdelay", "0", "-muxpreload", "0", "-flush_packets", "1", "-f", "mpegts",
                f"udp://127.0.0.1:{args.udp_out}?pkt_size=1316"]
        if args.preview_feed:   # extra copy for the dashboard thumbnails
            cmd += ["-map", "0", "-c", "copy", "-f", "mpegts",
                    f"udp://127.0.0.1:{args.udp_out + 1}?pkt_size=1316"]
        if args.srt_out:   # private feed for the SRT-out helper (a UDP port can only have one reader)
            cmd += ["-map", "0", "-c", "copy", "-f", "mpegts",
                    f"udp://127.0.0.1:{args.udp_out + 2}?pkt_size=1316"]
    if args.vcam or args.vcam_dummy:
        w, h = [int(x) for x in args.vcam_size.lower().split("x")]
        cmd += ["-map", "0:v:0", "-an", "-vf", f"scale={w}:{h}:flags=fast_bilinear,fps={args.vcam_fps}",
                "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1"]
    return cmd


def vcam_worker(proc, args, stop_evt):
    import numpy as np
    w, h = [int(x) for x in args.vcam_size.lower().split("x")]
    size = w * h * 3
    cam = None
    frames = 0
    t0 = time.time()
    try:
        if not args.vcam_dummy:
            import pyvirtualcam
            cam = pyvirtualcam.Camera(width=w, height=h, fps=args.vcam_fps,
                                      fmt=pyvirtualcam.PixelFormat.RGB, backend=args.vcam_backend,
                                      device=args.vcam_device)
            print(f"[vcam] virtual webcam '{cam.device}' running at {w}x{h}@{args.vcam_fps} ({cam.backend})")
        while not stop_evt.is_set():
            buf = proc.stdout.read(size)
            if not buf or len(buf) < size:
                break
            frames += 1
            if cam is not None:
                cam.send(np.frombuffer(buf, dtype=np.uint8).reshape(h, w, 3))
            elif frames % args.vcam_fps == 0:
                print(f"[vcam-dummy] {frames} frames, {frames / (time.time() - t0):.1f} fps")
    except Exception as e:  # noqa
        print(f"[vcam] stopped: {e}")
    finally:
        if cam is not None:
            cam.close()
    return frames


def srt_out_loop(ffmpeg, args, stop_evt):
    """Separate process: re-serves the local UDP relay as an SRT listener (vMix/OBS can call it).
    Kept apart because ffmpeg blocks on an SRT listener until a client connects."""
    while not stop_evt.is_set():
        cmd = [ffmpeg, "-hide_banner", "-loglevel", "error", "-nostats", "-fflags", "+nobuffer",
               "-probesize", "3000000", "-analyzeduration", "3000000",
               "-i", f"udp://127.0.0.1:{args.udp_out + 2}?fifo_size=5000000&overrun_nonfatal=1",
               "-map", "0", "-c", "copy", "-f", "mpegts",
               f"srt://0.0.0.0:{args.srt_out}?mode=listener&transtype=live&latency={args.latency * 1000}"]
        p = subprocess.Popen(cmd)
        while p.poll() is None and not stop_evt.is_set():
            time.sleep(0.3)
        if stop_evt.is_set():
            p.terminate()
        time.sleep(0.5)


def run_loop(args):
    ffmpeg = find_tool("ffmpeg")
    if not ffmpeg:
        sys.exit("ffmpeg not found. Install ffmpeg (with SRT support) and add it to PATH, "
                 "or put ffmpeg.exe next to this script. See README.")
    url, in_opts, bg = build_input(args)
    stop = threading.Event()
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    if args.srt_out:
        if args.no_relay:
            sys.exit("--srt-out needs the relay (remove --no-relay)")
        threading.Thread(target=srt_out_loop, args=(ffmpeg, args, stop), daemon=True).start()

    print("=" * 64)
    print(f" Groove CamLink receiver  |  input: {args.method}")
    if not args.no_relay:
        print(f" OBS / vMix source : udp://127.0.0.1:{args.udp_out}")
    if args.srt_out:
        print(f" SRT out           : srt://127.0.0.1:{args.srt_out}  (this PC = listener)")
    if args.vcam or args.vcam_dummy:
        print(f" Virtual webcam    : {args.vcam_size} @ {args.vcam_fps} fps ({args.vcam_backend})")
    print(" Ctrl+C to quit")
    print("=" * 64)

    while not stop.is_set():
        cmd = build_ffmpeg(ffmpeg, url, in_opts, args)
        want_pipe = args.vcam or args.vcam_dummy
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE if want_pipe else None, bufsize=-1)
        worker = None
        if want_pipe:
            worker = threading.Thread(target=vcam_worker, args=(proc, args, stop), daemon=True)
            worker.start()
        while proc.poll() is None and not stop.is_set():
            time.sleep(0.2)
        if stop.is_set():
            proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
        if worker:
            worker.join(timeout=2)
        if stop.is_set() or args.once:
            break
        print("[recv] source disconnected – retrying in 1 s …")
        time.sleep(1)
    if bg:
        bg.stop()


# --------------------------------------------------------------------------- CLI
def interactive():
    print(__doc__)
    menu = {"1": "wifi", "2": "usb (Android)", "3": "srt-listen", "4": "srt-call", "5": "bonded", "6": "usb-ios (iPhone)"}
    for k, v in menu.items():
        print(f"  {k}) {v}")
    m = menu.get(input("Method [1-6]: ").strip(), "usb").split()[0]
    a = ["--method", m]
    if m in ("wifi", "srt-call"):
        a += ["--phone", input("Phone IP address (shown in the app): ").strip()]
    if input("Also create a virtual webcam? [y/N] ").strip().lower() == "y":
        a += ["--vcam"]
    return a


def parse(argv):
    ap = argparse.ArgumentParser(description="Groove CamLink PC receiver")
    METHODS = ["wifi", "usb", "usb-ios", "srt-listen", "srt-call", "bonded"]
    ap.add_argument("method", nargs="?", choices=METHODS)
    ap.add_argument("--method", dest="method_opt", choices=METHODS)
    ap.add_argument("--serial", default="", help="pick a specific phone when several are on USB")
    ap.add_argument("--local-port", type=int, default=0, help="usb modes: local tunnel port (unique per phone)")
    ap.add_argument("--progress-file", default="", help="write ffmpeg progress here (used by the hub)")
    ap.add_argument("--preview-feed", action="store_true", help="extra UDP copy on udp-out+1 for thumbnails (hub)")
    ap.add_argument("--vcam-device", default=None, help="virtual camera device name")
    ap.add_argument("--audio-delay-ms", type=int, default=0, help="delay audio vs video (lip-sync trim)")
    ap.add_argument("--phone", help="phone IP (wifi / srt-call)")
    ap.add_argument("--port", type=int, help="port (default: 5000; srt-listen 9000)")
    ap.add_argument("--latency", type=int, default=None, help="SRT latency ms (default 200, bonded 1200)")
    ap.add_argument("--passphrase", default="")
    ap.add_argument("--streamid", default="")
    ap.add_argument("--udp-out", type=int, default=9000, help="local UDP port for OBS/vMix (default 9000)")
    ap.add_argument("--srt-out", type=int, default=0, help="also offer an SRT listener output on this port")
    ap.add_argument("--no-relay", action="store_true", help="don't relay to OBS/vMix (virtual webcam only)")
    ap.add_argument("--vcam", action="store_true", help="expose a virtual webcam")
    ap.add_argument("--vcam-size", default="1920x1080")
    ap.add_argument("--vcam-fps", type=int, default=30)
    ap.add_argument("--vcam-backend", default="unitycapture" if os.name == "nt" else "v4l2loopback")
    ap.add_argument("--vcam-dummy", action="store_true", help="(testing) decode frames but don't create a camera")
    ap.add_argument("--once", action="store_true", help="exit when the stream ends (testing)")
    a = ap.parse_args(argv)
    a.method = a.method or a.method_opt
    if a.method is None:
        sys.exit("choose a method: wifi | usb | usb-ios | srt-listen | srt-call | bonded")
    if a.port is None:
        a.port = 9000 if a.method == "srt-listen" else 5000
    if a.latency is None:
        a.latency = 1200 if a.method == "bonded" else 200
    if a.method in ("wifi", "srt-call") and not a.phone:
        sys.exit("--phone <ip> is required for this method")
    return a


def main(argv=None):
    argv = argv if argv is not None else sys.argv[1:]
    run_loop(parse(argv or interactive()))


if __name__ == "__main__":
    main()
