#!/usr/bin/env python3
"""Live demo stage for the final-round demo: the Pleos Connect emulator screen inside the frame of the
submitted demo video (step rail, caption), driven by what the app itself logs.

    python3 pt/stage/stage.py            # then open http://127.0.0.1:8765 and press F for full screen

The page shows the emulator screen live (adb screenrecord -> ffmpeg -> MJPEG), advances the step rail from the
app's DECISION log lines, forwards clicks on the picture as taps, and runs apps/staygo/tools/demo_live.sh
commands from the keyboard, so the demo needs no terminal on the projector.

Env: ADB (default adb), SERIAL (default emulator-5560), PORT (default 8765), STAGE_SIZE (default 1920x1080).
Needs adb, ffmpeg and the emulator already booted with `adb forward tcp:18088 tcp:8088`.
The bare emulator window keeps working whatever happens here: this is a presentation layer, not a dependency.
"""
import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
LIVE = os.path.join(ROOT, "apps", "staygo", "tools", "demo_live.sh")
FONTS = os.path.join(ROOT, "video", "public", "fonts")
ADB = [os.environ.get("ADB", "adb"), "-s", os.environ.get("SERIAL", "emulator-5560")]
PORT = int(os.environ.get("PORT", "8765"))
SIZE = os.environ.get("STAGE_SIZE", "1920x1080")
CONSOLE = os.environ.get("CONSOLE", "http://127.0.0.1:18088")
CAP_KWH = 77.4
DEVICE = (2560, 1440)
SEGMENT_S = 165  # screenrecord stops at 180 s; the next one starts early and takes over on its first frame


