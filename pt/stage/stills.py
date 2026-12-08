#!/usr/bin/env python3
"""Records the first scene of each page of the stage from the running emulator into pt/stage/stills/.

The stage shows these (marked 「녹화 화면」) while the live app has not reached a page yet, or after the
presenter steps back. Run with stage.py up and the route set (`demo_live.sh route`); it plays the whole run
once at the real pace, without jumps, so each frame is the moment that page begins (about five minutes).
Record again whenever the app's UI changes.
"""
import json
import os
import subprocess
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "stills")
ADB = [os.environ.get("ADB", "adb"), "-s", os.environ.get("SERIAL", "emulator-5560")]
STAGE = "http://127.0.0.1:" + os.environ.get("PORT", "8765")


def post(path):
    path += ("&" if "?" in path else "?") + "tool=1"  # passes the stage's lock while recording
    urllib.request.urlopen(urllib.request.Request(STAGE + path, method="POST"), timeout=5).read()


def state():
    return json.load(urllib.request.urlopen(STAGE + "/state", timeout=5))


def shot(page):
    png = subprocess.run(ADB + ["exec-out", "screencap", "-p"], capture_output=True, timeout=10).stdout
    path = os.path.join(OUT, f"{page}.jpg")
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "png_pipe", "-i", "-", "-vf", "scale=1920:1080",
                    "-q:v", "3", "-update", "1", path], input=png, check=True)
    print(f"page {page}: {os.path.getsize(path) // 1024} kB", flush=True)


def wait_for(test, limit, what):
    end = time.time() + limit
    while time.time() < end:
        s = state()
        if test(s, s.get("decision") or {}):
            return
        time.sleep(0.4)
    raise SystemExit(f"timed out waiting for {what}")


def main():
    os.makedirs(OUT, exist_ok=True)
    post("/cmd?name=open")
    time.sleep(9)
    if not state().get("dest"):
        raise SystemExit("no destination: run demo_live.sh route first")
    shot(0)
    post("/cmd?name=ramp")
    time.sleep(5)  # the app shows 「충전 확인 중」 once it has seen the level go up
    shot(1)
    wait_for(lambda s, d: d.get("emphasis") == "STAY", 60, "STAY")
    time.sleep(5)  # the power chart stays empty for the first seconds
    shot(3)
    post("/tap?x=0.50&y=0.81")  # the Stay button: its notice is kept as a patch for the recorded pages
    time.sleep(1.2)
    png = subprocess.run(ADB + ["exec-out", "screencap", "-p"], capture_output=True, timeout=10).stdout
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "png_pipe", "-i", "-", "-vf", "crop=790:116:1300:980",
                    "-q:v", "2", "-update", "1", os.path.join(OUT, "stay_toast.jpg")], input=png, check=True)
    wait_for(lambda s, d: (s.get("rampSoc") or 0) >= 78, 90, "78 %")  # the power starts to fall here
    time.sleep(1.5)
    shot(4)
    wait_for(lambda s, d: (s.get("rampSoc") or 0) >= 81, 150, "81 %")
    time.sleep(1.5)
    shot(5)
    wait_for(lambda s, d: d.get("state") == "RESERVE_MET_POWER_LOW", 180, "GO")
    time.sleep(6)  # after the "지금 출발해도 돼요" notice (4 s) has gone: a recorded frame would keep it up
    shot(6)
    time.sleep(1)
    post("/tap?x=0.8203&y=0.8090")
    wait_for(lambda s, d: "navigation" in (s.get("foreground") or ""), 15, "the navigation")
    time.sleep(7)  # the route preview takes a few seconds to draw
    shot(7)
    post("/cmd?name=stop")
    time.sleep(1)
    post("/app")
    time.sleep(3)
    post("/cmd?name=drive")
    wait_for(lambda s, d: s.get("locked"), 15, "the drive lock")
    time.sleep(1.5)
    shot(8)
    post("/cmd?name=park")
    time.sleep(3)
    post("/cmd?name=open")


if __name__ == "__main__":
    post("/recording?on=1")
    try:
        main()
    finally:
        post("/recording?on=0")
