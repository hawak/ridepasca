#!/usr/bin/env python3
"""
fake_voge_dvr.py — a stand-in for the Voge DVR (AIT dash cam) on the PC, to test RideScreen's
"camera on the dash" at home together with fake_voge_dash.py.

What the real DVR does (garage tests, 16 Dec 2026; Desktop\\RideScreen\\Dashcam\\RISULTATI.txt):
  HTTP :80   /cgi-bin/Config.cgi?action=get&property=...   -> "0\\nOK\\nprop=value\\n"
             /cgi-bin/Config.cgi?action=set&property=Camera.Preview.Source.1.Camid&value=front|rear
  RTSP :554  rtsp://<ip>:554/liveRTSP/v1  H.264 1280x720, RTP over UDP or interleaved TCP;
             its Session header reads "ID; timeout = 60" (with spaces).
  HTTP :80   /cgi-bin/Config.cgi?action=dir&property=Normal|DCIM|Event&format=all&count=N&from=K -> XML list
             /SD/Normal/F/<name>F.MP4, /SD/Normal/R/<name>R.MP4 (and /SD/Event/...): the clips, Range ok
Here only TCP interleaved is served (what RideScreen uses). The picture is a test card that says
FRONT or REAR (the Camid last set) with a clock, so a camera switch is visible on the dash.

Requirements: Python 3.9+, pip install av opencv-python numpy   (libx264 comes with PyAV)
Usage:   python scripts/fake_voge_dvr.py            then in RideScreen (debug): Controls ->
         "Bike camera (DVR) on the dash" -> DVR address -> this PC's IP.
Ports 80 and 554 must be free (on Windows they usually are; allow Python through the firewall).
"""

import argparse
import base64
import fractions
import http.server
import socket
import socketserver
import struct
import threading
import time
import urllib.parse
import os
import re

import av
import cv2
import numpy as np

STATE = {"camid": "front"}
CLIPS = []          # [(folder, base, size_front, size_rear, time_str)] — base without F/R and .MP4
CLIP_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fake_dvr_clips")
RATE = 800_000      # bytes/s, like the real DVR during projection (0.65-0.89 MB/s)
W, H, FPS = 1280, 720, 20


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


