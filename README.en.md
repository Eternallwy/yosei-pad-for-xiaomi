<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="112" height="112" alt="Yosei-Mi" />
</p>

<h1 align="center">Yosei-Mi</h1>

<p align="center">
  <a href="README.md">简体中文</a> · <b>English</b>
</p>

<p align="center">
  Use your Mac full screen on a Xiaomi tablet. The desktop keeps its proportions when the toolbars or on-screen keyboard appear.
</p>

<p align="center">
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.32-pad.2-immersive.3/Yosei-Mi-0.9.32-UDP.apk"><b>Download Yosei-Mi 0.9.32 APK (UDP improvements)</b></a> ·
  <a href="#installation">Installation</a> ·
  <span>Android 10+ (API 29+)</span> ·
  <span>16 KB Page Size Ready</span> ·
  <span>arm64-v8a &amp; x86_64</span>
</p>

<p align="center">
  <b>On Xiaomi tablets, add “Yosei-Mi” to Game Space (游戏空间) after installation.</b>
</p>

---

## What's changed

This fork builds on Yosei Pad `v0.9.29-pad.2` and adapts the display and controls for Xiaomi tablets.

- **Fewer redundant UDP video retransmissions.** When the last packet of a frame arrives early, the client allows 8 ms for reordered packets to arrive before requesting missing ones. Retry intervals adapt to network latency. The client skips obsolete frames and delivers complete frames immediately.
- **Support for Yosei 0.9.32 and 0.9.29 on Mac.** With UDP enabled, the client drops stale video frames and waits for a fresh keyframe before switching between TCP and UDP. The desktop toolbar shows which transport is carrying the video.
- **Settings → About** now opens this fork on GitHub.
- **Full screen by default.** Once the desktop appears, the Android status and navigation bars and both app toolbars hide automatically. Swipe from the edge to reveal the system bars temporarily.
- **Toggle the toolbars.** Tap the desktop with **four fingers** or use the new **Android Back** shortcut. Repeat to hide the toolbars. Back dismisses the on-screen keyboard or session panel first when either is open.
- **Proportional scaling.** The desktop scales to fit the remaining space and stays centered when the toolbars or keyboard appear. The cursor, touch input and drop targets share the same bounds. Black margins can appear to preserve the aspect ratio.

On a Xiaomi Pad 6 Pro running Android 15, connected to Yosei `0.9.29` on Mac, the landscape desktop measured **2880 × 1800** full screen and **2512 × 1570** with both toolbars visible. Hiding them restored full screen. Both sizes kept the same 16∶10 aspect ratio.

## Upstream screenshots (2520 × 1680)

### Home, Multi-Device Grid, Built-in Tailscale & Settings

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/01-home-single.png" alt="Home Screen Device Card" />
      <br /><sub><b>Home "Computers"</b> · Liquid Glass device card with live desktop preview</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/02-home-multi-grid.png" alt="Adaptive Multi-Device Grid" />
      <br /><sub><b>Adaptive Multi-Device Grid</b> · 3 columns in landscape / 2 in portrait, smooth scrolling without clipping</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/04-builtin-tailscale.png" alt="Built-in Zero-Install Tailscale" />
      <br /><sub><b>Built-in Tailscale (tsnet)</b> · Coexists with system VPN and auto-probes online Macs running Yosei</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/05-settings.png" alt="Searchable Liquid Glass Settings" />
      <br /><sub><b>Searchable Liquid Glass Settings</b> · Noise XX encryption / UDP 7703 / Built-in Tailscale / Auto-Unlock</sub>
    </td>
  </tr>
</table>

### Remote Workspace Features

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/03-remote-desktop.png" alt="Low-Latency Retina Remote Desktop" />
      <br /><sub><b>Full-Screen Retina Remote Desktop</b> · Hardware low-latency HEVC 2520×1680 edge-to-edge rendering + native control bar</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/06-session-panel.png" alt="Live Session Control Panel" />
      <br /><sub><b>Live Session Control Panel</b> · UDP 7703 latency &amp; FPS / Mic / 1260×840 scaling / Direct Touch &amp; Trackpad toggle</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/10-app-switcher.png" alt="Mac App and Window Switcher" />
      <br /><sub><b>Mac App &amp; Window Switcher</b> · Liquid Glass app list with instant window switching</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/07-shortcuts-menu.png" alt="macOS Shortcuts Overlay" />
      <br /><sub><b>Liquid Glass Shortcuts Menu</b> · One-tap ⌘C/V/F/S, Spotlight, and App Switcher</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/08-keyboard-ime.png" alt="macOS Modifier Keys and CJK IME" />
      <br /><sub><b>Floating CJK IME + Per-App Shortcut Bar</b> · USB HID keycodes + CJK context prediction</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/11-unlock1-auto-unlock.png" alt="Native unlock/1 Auto-Unlock" />
      <br /><sub><b>Native <code>unlock/1</code> Screen Auto-Unlock</b> · Zero plaintext passwords, backed by Android Keystore P-256 hardware security</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/12-clarity-stress-test.png" alt="Retina Clarity and Color Grid Stress Test" />
      <br /><sub><b>Retina Clarity &amp; Color Stress Test</b> · High-density color grid and crisp small-font CJK rendering</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/09-gamepad-controller.png" alt="Built-in Virtual Gamepad" />
      <br /><sub><b>Built-in Virtual Gamepad</b> · Xbox / DualSense skins, screen overlay, and controller-only mode</sub>
    </td>
  </tr>