class Stream:
    """Latest emulator frame.

    Motion comes from screenrecord (H.264 -> JPEG). Its segments overlap, so the 180 s limit is not visible.
    A raw H.264 stream delivers a frame only when the next one starts, so the last frame before the screen
    goes still never arrives: while nothing has come for a moment, a plain screencap (PNG) fills in. The
    same fallback keeps the picture alive, at about one frame a second, if screenrecord fails altogether.
    """

    IDLE_S = 0.6

    def __init__(self):
        self.cond = threading.Condition()
        self.frame = None
        self.ctype = b"image/jpeg"
        self.seq = 0
        self.active = 0
        self.gen = 0
        self.frame_at = 0.0

    def _publish(self, data, ctype):
        self.frame = data
        self.ctype = ctype
        self.seq += 1
        self.frame_at = time.time()
        self.cond.notify_all()

    def run(self):
        threading.Thread(target=self._still, daemon=True).start()
        while True:
            self.gen += 1
            t = threading.Thread(target=self._segment, args=(self.gen,), daemon=True)
            t.start()
            deadline = time.time() + SEGMENT_S
            while time.time() < deadline and t.is_alive():
                time.sleep(0.5)
            if not t.is_alive():
                time.sleep(1.0)  # device not ready or the pipeline died: try again

    def _still(self):
        while True:
            time.sleep(0.2)
            if time.time() - self.frame_at < self.IDLE_S:
                continue
            try:
                png = subprocess.run(ADB + ["exec-out", "screencap", "-p"], capture_output=True, timeout=5).stdout
            except (subprocess.SubprocessError, OSError):
                continue
            if not png.startswith(b"\x89PNG"):
                time.sleep(1.0)
                continue
            with self.cond:
                if time.time() - self.frame_at >= self.IDLE_S:  # no motion frame arrived meanwhile
                    self._publish(png, b"image/png")

    def _segment(self, gen):
        rec = subprocess.Popen(
            ADB + ["exec-out", "screenrecord", "--output-format=h264", "--size", SIZE, "--bit-rate", "12000000",
                   "--time-limit", "180", "-"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        # -threads 1: with frame threading the decoder holds back one frame per core, so a transition on a
        # mostly still screen would arrive seconds late. No `-fflags nobuffer`: with this probe size ffmpeg 9
        # then decodes nothing. The stream is limited-range YUV; the MJPEG encoder only takes full range.
        enc = subprocess.Popen(
            ["ffmpeg", "-loglevel", "error", "-flags", "low_delay", "-probesize", "32", "-analyzeduration", "0",
             "-threads", "1", "-f", "h264", "-i", "-", "-fps_mode", "passthrough",
             "-vf", "scale=out_range=pc,format=yuvj420p", "-c:v", "mjpeg", "-threads", "1", "-q:v", "4",
             "-flush_packets", "1", "-f", "mpjpeg", "-"],
            stdin=rec.stdout, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        out = enc.stdout
        try:
            while True:
                line = out.readline()
                if not line:
                    return
                if not line.lower().startswith(b"content-length:"):
                    continue
                size = int(line.split(b":")[1])
                out.readline()  # blank line after the part headers
                data = out.read(size)
                if len(data) < size:
                    return
                with self.cond:
                    if gen < self.active:
                        return  # a newer segment has taken over
                    self.active = gen
                    self._publish(data, b"image/jpeg")
        finally:
            for p in (rec, enc):
                try:
                    p.kill()
                except OSError:
                    pass

    def wait(self, last):
        with self.cond:
            self.cond.wait_for(lambda: self.seq != last, timeout=1.0)
            return self.seq, self.frame, self.ctype


class State:
    """What the page needs to pick the step and the caption, taken from the app's own log."""

    def __init__(self):
        self.lock = threading.Condition()
        self.data = {
            "decision": None, "locked": False, "goPressed": False, "routeSent": False, "foreground": "",
            "stop": None, "rampAt": None, "rampSoc": None, "chargingAt": None, "goAt": None, "jumpAt": None, "log": "", "rev": 0,
            "dest": None, "online": None,  # None = not known yet; dest "" = the app reports no destination
        }

    def update(self, **kw):
        with self.lock:
            changed = False
            for k, v in kw.items():
                if self.data.get(k) != v:
                    self.data[k] = v
                    changed = True
            if changed:
                self.data["rev"] += 1
                self.lock.notify_all()

    def snapshot(self):
        with self.lock:
            d = dict(self.data)
        d["now"] = time.time()
        d["frameAge"] = round(time.time() - stream.frame_at, 1) if stream.frame_at else None
        return d

    def reset(self):
        self.update(decision=None, goPressed=False, routeSent=False, stop=None, rampAt=None, rampSoc=None, chargingAt=None, goAt=None, jumpAt=None)


stream = Stream()
state = State()
DECISION = re.compile(r"DECISION rule=(\S+) emphasis=(\S+) state=(\S+) soc=(\S+) A=(\S+) P=(\S+) Pmax=(\S+)")


def num(s):
    try:
        return float(s)
    except ValueError:
        return None


def watch_log():
    while True:
        subprocess.run(ADB + ["wait-for-device"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        p = subprocess.Popen(ADB + ["logcat", "-T", "1", "-v", "brief", "-s", "StayGo:I"], stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, text=True, errors="replace")
        for line in p.stdout:
            m = DECISION.search(line)
            if m:
                rule, emphasis, st, soc, a, pw, pmax = m.groups()
                d = {"rule": rule, "emphasis": emphasis, "state": st, "soc": num(soc), "a": num(a), "p": num(pw), "pmax": num(pmax)}
                now = time.time()
                with state.lock:
                    charging_at, go_at = state.data["chargingAt"], state.data["goAt"]
                charging = st not in ("NOT_CHARGING", "NO_DESTINATION", "WAITING_NAVI") or emphasis in ("STAY", "BOTH_STAY", "GO")
                state.update(decision=d,
                             chargingAt=charging_at or (now if charging else None),
                             goAt=go_at or (now if emphasis == "GO" else None))
            elif "UX requiresDO=" in line:
                state.update(locked="requiresDO=true" in line)
            elif "GO pressed" in line:
                state.update(goPressed=True)
            elif "route sent" in line:
                state.update(routeSent=True)
            elif "trip estSoc" in line:
                m = re.search(r"stop=(.*)$", line.strip())
                stop = m.group(1).strip() if m else "null"
                state.update(stop=None if stop == "null" else re.sub(r"\(.*?\)|전기차충전소", "", stop).strip())
            elif "destination " in line:
                m = re.search(r"destination (.*) \S+$", line.strip())
                if m:
                    state.update(dest="" if m.group(1) == "null" else m.group(1))
        time.sleep(1.0)


def watch_foreground():
    while True:
        try:
            out = subprocess.run(ADB + ["shell", "dumpsys", "activity", "activities"], capture_output=True, text=True, timeout=5).stdout
            m = re.search(r"topResumedActivity=.*? (\S+)/\S+", out)
            state.update(foreground=m.group(1) if m else "")
        except (subprocess.SubprocessError, OSError):
            pass
        time.sleep(1.0)


def watch_network():
    """The navigation computes routes on a server: without a default network the destination cannot be set."""
    while True:
        try:
            rc = subprocess.run(ADB + ["shell", "ping", "-c", "1", "-W", "2", "8.8.8.8"], capture_output=True, timeout=6).returncode
            state.update(online=rc == 0)
        except (subprocess.SubprocessError, OSError):
            pass
        time.sleep(10.0)


def run_live(cmd, soc=None):
    """Runs one demo_live.sh command; the last output line is shown to the presenter."""
    if cmd == "open":
        state.reset()
    if cmd == "ramp":
        state.update(rampAt=time.time())
    env = dict(os.environ, SERIAL=ADB[2], ADB=ADB[0])
    if cmd == "jump":
        # Presenter skips ahead: the feed restarts at `soc` % and follows the same curve from there. The app
        # still decides from its own inputs; it only sees the level step up.
        s = state.snapshot()
        if s.get("rampAt") is None:
            return state.update(log="jump: 충전을 먼저 시작하세요")
        if s.get("rampSoc") is not None and soc <= s["rampSoc"]:
            return state.update(log=f"jump: 이미 {s['rampSoc']}%")
        try:
            urllib.request.urlopen(urllib.request.Request(f"{CONSOLE}/vehicle/ev-battery?field=soc&value={int(soc)}", method="PUT"), timeout=2)
        except OSError as e:
            return state.update(log=f"jump: {e}"[:120])
        state.update(rampSoc=int(soc), jumpAt=time.time())
        env["START_KWH"] = f"{soc / 100 * CAP_KWH:.2f}"
        cmd = "ramp"
    p = subprocess.Popen(["/bin/bash", LIVE, cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env=env, cwd=ROOT)
    for line in p.stdout:
        line = line.strip()
        if line:
            state.update(log=f"{cmd}: {line}"[:120])
            m = re.search(r" SOC (\d+)% ", line) if cmd == "ramp" else None
            if m:
                state.update(rampSoc=int(m.group(1)))
    p.wait()
    if cmd == "stop":
        state.update(rampAt=None)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    recording_until = 0.0
    owner = None  # the stage page that drives the emulator: the one a key or a click was last made on

    def log_message(self, *args):
        pass

    def _send(self, code, ctype, body):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        url = urlparse(self.path)
        if url.path == "/":
            with open(os.path.join(HERE, "index.html"), "rb") as f:
                return self._send(200, "text/html; charset=utf-8", f.read())
        if url.path.startswith("/fonts/"):
            name = os.path.basename(url.path)
            path = os.path.join(FONTS, name)
            if name.endswith(".woff2") and os.path.isfile(path):
                with open(path, "rb") as f:
                    return self._send(200, "font/woff2", f.read())
            return self._send(404, "text/plain", b"not found")
        if url.path.startswith("/stills/"):
            name = os.path.basename(url.path)
            path = os.path.join(HERE, "stills", name)
            if name.endswith(".jpg") and os.path.isfile(path):
                with open(path, "rb") as f:
                    return self._send(200, "image/jpeg", f.read())
            return self._send(404, "text/plain", b"not found")
        if url.path == "/state":
            return self._send(200, "application/json", json.dumps(state.snapshot()).encode())
        if url.path == "/frames":
            # Frames as [4-byte length][1 byte: 0 JPEG, 1 PNG][data]. The page decodes them itself: an <img>
            # fed with multipart/x-mixed-replace shows only a fraction of the frames in Chrome.
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            last = -1
            try:
                while True:
                    last_new, frame, ctype = stream.wait(last)
                    if frame is None or last_new == last:
                        continue
                    last = last_new
                    self.wfile.write(len(frame).to_bytes(4, "big") + (b"\x01" if ctype == b"image/png" else b"\x00"))
                    self.wfile.write(frame)
            except (BrokenPipeError, ConnectionResetError, OSError):
                return
        return self._send(404, "text/plain", b"not found")

    def do_POST(self):
        url = urlparse(self.path)
        q = parse_qs(url.query)
        if url.path == "/recording":
            # stills.py holds the emulator while it records: an open stage page must not drive it meanwhile.
            Handler.recording_until = time.time() + 420 if q.get("on") == ["1"] else 0.0
            return self._send(200, "text/plain", b"ok")
        tool = q.get("tool") == ["1"]
        if time.time() < Handler.recording_until and not tool:
            state.update(log="녹화 장면을 받는 중: 조작이 잠겨 있습니다")
            return self._send(423, "text/plain", b"recording")
        # Several open pages would each run the demo by themselves and undo one another: only the page the
        # presenter last touched (m=1) is obeyed.
        cid = q.get("cid", [None])[0]
        if not tool and cid:
            if q.get("m") == ["1"] or Handler.owner is None:
                Handler.owner = cid
            elif cid != Handler.owner:
                return self._send(423, "text/plain", b"another page has control")
        if url.path == "/claim":
            return self._send(200, "text/plain", b"ok")
        if url.path == "/cmd":
            cmd = q.get("name", [""])[0]
            if cmd not in ("route", "open", "ramp", "jump", "stop", "drive", "park"):
                return self._send(400, "text/plain", b"unknown command")
            try:
                soc = float(q.get("soc", ["0"])[0])
            except ValueError:
                return self._send(400, "text/plain", b"bad soc")
            if cmd == "jump" and not 75 <= soc <= 89:
                return self._send(400, "text/plain", b"bad soc")
            threading.Thread(target=run_live, args=(cmd, soc), daemon=True).start()
            return self._send(200, "text/plain", b"ok")
        if url.path == "/tap":
            try:
                x = min(max(float(q["x"][0]), 0.0), 1.0)
                y = min(max(float(q["y"][0]), 0.0), 1.0)
            except (KeyError, ValueError):
                return self._send(400, "text/plain", b"bad tap")
            subprocess.Popen(ADB + ["shell", "input", "tap", str(int(x * DEVICE[0])), str(int(y * DEVICE[1]))])
            return self._send(200, "text/plain", b"ok")
        if url.path in ("/app", "/navi"):
            target = "ai.staygo.app/ai.staygo.MainActivity" if url.path == "/app" else "ai.umos.maps.android.navigation.app/.MainActivity"
            subprocess.Popen(ADB + ["shell", "am", "start", "-n", target], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return self._send(200, "text/plain", b"ok")
        return self._send(404, "text/plain", b"not found")


def main():
    for target in (stream.run, watch_log, watch_foreground, watch_network):
        threading.Thread(target=target, daemon=True).start()
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    server.daemon_threads = True
    print(f"stage: http://127.0.0.1:{PORT}  (device {ADB[2]})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        sys.exit(0)


if __name__ == "__main__":
    main()
