"""
NDI output for one camera (best effort).  Needs:  pip install ndi-python   +  the free NDI Tools / runtime installed.
Decodes the camera's UDP feed with ffmpeg (video -> pipe, audio -> localhost TCP) and sends both as an NDI source.
"""
import socket
import subprocess
import threading


class NdiOut:
    def __init__(self, name, feed_port, ffmpeg, width=1920, height=1080, fps=30):
        self.name, self.feed_port, self.ffmpeg = name, feed_port, ffmpeg
        self.w, self.h, self.fps = width, height, fps
        self.status = "starting"
        self._stop = False
        threading.Thread(target=self._run, daemon=True).start()

    def stop(self):
        self._stop = True

    def _run(self):
        try:
            import numpy as np
            import NDIlib as ndi
        except Exception:
            self.status = "NDI not available (pip install ndi-python + install NDI Tools)"
            return
        if not ndi.initialize():
            self.status = "NDI runtime could not start"
            return
        cs = ndi.SendCreate()
        cs.ndi_name = f"Groove CamLink - {self.name}"
        sender = ndi.send_create(cs)
        asock = socket.socket()
        asock.bind(("127.0.0.1", 0))
        asock.listen(1)
        aport = asock.getsockname()[1]
        size = self.w * self.h * 4
        while not self._stop:
            cmd = [self.ffmpeg, "-v", "error", "-fflags", "nobuffer", "-probesize", "3000000", "-analyzeduration", "3000000",
                   "-i", f"udp://127.0.0.1:{self.feed_port}?fifo_size=5000000&overrun_nonfatal=1&timeout=8000000",
                   "-map", "0:v:0", "-vf", f"scale={self.w}:{self.h}:flags=fast_bilinear,fps={self.fps}", "-pix_fmt", "bgra", "-f", "rawvideo", "pipe:1",
                   "-map", "0:a:0?", "-ac", "2", "-ar", "48000", "-f", "s16le", f"tcp://127.0.0.1:{aport}"]
            p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
            ac = None

            def audio():
                nonlocal ac
                try:
                    asock.settimeout(8)
                    ac, _ = asock.accept()
                    while not self._stop:
                        d = ac.recv(48000 * 4 // 10)
                        if not d:
                            break
                        n = len(d) // 4
                        if n:
                            a = ndi.AudioFrameInterleaved16s()
                            a.sample_rate, a.no_channels, a.no_samples = 48000, 2, n
                            a.data = np.frombuffer(d[:n * 4], dtype=np.int16)
                            ndi.util_send_send_audio_interleaved_16s(sender, a)
                except Exception:
                    pass
            threading.Thread(target=audio, daemon=True).start()
            vf = ndi.VideoFrameV2()
            vf.FourCC, vf.xres, vf.yres, vf.frame_rate_N, vf.frame_rate_D = ndi.FOURCC_VIDEO_TYPE_BGRA, self.w, self.h, self.fps * 1000, 1000
            while not self._stop:
                buf = p.stdout.read(size)
                if not buf or len(buf) < size:
                    break
                self.status = "sending"
                vf.data = np.frombuffer(buf, dtype=np.uint8).reshape(self.h, self.w, 4)
                ndi.send_send_video_v2(sender, vf)
            p.terminate()
            self.status = "waiting for video"
        ndi.send_destroy(sender)
        ndi.destroy()