# ---------------------------------------------------------------- HTTP (Config.cgi)
class CgiHandler(http.server.BaseHTTPRequestHandler):
    server_version = "AIT Multimedia Network Solution"

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        if u.path.upper().startswith("/SD/"):
            return self.send_clip(u.path)
        if u.path != "/cgi-bin/Config.cgi":
            return self.reply(404, "<html><body><h1>404 Not Found</h1></body></html>")
        action, prop = q.get("action", ""), q.get("property", "")
        if action == "get":
            values = {
                "Camera.Menu.FWversion": "FAKE;fake_voge_dvr.py",
                "Camera.Preview.Source.1.Camid": STATE["camid"],
                "Camera.Preview.MJPEG.status.record": "Recording",
                "Camera.Menu.SD0": "READY",
            }
            if prop not in values:
                return self.reply(200, "703\nUnknown CGI-PARAM: Property\n")
            return self.reply(200, f"0\nOK\n{prop}={values[prop]}\n")
        if action == "dir":
            return self.reply_dir(prop, int(q.get("count", "16")), int(q.get("from", "0")))
        if action == "set" and prop == "Camera.Preview.Source.1.Camid":
            STATE["camid"] = q.get("value", "front")
            log("[HTTP] live view ->", STATE["camid"])
            return self.reply(200, "0\nOK\n")
        return self.reply(200, "702\nUnknown CGI-PARAM: Action\n")

    def reply_dir(self, prop, count, frm):
        folder = "Event" if prop == "Event" else "Normal"
        mine = [c for c in CLIPS if c[0] == folder]
        page = mine[frm:frm + count]
        if not page and frm > 0 and STATE.get("page404", True):
            # Assumed real DVR behaviour (SR450X, 18 Dec 2026 garage log): a page past the last clip is a 404,
            # not an empty list. --empty-last-page gives the old, lenient answer.
            log(f"[HTTP] dir {prop} from={frm}: past the end -> 404")
            return self.reply(404, "<html><body><h1>404 Not Found</h1></body></html>")
        tag = "DCIM" if prop in ("DCIM", "Normal") else prop
        out = [f"<{tag}>"]
        for (fo, base, sf, sr, t) in page:
            out.append(f"<file>\n<name>/SD/{fo}/F/{base}F.MP4</name>\n<format size=\"1920x1080\" fps=\"30\" time=\"{CLIP_SECONDS}.0\">MP4</format>\n"
                       f"<size>{sf}</size>\n<attr>RW</attr>\n<time>{t}</time>\n</file>")
        out.append(f"<amount>{len(page)}</amount>\n</{tag}>")
        body = "\n".join(out).encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/xml")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def send_clip(self, path):
        m = re.match(r"^/SD/(Normal|Event)/([FR])/([A-Z0-9-]+?)([FR])\.MP4$", path, re.I)
        f = os.path.join(CLIP_DIR, f"{REUSE.get(m.group(3), m.group(3))}{m.group(4).upper()}.MP4") if m else None
        if not f or not os.path.exists(f):
            return self.reply(404, "<html><body><h1>404 Not Found</h1></body></html>")
        total = os.path.getsize(f)
        start, end = 0, total - 1
        rng = self.headers.get("Range")
        if rng and rng.startswith("bytes="):
            a, _, b = rng[6:].partition("-")
            start = int(a) if a else 0
            end = int(b) if b else total - 1
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
        else:
            self.send_response(200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Content-Length", str(end - start + 1))
        self.end_headers()
        with open(f, "rb") as fh:
            fh.seek(start)
            left, t0, sent = end - start + 1, time.time(), 0
            try:
                while left > 0:
                    chunk = fh.read(min(32768, left))
                    self.wfile.write(chunk)
                    left -= len(chunk); sent += len(chunk)
                    ahead = t0 + sent / RATE - time.time()
                    if ahead > 0:
                        time.sleep(ahead)
            except OSError:
                pass

    def reply(self, code, text):
        body = text.encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        log("[HTTP]", self.address_string(), fmt % args)


# ---------------------------------------------------------------- H.264 test card
def make_encoder():
    enc = av.CodecContext.create("libx264", "w")
    enc.width, enc.height = W, H
    enc.pix_fmt = "yuv420p"
    enc.time_base = fractions.Fraction(1, FPS)
    enc.framerate = fractions.Fraction(FPS, 1)
    enc.options = {"profile": "baseline", "tune": "zerolatency", "preset": "veryfast",
                   "x264-params": f"keyint={FPS * 2}:repeat-headers=1", "b": "2500k"}
    enc.open()
    return enc


def card(n):
    img = np.zeros((H, W, 3), np.uint8)
    rear = STATE["camid"] == "rear"
    img[:] = (40, 30, 90) if rear else (90, 60, 20)
    x = (n * 12) % W
    cv2.rectangle(img, (x, 560), (x + 120, 640), (255, 255, 255), -1)
    cv2.putText(img, "REAR" if rear else "FRONT", (380, 330), cv2.FONT_HERSHEY_SIMPLEX, 5, (255, 255, 255), 12)
    cv2.putText(img, "fake Voge DVR  " + time.strftime("%Y-%m-%d %H:%M:%S"), (60, 690),
                cv2.FONT_HERSHEY_SIMPLEX, 1.2, (0, 230, 255), 3)
    return av.VideoFrame.from_ndarray(img, format="bgr24")


def split_nals(data):
    out, i, n = [], 0, len(data)
    starts = []
    while i < n - 3:
        if data[i] == 0 and data[i + 1] == 0 and (data[i + 2] == 1 or (data[i + 2] == 0 and i + 3 < n and data[i + 3] == 1)):
            sc = 3 if data[i + 2] == 1 else 4
            starts.append((i, i + sc))
            i += sc
        else:
            i += 1
    for k, (s, b) in enumerate(starts):
        e = starts[k + 1][0] if k + 1 < len(starts) else n
        out.append(bytes(data[b:e]))
    return out


def sprop():
    enc = make_encoder()
    sps = pps = None
    for i in range(3):
        for p in enc.encode(card(i)):
            for nal in split_nals(bytes(p)):
                t = nal[0] & 0x1F
                if t == 7: sps = nal
                if t == 8: pps = nal
        if sps and pps:
            break
    return base64.b64encode(sps).decode() + "," + base64.b64encode(pps).decode()


SPROP = None
CLIP_SECONDS = 8
NORMAL_LISTED = 32
REUSE = {}           # listed-only clip base -> real clip base it is served from


def make_clips():
    """A few short 1920x1080 test clips (front blue, rear red) like the DVR's 1-minute files; cached on disk."""
    os.makedirs(CLIP_DIR, exist_ok=True)
    lt = time.localtime()
    base_t = time.mktime((lt.tm_year, lt.tm_mon, lt.tm_mday, 10, 0, 0, 0, 0, -1))   # today 10:00: same names all day
    # Like the real loop recorder: many 1-minute files. 32 are listed (exactly two pages of 16, so the app
    # also asks for a third, empty page); only the first 5 are real files, the others reuse them.
    plan = [("Normal", "FILE", i) for i in range(NORMAL_LISTED)] + [("Event", "EMER", NORMAL_LISTED)]
    for folder, prefix, i in plan:
        if folder == "Normal" and i >= 5:
            t = time.localtime(base_t + i * 60)
            base = time.strftime(f"{prefix}%y%m%d-%H%M%S-", t) + "%06d" % (1200 + i)
            src = CLIPS[i % 5]
            CLIPS.append((folder, base, src[2], src[3], time.strftime("%Y-%m-%d %H:%M:%S", t)))
            REUSE[base] = src[1]
            continue
        t = time.localtime(base_t + i * 60)
        base = time.strftime(f"{prefix}%y%m%d-%H%M%S-", t) + "%06d" % (1200 + i)
        sizes = []
        for cam in "FR":
            f = os.path.join(CLIP_DIR, f"{base}{cam}.MP4")
            if not os.path.exists(f):
                log("[CLIPS] making", os.path.basename(f))
                out = av.open(f, "w")
                st = out.add_stream("libx264", rate=30)
                st.width, st.height, st.pix_fmt = 1920, 1080, "yuv420p"
                st.bit_rate = 4_000_000
                st.options = {"preset": "veryfast"}
                for n in range(CLIP_SECONDS * 30):
                    img = np.zeros((1080, 1920, 3), np.uint8)
                    img[:] = (90, 60, 20) if cam == "F" else (40, 30, 90)
                    x = (n * 16) % 1920
                    cv2.rectangle(img, (x, 820), (x + 160, 940), (255, 255, 255), -1)
                    cv2.putText(img, ("FRONT " if cam == "F" else "REAR ") + folder.upper(), (300, 450),
                                cv2.FONT_HERSHEY_SIMPLEX, 5, (255, 255, 255), 12)
                    cv2.putText(img, "%s  +%.1fs" % (time.strftime("%Y-%m-%d %H:%M:%S", t), n / 30), (80, 1030),
                                cv2.FONT_HERSHEY_SIMPLEX, 1.8, (0, 230, 255), 4)
                    for p in st.encode(av.VideoFrame.from_ndarray(img, format="bgr24")):
                        out.mux(p)
                for p in st.encode():
                    out.mux(p)
                out.close()
            sizes.append(os.path.getsize(f))
        CLIPS.append((folder, base, sizes[0], sizes[1], time.strftime("%Y-%m-%d %H:%M:%S", t)))


# ---------------------------------------------------------------- RTSP (TCP interleaved only)
class RtspHandler(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        peer = self.client_address[0]
        log("[RTSP] client", peer)
        f = sock.makefile("rb")
        session = "%030X" % (int(time.time() * 1e6))
        playing = threading.Event()
        stop = threading.Event()
        lock = threading.Lock()

        def send(text):
            with lock:
                sock.sendall(text.encode())

        def stream():
            enc = make_encoder()
            seq, n, t0 = 0, 0, time.time()
            ssrc = 0x1234ABCD
            while not stop.is_set():
                ts = int(n * 90000 / FPS) & 0xFFFFFFFF
                for p in enc.encode(card(n)):
                    nals = split_nals(bytes(p))
                    for k, nal in enumerate(nals):
                        last = k == len(nals) - 1
                        chunks = []
                        if len(nal) <= 1400:
                            chunks.append(nal)
                        else:
                            hdr, body = nal[0], nal[1:]
                            pos = 0
                            while pos < len(body):
                                part = body[pos:pos + 1398]
                                s = 0x80 if pos == 0 else 0
                                e = 0x40 if pos + 1398 >= len(body) else 0
                                chunks.append(bytes([(hdr & 0xE0) | 28, s | e | (hdr & 0x1F)]) + part)
                                pos += 1398
                        for ci, c in enumerate(chunks):
                            marker = 0x80 if (last and ci == len(chunks) - 1) else 0
                            rtp = struct.pack("!BBHII", 0x80, marker | 96, seq & 0xFFFF, ts, ssrc) + c
                            seq += 1
                            try:
                                with lock:
                                    sock.sendall(b"$" + bytes([0]) + struct.pack("!H", len(rtp)) + rtp)
                            except OSError:
                                stop.set()
                                return
                n += 1
                delay = t0 + n / FPS - time.time()
                if delay > 0:
                    time.sleep(delay)

        try:
            while True:
                first = f.read(1)
                if not first:
                    break
                if first == b"$":  # RTCP from the client: skip
                    f.read(1); ln = struct.unpack("!H", f.read(2))[0]; f.read(ln); continue
                line = first + f.readline()
                req = line.decode(errors="replace").strip()
                headers = {}
                while True:
                    h = f.readline().decode(errors="replace").strip()
                    if not h:
                        break
                    k, _, v = h.partition(":")
                    headers[k.strip().lower()] = v.strip()
                method, url = req.split(" ")[0], req.split(" ")[1] if " " in req else ""
                cseq = headers.get("cseq", "0")
                log("[RTSP]", method, url)
                if method == "OPTIONS":
                    send(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nPublic: DESCRIBE, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER\r\n\r\n")
                elif method == "DESCRIBE":
                    host = sock.getsockname()[0]
                    sdp = ("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=Video streaming by the AIT Streamer\r\n"
                           "a=type:broadcast\r\nt=0 0\r\nc=IN IP4 0.0.0.0\r\nm=video 0 RTP/AVP 96\r\n"
                           "a=rtpmap:96 H264/90000\r\n"
                           f"a=fmtp:96 profile-level-id=42401F; sprop-parameter-sets={SPROP}; packetization-mode=1\r\n"
                           "a=control:track0\r\n")
                    send(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nContent-Length: {len(sdp)}\r\n"
                         f"Content-Base: rtsp://{host}:554/liveRTSP/v1/\r\nContent-Type: application/sdp\r\n\r\n{sdp}")
                elif method == "SETUP":
                    tr = headers.get("transport", "")
                    if "TCP" not in tr.upper():
                        send(f"RTSP/1.0 461 Unsupported Transport\r\nCSeq: {cseq}\r\n\r\n")
                        continue
                    send(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nSession: {session}; timeout = 60\r\n"
                         f"Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n")
                elif method == "PLAY":
                    send(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nSession: {session}\r\nRange: npt=0.000-\r\n\r\n")
                    if not playing.is_set():
                        playing.set()
                        threading.Thread(target=stream, daemon=True).start()
                elif method == "GET_PARAMETER":
                    send(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nSession: {session}\r\n\r\n")
                elif method == "TEARDOWN":
                    send(f"RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nSession: {session}\r\n\r\n")
                    break
                else:
                    send(f"RTSP/1.0 501 Not Implemented\r\nCSeq: {cseq}\r\n\r\n")
        except OSError:
            pass
        finally:
            stop.set()
            log("[RTSP] client gone", peer)


class ThreadingTCP(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    global SPROP
    ap = argparse.ArgumentParser(description="Fake Voge DVR (AIT dash cam) for RideScreen tests.")
    ap.add_argument("--http-port", type=int, default=80)
    ap.add_argument("--rtsp-port", type=int, default=554)
    ap.add_argument("--empty-last-page", action="store_true", help="answer an empty list past the last clip (old behaviour) instead of 404")
    ap.add_argument("--rate", type=int, default=RATE, help="clip download speed, bytes/s (default 800000)")
    a = ap.parse_args()
    globals()["RATE"] = a.rate
    STATE["page404"] = not a.empty_last_page
    SPROP = sprop()
    make_clips()
    http_srv = ThreadingTCP(("0.0.0.0", a.http_port), CgiHandler)
    rtsp_srv = ThreadingTCP(("0.0.0.0", a.rtsp_port), RtspHandler)
    threading.Thread(target=http_srv.serve_forever, daemon=True).start()
    log(f"[DVR] fake Voge DVR up: http :{a.http_port}, rtsp :{a.rtsp_port}/liveRTSP/v1 — Ctrl+C to quit")
    try:
        rtsp_srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