</table>

---

## Key Features (Parity with Native iOS / iPadOS Yosei)

### 1. End-to-End Encryption & Low-Latency Audio/Video Streaming
- **End-to-End Encryption Protocol**: `Noise_XX_25519_AESGCM_SHA256` handshake + 6-digit `CPace255` pairing + `DatagramCipher` (HKDF-SHA256 / AES-256-GCM with a 64-packet sliding replay window).
- **UDP 7703 Hardware Low-Latency HEVC Retina Video**: Prefers Qualcomm/platform `low_latency` hardware HEVC decoders with decoupled input/output threads; strictly validates HVCC length prefixes, inline parameter sets, and paced NACK recovery to eliminate black screens and decode artifacts.
- **Bidirectional 48 kHz Opus Audio**: Routes Mac audio to the tablet, Mac, or both, and streams the tablet's microphone back to the Mac.

### 2. Native Keyboard & Mouse, CJK IME Prediction & Touch Gestures
- **Complete USB HID Keycode Mapping**: Fully aligned with macOS `Yosei.app` v0.9.29 USB HID Usage IDs (Page `0x07`) and 5-bit modifier bitmask (`⌘ / ⌥ / ⌃ / ⇧ / Caps`), supporting external physical keyboards, custom shortcut bars, and quick-action menus.
- **CJK-Safe Context-Preserving IME**: The soft-keyboard bridge preserves committed text context and supports accurate Backspace synchronization, ensuring smooth associative prediction (`联想`) and candidate selection with CJK IMEs such as WeType and Gboard.
- **Dual Direct Touch & Trackpad Modes**: Supports 1–4 finger multitouch gestures (tap, two-finger right-click, three-finger middle-click/zoom, drag handoff), native hover and smooth scrolling for Bluetooth mice/trackpads, plus a built-in Xbox / DualSense on-screen virtual gamepad and test sandbox.

### 3. Bidirectional Clipboard Sync & Cross-App Drag-and-Drop
- **Two-Way Text & Image Sync**: Full implementation of the Yosei `0x05` / `0x08` (16 KiB stop-and-wait chunked transfer with ACK) clipboard protocol, with echo suppression for text and PNG images and ordered `⌘V` paste triggering on the Mac over TCP.
- **Cross-App Drag-and-Drop Paste**: Uses `requestDragAndDropPermissions` and `FileProvider` to drag images or text directly from screenshots, galleries, or split-screen apps into Mac windows.

### 4. Automatic Display Sizing & Window Auto-Fill
- **Dynamic Resolution Adaptation**: Uses `currentWindowMetrics` on Android 11+ to compute accurate virtual display logical point dimensions, dynamically reflowing via `t="canvas"` on orientation changes or split-screen resizes.
- **Auto-Fill Windows on Reconnect**: Aligns with the Mac `t="follow"` (`fill,caret,context`) control protocol so Mac windows automatically fill the tablet viewport upon reconnecting.

### 5. Zero-Install Built-in Tailscale (`tsnet`) & Service Probing
- **Pure Userspace WireGuard**: Ships with prebuilt Go `tailscale.com/tsnet` native libraries (`arm64-v8a` / `x86_64`, fully compliant with Android 15/16/17 **16 KB ELF page alignment**)—no standalone Tailscale app required, and no Android `VpnService` slot occupied (coexists cleanly with system proxy VPNs).
- **Smart Yosei Service Probing & Host-Key Deduplication**: Performs lightweight background Noise XX `msg1 → msg2` probes only against online Macs on your Tailnet (never triggering Mac pairing popups). Home "Computers" displays only Macs actively running Yosei, automatically merges them with LAN-paired hosts by static public key, and supports automatic failover when away from home; Settings retains full diagnostic status for all Tailnet peers.

