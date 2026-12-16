#!/usr/bin/env python3
"""
fake_voge_dvr.py — a stand-in for the Voge DVR (AIT dash cam) on the PC, to test RideScreen's
"camera on the dash" at home together with fake_voge_dash.py.

What the real DVR does (garage tests, 16 Dec 2026; Desktop\\RideScreen\\Dashcam\\RISULTATI.txt):
  HTTP :80   /cgi-bin/Config.cgi?action=get&property=...   -> "0\\nOK\\nprop=value\\n"
             /cgi-bin/Config.cgi?action=set&property=Camera.Preview.Source.1.Camid&value=front|rear
  RTSP :554  rtsp://<ip>:554/liveRTSP/v1  H.264 1280x720, RTP over UDP or interleaved TCP;
             its Session header reads "ID; timeout = 60" (with spaces).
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

import av
import cv2
import numpy as np

STATE = {"camid": "front"}
W, H, FPS = 1280, 720, 20


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


# ---------------------------------------------------------------- HTTP (Config.cgi)
class CgiHandler(http.server.BaseHTTPRequestHandler):
    server_version = "AIT Multimedia Network Solution"

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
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
        if action == "set" and prop == "Camera.Preview.Source.1.Camid":
            STATE["camid"] = q.get("value", "front")
            log("[HTTP] live view ->", STATE["camid"])
            return self.reply(200, "0\nOK\n")
        return self.reply(200, "702\nUnknown CGI-PARAM: Action\n")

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
    a = ap.parse_args()
    SPROP = sprop()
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
