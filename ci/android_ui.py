"""Exercise the real Android UI on a fresh disposable runner only."""
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "local.relay.voice"
serial = subprocess.check_output(["adb", "get-serialno"], text=True).strip()
if os.getenv("GITHUB_ACTIONS") != "true" or not re.fullmatch("emulator-[0-9]+", serial):
    raise SystemExit("Requires a disposable CI emulator")


def adb(*args):
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=45, text=True)


def find(label, scroll=False, state=None):
    for attempt in range(5):
        adb("shell", "uiautomator", "dump", "/sdcard/window.xml")
        root = ET.fromstring(adb("exec-out", "cat", "/sdcard/window.xml"))
        labels = []
        for node in root.iter("node"):
            if node.get("package") != PACKAGE:
                continue
            for key in ("text", "content-desc"):
                value = node.get(key, "").strip()
                if value:
                    labels.append(value[:55])
                if state is not None and key == "content-desc" and value.startswith(label + ". ") and value.endswith(". " + state):
                    return node
                if state is None and value.casefold() == label.casefold():
                    return node
        if scroll and labels:
            adb("shell", "input", "swipe", "520", "1860", "520", "980", "350")
        time.sleep(.4)
    raise AssertionError(f"Missing {label!r}, visible controls {labels}")


def tap(label, scroll=False):
    node = find(label, scroll)
    assert node.get("enabled") == "true", label
    x, y, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds")))
    print("Tap", label, flush=True)
    adb("shell", "input", "tap", str((x+right)//2), str((y+bottom)//2))
    time.sleep(.4)


adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
adb("shell", "svc", "wifi", "disable")
adb("shell", "wm", "size", "1080x2400")
adb("shell", "wm", "density", "300")
adb("install", "android/build/Relay.apk")
adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.Main")
assert find("Continue").get("enabled") == "false"
tap("I have an amateur radio license", True)
tap("Continue")
tap("Start fresh")
find("Your station")
tap("Back")
tap("Skip setup")
tap("Settings")
find("RadioID lookup", True, "On")
tap("RadioID lookup")
find("RadioID lookup", state="Off")
tap("RadioID lookup")
find("D-STAR first names", state="On")
find("System Fusion first names", state="On")
find("M17 first names", state="On")
tap("Search settings")
adb("shell", "input", "text", "tests")
tap("Audio tests")
find("Offline audio test")
find("Private echo")
tap("Offline audio test")
tap("Transmit EQ")
tap("Reset to flat")
tap("Cancel")
find("Transmit EQ")
find("Allow microphone")
