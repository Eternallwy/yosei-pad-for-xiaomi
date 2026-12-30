#!/usr/bin/env python3
"""
Yosei Pad Mandatory Project Invariant Checker.

Fails with a non-zero exit code if any critical hidden-bug pattern regresses:
  INV-1: No DatagramSocket.send() outside YoseiUdpTransport's dedicated IO sender loop
  INV-2: No RuntimeShader() allocation inside Canvas { ... } draw blocks
  INV-3: AndroidManifest must keep android:allowBackup="false" (protects E2EE & WireGuard keys)
  INV-4: No unfreed C.CString() allocations in tsnet-android/*.go
  INV-5: Media cleanup must join worker threads BEFORE releasing MediaCodec / AudioRecord
  INV-6: Every persistent PadPreferences field must be serialized & deserialized in PadUiLogic
  INV-7: TouchInputController must gate directTouchWhenMouseConnected with isMouseConnected()
  INV-8: BuiltInTailnetManager.stop() must never call TsnetNative.nativeStop() synchronously on caller thread
"""

from __future__ import annotations

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
APP_SRC = ROOT / "app" / "src" / "main"
JAVA_SRC = APP_SRC / "java"
TSNET_DIR = ROOT / "tsnet-android"

failures: list[str] = []


def fail(inv: str, detail: str) -> None:
    failures.append(f"[{inv}] {detail}")


def check_inv1_no_main_thread_udp_send() -> None:
    udp_file = JAVA_SRC / "app/yosei/pad/protocol/YoseiUdpTransport.kt"
    for kt in JAVA_SRC.rglob("*.kt"):
        text = kt.read_text(encoding="utf-8")
        if ".send(DatagramPacket(" in text:
            if kt != udp_file:
                fail("INV-1", f"{kt.relative_to(ROOT)} calls DatagramSocket.send directly outside YoseiUdpTransport IO sender.")
    udp_text = udp_file.read_text(encoding="utf-8")
    # Ensure sendEncrypted/enqueueEncrypted does not call sock.send directly
    if "fun enqueueEncrypted(" not in udp_text or "outboundQueue.take()" not in udp_text:
        fail("INV-1", "YoseiUdpTransport must route outbound datagrams through outboundQueue + Dispatchers.IO sender loop.")
    if re.search(r"fun\s+send(Input|Mic|Gamepad)Datagram[\s\S]{0,600}sock\.send\(", udp_text):
        fail("INV-1", "YoseiUdpTransport public send*Datagram methods must never call sock.send() synchronously.")


def check_inv2_no_per_frame_runtime_shader() -> None:
    for kt in JAVA_SRC.rglob("*.kt"):
        text = kt.read_text(encoding="utf-8")
        if "RuntimeShader(" not in text:
            continue
        lines = text.splitlines()
        in_canvas = False
        brace_depth = 0
        for idx, line in enumerate(lines, start=1):
            if re.search(r"\bCanvas\s*\(", line):
                in_canvas = True
                brace_depth = line.count("{") - line.count("}")
                continue
            if in_canvas:
                if "RuntimeShader(" in line:
                    fail(
                        "INV-2",
                        f"{kt.relative_to(ROOT)}:{idx} allocates RuntimeShader inside Canvas draw block; cache it with remember().",
                    )
                brace_depth += line.count("{") - line.count("}")
                if brace_depth <= 0:
                    in_canvas = False


def check_inv3_no_allow_backup() -> None:
    manifest = APP_SRC / "AndroidManifest.xml"
    text = manifest.read_text(encoding="utf-8")
    if 'android:allowBackup="true"' in text:
        fail("INV-3", 'AndroidManifest.xml must not set android:allowBackup="true" (leaks Curve25519 & WireGuard keys).')
    if 'android:allowBackup="false"' not in text:
        fail("INV-3", 'AndroidManifest.xml must explicitly set android:allowBackup="false".')


def check_inv4_go_cstring_leaks() -> None:
    for go_file in TSNET_DIR.glob("*.go"):
        if go_file.name.endswith("_test.go"):
            continue
        text = go_file.read_text(encoding="utf-8")
        # Split by top-level func definitions
        funcs = re.split(r"(?m)^func\s+", text)
        for chunk in funcs[1:]:
            header = chunk.splitlines()[0]
            func_name = header.split("(")[0].strip()
            if "C.CString(" not in chunk:
                continue
            # Only YoseiTsnetGetStatusJson is allowed to return a C.CString (freed by YoseiTsnetFreeString in JNI)
            if func_name == "YoseiTsnetGetStatusJson":
                continue
            if "C.free(" not in chunk:
                fail(
                    "INV-4",
                    f"{go_file.relative_to(ROOT)} func {func_name} allocates C.CString without matching C.free.",
                )


