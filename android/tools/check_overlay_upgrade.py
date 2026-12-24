"""Install v2.0.24 and upgrade in-place on a disposable CI emulator.
Only synthetic fixtures are written. No release signing secrets or real user data.
"""
import argparse
import json
import re
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PKG = "com.wangshaojie.libretv"
COMP = PKG + "/.MainActivity"
PREFS = "shared_prefs/libretv.xml"
SOURCE = "https://example.invalid/upgrade-cms"
DISABLED = "https://example.invalid/upgrade-disabled"
MEDIA = "https://example.invalid/upgrade-video.mp4"
ITEM = dict(title="验收影片", url=MEDIA, source=SOURCE, sourceName="验收源",
            vodId="upgrade-42", live=False, webpage=False, seriesName="验收影片",
            episodeName="第1集", headers={})
SOURCES = [dict(type="vod", name="验收源", url=SOURCE, enabled=True),
           dict(type="vod", name="停用验收源", url=DISABLED, enabled=False)]

def adb(*args, data=None, timeout=90):
    result = subprocess.run(["adb", *args], input=data, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f"adb {args[0]} failed ({result.returncode}): {result.stdout.decode('utf-8', 'replace')}")
    return result.stdout

def shell(*args):
    return adb("shell", *args).decode("utf-8", "replace")

def package_state(code):
    info = shell("dumpsys", "package", PKG)
    assert re.search(r"\bversionCode=" + str(code) + r"\b", info), info
    uid = re.search(r"\buserId=(\d+)", info)
    assert uid, "Missing installed app UID"
    return uid.group(1)

def launch():
    start = shell("am", "start", "-W", "-n", COMP)
    assert "Status: ok" in start, start
    # Verify the app actually remains foreground after initialization, not just
    # that ActivityManager accepted an Intent.
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        info = shell("dumpsys", "activity", "activities")
        if any(PKG in line and "ResumedActivity" in line for line in info.splitlines()):
            return
        time.sleep(0.5)
    raise AssertionError("MainActivity did not become resumed")

def read_prefs():
    data = adb("exec-out", "run-as", PKG, "cat", PREFS)
    root = ET.fromstring(data)
    return {x.attrib["name"]: (x.text or "" if x.tag == "string" else x.attrib.get("value"))
            for x in root}

def expect_preserved():
    prefs = read_prefs()
    for value in ("favorites", "history"):
        assert json.loads(prefs[value]) == [ITEM], f"{value} changed"
    assert prefs["position:" + MEDIA] == "12345", "Resume position changed"
    assert json.loads(prefs["searches"]) == ["验收搜索"], "Search history changed"
    all_sources = json.loads(prefs["sources"])
    for expected in SOURCES:
        matched = [s for s in all_sources if s.get("type") == "vod" and s.get("url") == expected["url"]]
        assert len(matched) == 1, f"Missing or duplicate source: {expected['name']}"
        assert all(matched[0].get(k) == v for k, v in expected.items()), f"Source changed: {expected['name']}"

def seed():
    # Seed a fresh baseline install before its first launch. In particular,
    # TV boot can leave asynchronous first-launch SharedPreferences writes in
    # flight; overwriting an initialized XML file risks racing its writer.
    shell("am", "force-stop", PKG)
    root = ET.Element("map")
    for key, value in dict(sources=SOURCES, favorites=[ITEM], history=[ITEM],
                           searches=["验收搜索"], preferences={"discoverMode": "cms"},
                           **{"official-sources-synced-at": {"at": int(time.time()*1000)}}).items():
        ET.SubElement(root, "string", name=key).text = json.dumps(value, ensure_ascii=False)
    ET.SubElement(root, "boolean", name="presets-1.0.1", value="true")
    ET.SubElement(root, "long", name="position:" + MEDIA, value="12345")
    data = ET.tostring(root, encoding="utf-8", xml_declaration=True) + b"\n"
    shell("run-as", PKG, "mkdir", "-p", "shared_prefs")
    temp = PREFS + ".fixture"
    # adb push is a file transfer rather than a shell stdin stream. The
    # temporary file is only synthetic CI data and is removed immediately.
    remote = "/data/local/tmp/libretv-upgrade-fixture.xml"
    with tempfile.TemporaryDirectory() as directory:
        local = Path(directory) / "fixture.xml"
        local.write_bytes(data)
        adb("push", str(local), remote)
    try:
        shell("chmod", "644", remote)
        assert adb("exec-out", "cat", remote) == data, "adb push fixture differs"
        shell("run-as", PKG, "cp", remote, temp)
    finally:
        shell("rm", "-f", remote)
    # Verify transfer completed, then publish the fixture atomically.
    actual = adb("exec-out", "run-as", PKG, "cat", temp)
    assert actual == data, f"Incomplete fixture transfer: expected {len(data)} bytes, read {len(actual)}; head={actual[:100]!r}"
    shell("run-as", PKG, "mv", temp, PREFS)
    expect_preserved()

def install(path, replace=False):
    command = ["install"] + (["-r"] if replace else []) + [str(path)]
    output = adb(*command).decode("utf-8", "replace")
    assert "Success" in output, output

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    # Refuse to wipe or overwrite a preexisting app. This runs only on the fresh CI AVD.
    assert "package:" + PKG not in shell("pm", "list", "packages", PKG).splitlines(), "Expected clean emulator"
    install(args.baseline)
    baseline_uid = package_state(29)
    seed()
    launch()
    expect_preserved()
    print("Baseline v2.0.24: source/favorite/history/position/search preserved after launch", flush=True)
    shell("am", "force-stop", PKG)
    install(args.candidate, replace=True)
    assert package_state(44) == baseline_uid, "Package UID changed during upgrade"
    expect_preserved()
    launch()
    expect_preserved()
    shell("am", "force-stop", PKG)
    launch()
    expect_preserved()
    print("PASS: actual adb install -r 29 -> 44, same UID, all five user-data groups survive two launches", flush=True)
    # The subsequent regression suite expects a fresh app. This is a disposable
    # CI emulator; cleanup happens only after the upgrade assertions pass.
    assert "Success" in shell("pm", "clear", PKG)

if __name__ == "__main__":
    main()