### 6. Native `unlock/1` Lock Detection & Mac Auto-Unlock
- **Zero False Positives via Native Protocol**: Integrates with Mac Yosei v0.9.29's native `unlock/1` (`yosei.unlock.v1`) lock-state reporting and challenge-response unlock protocol—macOS accurately detects the lock screen and injects credentials securely via VirtualHID, never risking typing a password into a foreground app window.
- **Zero Plaintext Passwords with Hardware-Backed Keys**: The tablet never stores plaintext Mac passwords. During initial setup, macOS verifies and stores the password encrypted in `macOS Keychain`, while Android stores only a per-Mac **ECDSA P-256 (`secp256r1`)** signing key inside Android Keystore (TEE / StrongBox) and an `AES-256-GCM`-wrapped rotating split token. Works over both LAN and Tailscale with a top one-tap unlock pill prompt.

### 7. iOS 26 Liquid Glass Tablet UI
- AGSL spherical-lens refraction and chromatic dispersion glass effects (`LiquidGlass.kt`), a pure-vector SF-style icon set (`YoseiIcons.kt`), adaptive/monochrome launcher icons matching macOS `Yosei.app`, a responsive multi-column Home device grid (`LazyVerticalGrid`), and a built-in searchable Settings sheet.

---

## Installation

**[Download Yosei-Mi 0.9.32 APK (UDP improvements)](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.32-pad.2-immersive.3/Yosei-Mi-0.9.32-UDP.apk)** · [Release notes](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/tag/v0.9.32-pad.2-immersive.3) · [SHA-256 checksum](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.32-pad.2-immersive.3/Yosei-Mi-0.9.32-UDP.apk.sha256)

**Disconnect any active session, then install over the previous release or test build from this repository to keep your pairings and settings.** Android 13 and later use the new `CN=Eternallwy` certificate. Android 10–12L continue to use the previous certificate.

1. Open the downloaded APK on your tablet to install **Yosei-Mi**.
2. **On Xiaomi tablets, open Game Space (游戏空间) and add “Yosei-Mi” to the app list.**
3. Open **Yosei-Mi** and select your Mac. The first time you connect, enter the pairing code shown on your Mac.

You can install Yosei-Mi (`app.yosei.pad.immersive`) alongside the original. Each app keeps its own settings and pairings.

[GuangYiDing's releases](https://github.com/GuangYiDing/yosei-pad/releases/latest) provide the upstream APK without this fork's immersive changes.

- **Android Requirements**: Android 10 (API 29) or later, compatible with Android 15/16/17 16 KB page-size devices.
- **Mac Requirements**: macOS running [Yosei.app](https://yosei.app) `0.9.29` or `0.9.32`.

---

## Building & Verification

```bash
# 0. Enable the repo pre-commit verification hook (run once per clone)
git config core.hooksPath .githooks

# 1. Run the full mandatory verification gate (invariants + JVM unit tests + Go vet/race + Android Lint + Debug APK)
./scripts/verify.sh

# 2. Run the fast pre-commit check (invariants + JVM unit tests + Go vet/race)
./scripts/verify.sh --fast

# 3. Rebuild the built-in Go tsnet native library (requires Go + Android NDK; 16 KB page-alignment flags included)
./scripts/build-tsnet.sh
```

### Building a Signed Release APK

Provide signing credentials via environment variables (**never commit `.jks` files or passwords to the repository**):

```bash
export YOSEI_RELEASE_STORE_FILE="$HOME/.android/yosei-pad-release.jks"
export YOSEI_RELEASE_STORE_PASSWORD="..."
export YOSEI_RELEASE_KEY_ALIAS="yosei-pad"
export YOSEI_RELEASE_KEY_PASSWORD="..."

gradle :app:assembleRelease
```

---

## Project Structure

- `app/src/main/java/app/yosei/pad/crypto/` — `Curve25519`, `NoiseXX`, `CPace255`, `DatagramCipher`, `PairingStore`
- `app/src/main/java/app/yosei/pad/protocol/` — `YoseiWire`, `YoseiSession`, `YoseiUdpTransport`, `ClipboardTransferEngine`, `MacDiscovery`
- `app/src/main/java/app/yosei/pad/media/` — `HevcVideoDecoder`, `OpusAudioPlayer`, `OpusMicStreamer`
- `app/src/main/java/app/yosei/pad/input/` — `MacKeyMap` (USB HID), `TouchInputController`, `GamepadController`, `AppShortcuts`, `CustomKeyStore`
- `app/src/main/java/app/yosei/pad/tailnet/` — `BuiltInTailnetManager`, `TsnetNative`
- `app/src/main/java/app/yosei/pad/ui/` — `HomeScreen`, `RemoteDesktopScreen`, `SettingsSheet`, `LiquidGlass`, `PadUiLogic`, `YoseiIcons`
- `tsnet-android/` — Go `tailscale.com/tsnet` c-shared bridge and JNI glue layer

See [AGENTS.md](AGENTS.md) for full engineering standards and mandatory project invariants.

---

## Acknowledgments

Thank you to [GuangYiDing](https://github.com/GuangYiDing/yosei-pad) for open-sourcing **Yosei Pad** and bringing remote Mac access to Android tablets.