def check_inv5_media_join_before_release() -> None:
    checks = [
        (JAVA_SRC / "app/yosei/pad/media/HevcVideoDecoder.kt", "releaseCodecLocked", "t.join(", "c?.release()"),
        (JAVA_SRC / "app/yosei/pad/media/OpusAudioPlayer.kt", "stopLocked", "thread.join(", "c?.release()"),
        (JAVA_SRC / "app/yosei/pad/media/OpusMicStreamer.kt", "stopLocked", "recT.join(", "audioRecord?.release()"),
    ]
    for path, fn_name, join_tok, release_tok in checks:
        text = path.read_text(encoding="utf-8")
        idx_fn = text.find(f"fun {fn_name}(")
        if idx_fn < 0:
            fail("INV-5", f"{path.relative_to(ROOT)} missing {fn_name}()")
            continue
        body = text[idx_fn:]
        idx_join = body.find(join_tok)
        idx_rel = body.find(release_tok)
        if idx_join < 0 or idx_rel < 0 or idx_join > idx_rel:
            fail(
                "INV-5",
                f"{path.relative_to(ROOT)}:{fn_name} must join worker thread ({join_tok}) BEFORE releasing ({release_tok}).",
            )


def check_inv6_preferences_persistence_coverage() -> None:
    theme_file = JAVA_SRC / "app/yosei/pad/ui/YoseiTheme.kt"
    logic_file = JAVA_SRC / "app/yosei/pad/ui/PadUiLogic.kt"
    theme_text = theme_file.read_text(encoding="utf-8")
    logic_text = logic_file.read_text(encoding="utf-8")

    m = re.search(r"data class PadPreferences\s*\(([\s\S]*?)\)\s*\{", theme_text)
    if not m:
        fail("INV-6", "Could not locate data class PadPreferences in YoseiTheme.kt")
        return

    # Intentionally session-ephemeral fields (must be documented explicitly here)
    ephemeral_fields = {"gameOverlayMode"}
    fields = re.findall(r"\bval\s+([A-Za-z0-9_]+)\s*:", m.group(1))
    if not fields:
        fail("INV-6", "Found zero fields in PadPreferences")
        return

    ser_match = re.search(r"fun serializePreferences[\s\S]*?fun deserializePreferences", logic_text)
    deser_match = re.search(r"fun deserializePreferences[\s\S]*$", logic_text)
    if not ser_match or not deser_match:
        fail("INV-6", "PadUiLogic must define serializePreferences and deserializePreferences")
        return

    ser_body = ser_match.group(0)
    deser_body = deser_match.group(0)

    for f in fields:
        if f in ephemeral_fields:
            continue
        if f"p.{f}" not in ser_body:
            fail("INV-6", f"PadPreferences.{f} is missing from PadUiLogic.serializePreferences().")
        if f"{f} =" not in deser_body:
            fail("INV-6", f"PadPreferences.{f} is missing from PadUiLogic.deserializePreferences().")


def check_inv7_trackpad_mouse_gate() -> None:
    touch_file = JAVA_SRC / "app/yosei/pad/input/TouchInputController.kt"
    text = touch_file.read_text(encoding="utf-8")
    if re.search(r"mode\s*==\s*TouchMode\.DIRECT\s*\|\|\s*directTouchWhenMouseConnected\b", text):
        fail(
            "INV-7",
            "TouchInputController must gate directTouchWhenMouseConnected with isMouseConnected() so Trackpad mode works without a mouse.",
        )


def check_inv8_tailnet_stop_off_main_thread() -> None:
    mgr_file = JAVA_SRC / "app/yosei/pad/tailnet/BuiltInTailnetManager.kt"
    text = mgr_file.read_text(encoding="utf-8")
    m = re.search(r"fun stop\((?:after: Job\? = null)?\)\s*\{([\s\S]*?)\n    \}", text)
    if not m:
        fail("INV-8", "Could not locate BuiltInTailnetManager.stop()")
        return
    body = m.group(1)
    if "nativeStop()" in body and "Thread(" not in body and "Dispatchers.IO" not in body:
        fail("INV-8", "BuiltInTailnetManager.stop() must invoke TsnetNative.nativeStop() off the Main Thread.")


def main() -> int:
    check_inv1_no_main_thread_udp_send()
    check_inv2_no_per_frame_runtime_shader()
    check_inv3_no_allow_backup()
    check_inv4_go_cstring_leaks()
    check_inv5_media_join_before_release()
    check_inv6_preferences_persistence_coverage()
    check_inv7_trackpad_mouse_gate()
    check_inv8_tailnet_stop_off_main_thread()

    if failures:
        print("FAILED project invariant checks:", file=sys.stderr)
        for item in failures:
            print(f"  - {item}", file=sys.stderr)
        return 1

    print("OK: All 8 mandatory project invariants passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
