"""UDP delay line + glass-to-glass latency meter for one camera (MPEG-TS over UDP)."""
import collections
import select
import socket
import threading
import time

PTS_WRAP = 1 << 33


class DelayRelay:
    def __init__(self, in_port, out_ports, epoch_us):
        self.in_port, self.out_ports, self.epoch_us = in_port, list(out_ports), epoch_us
        self.delay_ms = 0
        self.latency_ms = None          # smoothed capture->relay latency (None = clocks not synced)
        self.last_rx = 0.0
        self.rx_bytes = 0
        self._q = collections.deque()
        self._stop = False
        self.rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.rx.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8 << 20)
        self.rx.bind(("127.0.0.1", in_port))
        self.tx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        if hasattr(socket, "SIO_UDP_CONNRESET"):                    # Windows: ignore ICMP port-unreachable resets
            for s in (self.rx, self.tx):
                try:
                    s.ioctl(socket.SIO_UDP_CONNRESET, False)
                except OSError:
                    pass
        threading.Thread(target=self._run, daemon=True).start()

    def stop(self):
        self._stop = True
        for s in (self.rx, self.tx):
            try:
                s.close()
            except OSError:
                pass

    @staticmethod
    def _video_pts(d):
        """first video PES PTS (90 kHz ticks) found in a datagram of TS packets, else None"""
        for o in range(0, len(d) - 187, 188):
            if d[o] != 0x47 or not d[o + 1] & 0x40:             # need payload-unit-start
                continue
            afc = (d[o + 3] >> 4) & 3
            p = o + 4
            if afc & 2:
                p += 1 + d[o + 4]
            if afc & 1 and p + 14 <= o + 188 and d[p] == 0 and d[p + 1] == 0 and d[p + 2] == 1 and 0xE0 <= d[p + 3] <= 0xEF and d[p + 7] & 0x80:
                b = d[p + 9:p + 14]
                return ((b[0] >> 1) & 7) << 30 | b[1] << 22 | (b[2] >> 1) << 15 | b[3] << 7 | b[4] >> 1
        return None

    def _measure(self, d):
        pts = self._video_pts(d)
        if pts is None:
            return
        now_rel_ticks = int((time.time() * 1e6 - self.epoch_us) * 9 / 100)
        diff = (now_rel_ticks - (pts - 9000) + PTS_WRAP // 2) % PTS_WRAP - PTS_WRAP // 2   # minus the 100 ms mux lead
        ms = diff / 90.0
        if abs(ms) > 30000:                                           # stream not on the hub clock
            self.latency_ms = None
            return
        self.latency_ms = ms if self.latency_ms is None else self.latency_ms * 0.9 + ms * 0.1

    def _flush(self, now):
        q, delay = self._q, self.delay_ms / 1000.0
        while q and q[0][0] + delay <= now:
            _, data = q.popleft()
            for p in self.out_ports:
                try:
                    self.tx.sendto(data, ("127.0.0.1", p))
                except OSError:
                    pass

    def _run(self):
        while not self._stop:
            now = time.time()
            timeout = 0.005
            if self._q:
                timeout = max(0.0, min(0.005, self._q[0][0] + self.delay_ms / 1000.0 - now))
            try:
                r, _, _ = select.select([self.rx], [], [], timeout)
            except (OSError, ValueError):
                return
            if r:
                for _ in range(256):
                    try:
                        data, _a = self.rx.recvfrom(2048)
                    except (BlockingIOError, ConnectionResetError):
                        break
                    except OSError:
                        return
                    t = time.time()
                    self.last_rx, self.rx_bytes = t, self.rx_bytes + len(data)
                    self._measure(data)
                    self._q.append((t, data))
                    if not select.select([self.rx], [], [], 0)[0]:
                        break
            self._flush(time.time())
