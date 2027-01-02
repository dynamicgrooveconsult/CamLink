"""
Test helper: a Python SRTLA *sender* that follows the same protocol logic as the Android SrtlaSender.kt.
Listens on 127.0.0.1:LOCAL for an SRT caller (ffmpeg), spreads packets across N simulated links
(optionally lossy) towards the receiver, and routes replies back.
"""
import os, random, select, socket, struct, sys, time

LOCAL, RHOST, RPORT = int(sys.argv[1]), sys.argv[2], int(sys.argv[3])
LOSS = [float(x) for x in sys.argv[4].split(",")]          # loss probability per link, e.g. 0,0.15
RUN = float(sys.argv[5]) if len(sys.argv) > 5 else 30
T_KA, T_ACK, T_REG1, T_REG2, T_REG3 = 0x9000, 0x9100, 0x9200, 0x9201, 0x9202

ident = bytearray(os.urandom(256))
local = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); local.bind(("127.0.0.1", LOCAL))
links = []
for p in LOSS:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", 0))
    links.append({"s": s, "loss": p, "ok": False, "inflight": 0, "win": 20000, "sent": 0, "lastreg": 0, "lastka": 0})
peer = None; group = False; reg1_link = None; reg1_at = 0
seq_link = {}
dest = (RHOST, RPORT)

def send_type(l, t, with_id):
    l["s"].sendto(struct.pack(">H", t) + (bytes(ident) if with_id else b""), dest)

t_end = time.time() + RUN
while time.time() < t_end:
    now = time.time()
    for i, l in enumerate(links):
        if not l["ok"] and now - l["lastreg"] > 1:
            l["lastreg"] = now
            if group: send_type(l, T_REG2, True)
            elif reg1_link is None or now - reg1_at > 2.5:
                reg1_link, reg1_at = i, now; send_type(l, T_REG1, True)
        elif l["ok"] and now - l["lastka"] > 1:
            l["lastka"] = now; send_type(l, T_KA, False)
    rl, _, _ = select.select([local] + [l["s"] for l in links], [], [], 0.05)
    for s in rl:
        data, addr = s.recvfrom(2048)
        if s is local:
            peer = addr
            ok = [i for i, l in enumerate(links) if l["ok"]]
            if not group or not ok: continue
            best = max(ok, key=lambda i: links[i]["win"] / (links[i]["inflight"] + 1))
            if len(data) >= 4 and not data[0] & 0x80:
                seq_link[struct.unpack(">I", data[:4])[0] & 0x7FFFFFFF] = best
                links[best]["inflight"] += 1
            if random.random() >= links[best]["loss"]:
                links[best]["s"].sendto(data, dest)
            links[best]["sent"] += len(data)
            continue
        i = next(k for k, l in enumerate(links) if l["s"] is s)
        t = struct.unpack(">H", data[:2])[0]
        if t == T_REG2 and len(data) == 258 and reg1_link == i:
            ident[:] = data[2:]; group = True; reg1_link = None
        elif t == T_REG3: links[i]["ok"] = True
        elif t == T_KA: pass
        elif t == T_ACK:
            for o in range(4, len(data) - 3, 4):
                q = struct.unpack(">I", data[o:o + 4])[0] & 0x7FFFFFFF
                k = seq_link.pop(q, None)
                if k is not None:
                    links[k]["inflight"] = max(0, links[k]["inflight"] - 1)
                    links[k]["win"] = min(60000, links[k]["win"] + 30)
        elif peer:
            local.sendto(data, peer)
print("link bytes sent:", [l["sent"] for l in links], "registered:", [l["ok"] for l in links], flush=True)
