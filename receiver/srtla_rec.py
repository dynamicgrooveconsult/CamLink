"""
SRTLA receiver (link-aggregation / bonding) – compatible with the CamLink phone app and with
Belabox-style SRTLA senders.

Phone (Wi-Fi + mobile data)  ──UDP──►  this receiver  ──UDP──►  local SRT listener (ffmpeg)

The receiver registers every network link of a sender into one "group", forwards all SRT packets
that arrive on any link to the local SRT server, acknowledges them per link (so the sender can
balance load) and routes the SRT server's replies back to the sender.
"""
import os
import selectors
import socket
import struct
import time

T_KEEPALIVE = 0x9000
T_ACK = 0x9100
T_REG1 = 0x9200
T_REG2 = 0x9201
T_REG3 = 0x9202
T_REG_ERR = 0x9210
T_REG_NGP = 0x9211
T_REG_NAK = 0x9212
ID_LEN = 256
ACK_EVERY = 10
LINK_TIMEOUT = 10.0


class Link:
    def __init__(self, addr):
        self.addr = addr
        self.last_rx = time.time()
        self.pending_acks = []
        self.rx_bytes = 0
        self.mark_bytes = 0
        self.mark_time = time.time()
        self.mbps = 0.0


class Group:
    def __init__(self, ident, dest, sender_addr):
        self.id = ident
        self.links = {}
        self.created = time.time()
        self.first_addr = sender_addr
        self.last_link = None
        self.srt = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.srt.setblocking(False)
        self.srt.connect(dest)

    def close(self):
        try:
            self.srt.close()
        except OSError:
            pass


class SrtlaReceiver:
    def __init__(self, listen_port, dest=("127.0.0.1", 5001), log=print):
        self.log = log
        self.dest = dest
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 << 20)
        self.sock.bind(("0.0.0.0", listen_port))
        self.sock.setblocking(False)
        self.sel = selectors.DefaultSelector()
        self.sel.register(self.sock, selectors.EVENT_READ, "main")
        self.groups = []
        self.running = True
        self._last_gc = time.time()
        self._last_stat = time.time()

    # ---------------------------------------------------------------- helpers
    def _find_by_addr(self, addr):
        for g in self.groups:
            if addr in g.links:
                return g
        return None

    def _find_by_id(self, ident):
        for g in self.groups:
            if g.id == ident:
                return g
        return None

    def _send_type(self, t, addr, payload=b""):
        self.sock.sendto(struct.pack(">H", t) + payload, addr)

    # ---------------------------------------------------------------- packet handling
    def _on_main(self, data, addr):
        if len(data) < 2:
            return
        t = struct.unpack(">H", data[:2])[0]

        if t == T_REG1 and len(data) == 2 + ID_LEN:
            client_half = data[2:2 + ID_LEN // 2]
            if self._find_by_addr(addr):
                self._send_type(T_REG_ERR, addr)
                return
            # retransmitted REG1 from the same sender -> reuse group
            for g in self.groups:
                if g.id[:ID_LEN // 2] == client_half and not g.links:
                    self._send_type(T_REG2, addr, g.id)
                    return
            if len(self.groups) >= 32:
                self._send_type(T_REG_ERR, addr)
                return
            ident = client_half + os.urandom(ID_LEN // 2)
            g = Group(ident, self.dest, addr)
            self.groups.append(g)
            self.sel.register(g.srt, selectors.EVENT_READ, g)
            self._send_type(T_REG2, addr, ident)
            self.log(f"[srtla] new group from {addr[0]}")
            return

        if t == T_REG2 and len(data) == 2 + ID_LEN:
            g = self._find_by_id(data[2:])
            if g is None:
                self._send_type(T_REG_NGP, addr)
                return
            if addr not in g.links:
                if len(g.links) >= 8:
                    self._send_type(T_REG_ERR, addr)
                    return
                g.links[addr] = Link(addr)
                self.log(f"[srtla] link up: {addr[0]}:{addr[1]}  (links in group: {len(g.links)})")
            g.links[addr].last_rx = time.time()
            g.last_link = g.links[addr]
            self._send_type(T_REG3, addr)
            return

        g = self._find_by_addr(addr)
        if g is None:
            return
        link = g.links[addr]
        link.last_rx = time.time()
        link.rx_bytes += len(data)

        if t == T_KEEPALIVE:
            self._send_type(T_KEEPALIVE, addr)
            return
        if 0x9000 <= t < 0xA000:
            return  # other srtla control – ignore

        # SRT packet -> forward
        g.last_link = link
        try:
            g.srt.send(data)
        except OSError:
            pass
        if len(data) >= 4 and (data[0] & 0x80) == 0:
            seq = struct.unpack(">I", data[:4])[0] & 0x7FFFFFFF
            link.pending_acks.append(seq)
            if len(link.pending_acks) >= ACK_EVERY:
                n = len(link.pending_acks)
                pkt = struct.pack(">I", T_ACK << 16) + b"".join(struct.pack(">I", s) for s in link.pending_acks)
                link.pending_acks.clear()
                self.sock.sendto(pkt, addr)

    def _on_srt_reply(self, g):
        for _ in range(256):
            try:
                data = g.srt.recv(2048)
            except (BlockingIOError, ConnectionRefusedError):
                return
            except OSError:
                return
            link = g.last_link or (next(iter(g.links.values()), None))
            if link:
                self.sock.sendto(data, link.addr)

    def _gc(self):
        now = time.time()
        for g in list(self.groups):
            for a, l in list(g.links.items()):
                if now - l.last_rx > LINK_TIMEOUT:
                    del g.links[a]
                    self.log(f"[srtla] link lost: {a[0]}:{a[1]}")
            if not g.links and now - g.created > LINK_TIMEOUT and now - max([0] + [l.last_rx for l in g.links.values()]) > LINK_TIMEOUT:
                self.sel.unregister(g.srt)
                g.close()
                self.groups.remove(g)
                self.log("[srtla] group closed")

    def stats(self):
        now = time.time()
        out = []
        for g in self.groups:
            for l in g.links.values():
                dt = max(now - l.mark_time, 1e-3)
                l.mbps = (l.rx_bytes - l.mark_bytes) * 8 / dt / 1e6
                l.mark_bytes, l.mark_time = l.rx_bytes, now
                out.append(f"{l.addr[0]} {l.mbps:.1f} Mbps")
        return out

    # ---------------------------------------------------------------- main loop
    def run(self):
        self.log(f"[srtla] receiver listening on UDP {self.sock.getsockname()[1]} -> SRT {self.dest[0]}:{self.dest[1]}")
        while self.running:
            for key, _ in self.sel.select(timeout=0.5):
                if key.data == "main":
                    for _ in range(512):
                        try:
                            data, addr = self.sock.recvfrom(2048)
                        except (BlockingIOError, ConnectionResetError):
                            break
                        self._on_main(data, addr)
                else:
                    self._on_srt_reply(key.data)
            now = time.time()
            if now - self._last_gc > 1:
                self._last_gc = now
                self._gc()
            if now - self._last_stat > 5 and self.groups:
                self._last_stat = now
                s = self.stats()
                if s:
                    self.log("[srtla] incoming: " + " | ".join(s))

    def stop(self):
        self.running = False


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser(description="Stand-alone SRTLA receiver")
    ap.add_argument("--listen", type=int, default=5000)
    ap.add_argument("--dest-port", type=int, default=5001)
    a = ap.parse_args()
    SrtlaReceiver(a.listen, ("127.0.0.1", a.dest_port)).run()
