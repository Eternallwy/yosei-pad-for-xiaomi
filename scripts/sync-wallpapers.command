#!/usr/bin/env python3
"""Copy indexed Yosei JPEGs to one authorized USB tablet. No network service or pairing data."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import subprocess
import sys


PACKAGE = "app.yosei.pad.immersive"
INBOX = f"/sdcard/Android/data/{PACKAGE}/cache/yosei-wallpaper-import-v1"
MAX_JPEG = 2 * 1024 * 1024
MAX_TOTAL = 24 * 1024 * 1024
MAX_FILES = 24


def read_bounded(path, limit):
    # Keep the exact bytes checked in memory until the transfer finishes.
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as stream:
            info = os.fstat(fd)
            if stat.S_ISREG(info.st_mode) and 0 < info.st_size <= limit:
                data = stream.read(limit + 1)
                if len(data) == info.st_size:
                    return data
    except OSError:
        pass
    return b""


def cache_images():
    root = Path.home() / "Library/Caches/Yosei/Wallpapers"
    if not root.is_dir() or root.resolve() != root:
        return []
    newest = {}
    for index in root.glob("*.json"):
        try:
            parsed = json.loads(read_bounded(index, 4 * 1024 * 1024))
        except (UnicodeError, ValueError, RecursionError):
            continue
        if not isinstance(parsed, dict) or not isinstance(parsed.get("entries"), list):
            continue
        for item in parsed["entries"]:
            if not isinstance(item, dict):
                continue
            key, timestamp = item.get("hash"), item.get("at", 0)
            if not isinstance(key, str) or not re.fullmatch("[0-9a-f]{16}", key):
                continue
            if not isinstance(timestamp, (int, float)) or not 0 <= timestamp < math.inf:
                continue
            newest[key] = max(timestamp, newest.get(key, 0))

    images = []
    remaining = MAX_TOTAL
    for key in sorted(newest, key=newest.get, reverse=True):
        data = read_bounded(root / (key + ".jpg"), min(remaining, MAX_JPEG))
        if not (data.startswith(b"\xff\xd8\xff") and data.endswith(b"\xff\xd9")):
            continue
        digest = hashlib.sha256(data).hexdigest()
        if digest[:16] != key:
            continue
        images.append((digest, data))
        remaining -= len(data)
        if len(images) == MAX_FILES or not remaining:
            break
    return images


def run(args, data=b""):
    # Never send the cached files to a remote adb server selected in the environment.
    env = os.environ.copy()
    for key in ("ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT", "ANDROID_SERIAL"):
        env.pop(key, None)
    result = subprocess.run(args, input=data, capture_output=True, timeout=30, env=env, check=True)
    return result.stdout.decode("utf-8", "replace").strip()


def select_tablet(serial):
    adb = shutil.which("adb", path=os.environ.get("PATH", "") + ":/opt/homebrew/bin:/usr/local/bin")
    if not adb:
        raise RuntimeError("未找到 adb，请先安装 Android Platform Tools。")
    choices = []
    for line in run([adb, "devices", "-l"]).splitlines():
        fields = line.split()
        if len(fields) < 3 or fields[1] != "device":
            continue
        name = fields[0]
        if serial is not None and serial != name:
            continue
        props = dict(field.split(":", 1) for field in fields[2:] if ":" in field)
        transport = props.get("transport_id", "")
        if not props.get("usb") or not transport.isdecimal():
            continue
        if ":" in name or name.startswith("emulator-") or "._tcp" in name:
            continue
        choices.append((transport, props.get("model", "Android 平板")))
    if not choices:
        raise RuntimeError("没有找到已授权的 USB 平板。请连接数据线、解锁平板并允许 USB 调试。")
    if len(choices) != 1:
        raise RuntimeError("检测到多台设备。请只连接目标平板，或用 --serial 指定设备。")
    transport, model = choices[0]
    # Pin the physical transport so an unplug/reconnect cannot silently redirect a write.
    shell = [adb, "-t", transport, "shell", "-T"]
    version = re.search(r"\bversionCode=(\d+)", run(shell + [f"dumpsys package {PACKAGE}"]))
    if not version or int(version.group(1)) < 20:
        raise RuntimeError("请先在平板安装 Yosei-Mi Test13 或更新版本。")
    if run(shell + [f"test -d {INBOX} && test ! -L {INBOX} && echo ok || echo missing"]) != "ok":
        raise RuntimeError("请先打开 Yosei-Mi 并开启「显示 Mac 预览」，再运行同步。")
    return shell, model if model.isprintable() else "Android 平板"


def upload(shell, digest, data):
    # Android shell v2 without a PTY sends the JPEG byte-for-byte on stdin.
    # Only a verified complete file becomes visible as a JPEG to the app.
    temp = ".incoming-" + secrets.token_hex(12) + ".tmp"
    target = digest[:16] + ".jpg"
    script = f"""set -e
test ! -L {INBOX}
cd {INBOX}
test ! -d {target}
test ! -L {target}
set -C
trap 'rm -f {temp}' EXIT
cat > {temp}
sum=$(sha256sum {temp})
test "${{sum%% *}}" = {digest}
mv -f {temp} {target}
echo ok"""
    if run(shell + [script], data) != "ok":
        raise RuntimeError("设备没有确认写入。请检查 USB 连接和剩余空间。")


def main():
    parser = argparse.ArgumentParser(description="将本机 Yosei 缓存的壁纸一次性同步到 USB 平板。")
    parser.add_argument("--check", action="store_true", help="仅检查 Mac 本地缓存，不连接设备")
    parser.add_argument("--serial", help="多台 USB 设备时指定目标平板")
    parser.add_argument("--yes", action="store_true", help="确认将本地壁纸同步到选定平板")
    args = parser.parse_args()
    images = cache_images()
    if not images:
        raise RuntimeError("未找到可同步的壁纸。请先用 Yosei 连接这台 Mac，停留在能看到桌面背景的画面。")
    print(f"已核验 {len(images)} 张壁纸，共 {sum(len(data) for _, data in images) / 1024:.0f} KiB。")
    if args.check:
        return
    shell, model = select_tablet(args.serial)
    print(f"将同步到 {model} 的 Yosei-Mi 缓存。仅复制壁纸图片，不复制桌面截图或配对信息。")
    if not args.yes and input("确认同步？输入 y 继续，按回车取消。 ").strip().lower() != "y":
        print("已取消。")
        return
    for digest, data in images:
        upload(shell, digest, data)
    print(f"已传输并校验 {len(images)} 张。连接这台 Mac 后，Yosei-Mi 会按当前桌面的壁纸信息匹配图片。")


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        sys.exit("同步已中止。")
    except RuntimeError as error:
        sys.exit(str(error))
    except (OSError, subprocess.SubprocessError):
        sys.exit("同步未完成。请检查 USB 授权、应用版本和存储空间后重试。")
