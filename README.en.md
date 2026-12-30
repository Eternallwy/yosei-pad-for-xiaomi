<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="112" height="112" alt="Yosei-Mi" />
</p>

<h1 align="center">Yosei-Mi</h1>

<p align="center">
  <a href="README.md">简体中文</a> · <b>English</b>
</p>

<p align="center">Use your Mac full screen on a Xiaomi tablet. Tap with four fingers to show the controls. The desktop keeps its aspect ratio when the keyboard opens.</p>

<p align="center">
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk"><b>Download Yosei-Mi 0.9.36 APK</b></a> ·
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/tag/v0.9.36-pad.2-immersive.4">Release notes</a> ·
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk.sha256">SHA-256 file</a>
</p>

## Install or update

- **Tablet** — Android 10 (API 29) or later. A 64-bit device is recommended. Built-in Tailscale includes native libraries for `arm64-v8a` and `x86_64`.
- **Mac** — Run [Yosei](https://yosei.app) on macOS. This release targets Mac version `0.9.36` (3500) and retains compatibility paths for `0.9.29`, `0.9.32` and `0.9.35`. Some features require a newer host.
- **Upgrading from a previous release of this fork or Test32** — Save your work, choose **⋯ → Disconnect** on the tablet, then install the new APK over your existing copy. Keep the app installed to retain pairings and settings. Upstream Yosei Pad can be installed alongside Yosei-Mi and stores its own pairings.

1. Install the APK on your tablet. **On Xiaomi tablets, open Game Space (游戏空间) and add Yosei-Mi to the app list.**
2. For the first pairing, connect both devices to the same local network. Open Yosei on your Mac and allow connections.
3. Select the Mac on the tablet's home screen. If it doesn't appear, choose **＋ → Add by Address…** and enter the Mac's local address and port (default `7700`).
4. Enter the six-digit pairing code shown on the Mac. Once connected, **tap with four fingers** or use **Android Back** to toggle the toolbars. Back dismisses an open panel or keyboard first.

## Inside this release

The session sidebar and settings follow the layout of Yosei for iOS 1.1. Tap **the Mac’s name** at the top of the sidebar to open Connection and adjust picture quality. Back returns to the previous scroll position. Done closes the panel.

<table>
  <tr>
    <th width="28%">Session sidebar</th>
    <th width="28%">Connection and quality</th>
    <th width="44%">Display size per Mac</th>
  </tr>
  <tr>
    <td valign="top"><a href="docs/screenshots/mi-session.png"><img src="docs/screenshots/mi-session.png" width="100%" alt="Session sidebar" /></a></td>
    <td valign="top"><a href="docs/screenshots/mi-connection.png"><img src="docs/screenshots/mi-connection.png" width="100%" alt="Connection and quality" /></a></td>
    <td valign="top"><a href="docs/screenshots/mi-display-size.png"><img src="docs/screenshots/mi-display-size.png" width="100%" alt="Display size per Mac" /></a></td>
  </tr>
</table>

These previews show the Chinese interface rendered by Android UI tests. Device names, addresses and latency are sample data. Select an image to enlarge it.

## Desktop, touch and picture quality

| Goal | Controls |
| --- | --- |
| Adjust text size | In **⋯ → Display Size**, tap the large A on the left for larger text or the small A on the right for more room. The center shows the size confirmed by the Mac. |
| Save a layout for one Mac | On the home screen, open **⋯ → Mac Settings… → Display Size**. Pick one of five presets or enable **Show All Resolutions** to choose from a longer list. **Use General Setting** restores the shared preference. |
| Switch input modes | Choose **Direct** or **Trackpad** under **⋯ → Touch**. Direct uses native touch when the host accepts it. This version improves event ordering during fast swipes, drags and releases. |
| Use two screens | In **⋯ → Screens**, choose **Beside Your Mac** for an extended desktop or **Only This Screen** to work from the tablet. The iOS screen mirroring option is unavailable in this build. |
| Move a window | On a regular desktop, choose **⋯ → Screens → Bring Windows Here**. The Mac manages the Dock and window placement. Full-screen apps and windows on other Spaces may stay where they are. |
| Check Mac status | During a session, see **Settings → Mac** for battery and lid wake status. Compatible hosts also support **Lock After Disconnecting**. |

### Picture quality by connection type

Open **Mac Settings… → Picture Quality** to save separate profiles for local networks, USB, Tailscale and private VPNs. During a session, open **⋯ → the Mac’s name** and turn off **Automatic** under **Picture** to edit the active profile. Turning Automatic back on keeps your manual choices.

| Setting | Options |
| --- | --- |
| Bit Rate | 1, 2, 4, 8, 15, 25, 40 or 60 Mbit/s |
| Frame Rate | 120, 60, 30 or 15 fps |
| Resolution | Full, Half When Moving or Half |
| Color | Standard. 10-bit is available over a local network or USB with HEVC Main10 decoding support. |

**Display Size changes the desktop layout. Resolution changes the video detail.** Use Display Size for larger text and Resolution for a sharper picture. Full still follows the capture size the Mac allows on that route. The 60 Mbit/s and 120 fps settings are ceilings. Actual rates vary with content and network conditions.

Set the virtual display refresh rate separately in **Settings → Display Size**. At 120 Hz, unsupported sizes are disabled. Wait for the Mac to confirm one change before choosing another size.

## Remote access and troubleshooting

- **Built-in Tailscale** — Sign in under **Settings → Connection → Built-in Tailscale** and refresh the device list. It leaves the Android system VPN slot available.
- **Standalone Tailscale** — Connect the VPN in the Tailscale app first. Under **Mac Settings… → Private VPN** for the paired Mac, save its Tailscale address and choose **Connect via Private VPN**. This uses the Private VPN picture profile. Check the Tailscale app for direct or relayed routing.

| Situation | What to do |
| --- | --- |
| Check access before leaving home | Open the paired Mac’s **⋯ → Away from Home…** to check its configured remote route. **Test Away Connection** retries without starting a desktop session or falling back to the LAN. |
| The session feels slow | Open **⋯ → the Mac’s name → Picture → Check Connection** to measure round-trip time. Use **View Connection Path** to inspect the transport. The latency check does not measure bandwidth. |
| The picture freezes after the first frame | Wait for any display resize to finish. On supported hosts, tap **⋯ → the Mac’s name → Refresh Session** once. **Refresh Requested** means the request was queued. Check the picture to confirm recovery. |

UDP video supports redundant recovery data, missing-fragment retransmission and keyframe recovery. The stream may switch to TCP as network conditions change. For persistent blur or lag, try Automatic and check latency on the current route.

## Keyboard, audio and desktop previews

- **Keyboard and shortcuts** — Use an external keyboard or mouse, a Chinese input method or custom shortcuts. The Mac’s home-screen menu also offers keyboard and trackpad or controller modes.
- **Audio and clipboard** — Play sound on the tablet, the Mac or both. Enable microphone forwarding as needed. Clipboard sync supports text and images in both directions.
- **Desktop previews** — Search settings for **Show Mac Preview**. When enabled, you can save the current view as that Mac’s cover. Turning previews off clears cached previews and wallpapers on the tablet.

<details>
<summary>Optional · Import wallpapers from your Mac over USB</summary>

Enable **Show Mac Preview**, install Python 3 and Android Platform Tools on the Mac and connect the tablet with USB debugging authorized. Run the [wallpaper script](scripts/sync-wallpapers.command) from the root of the repository.

```sh
python3 scripts/sync-wallpapers.command --check
python3 scripts/sync-wallpapers.command
```

The first command checks the Mac’s local Yosei cache. The second identifies the tablet and asks for confirmation before copying wallpaper images. The app matches them against desktop information from the host and uses a fallback transition when a wallpaper is missing.

</details>

## Upstream screenshots (2520 × 1680)

<details>
  <summary>View 12 images from upstream Yosei Pad. Some menus differ from the current Xiaomi build.</summary>

<table>
  <tr>
    <td width="50%"><img src="docs/screenshots/01-home-single.png" alt="Home Screen Device Card" /></td>
    <td width="50%"><img src="docs/screenshots/02-home-multi-grid.png" alt="Adaptive Multi-Device Grid" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/04-builtin-tailscale.png" alt="Built-in Zero-Install Tailscale" /></td>
    <td width="50%"><img src="docs/screenshots/05-settings.png" alt="Searchable Liquid Glass Settings" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/03-remote-desktop.png" alt="Low-Latency Retina Remote Desktop" /></td>
    <td width="50%"><img src="docs/screenshots/06-session-panel.png" alt="Live Session Control Panel" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/10-app-switcher.png" alt="Mac App and Window Switcher" /></td>
    <td width="50%"><img src="docs/screenshots/07-shortcuts-menu.png" alt="macOS Shortcuts Overlay" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/08-keyboard-ime.png" alt="macOS Modifier Keys and CJK IME" /></td>
    <td width="50%"><img src="docs/screenshots/11-unlock1-auto-unlock.png" alt="Native unlock/1 Auto-Unlock" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/12-clarity-stress-test.png" alt="Retina Clarity and Color Grid Stress Test" /></td>
    <td width="50%"><img src="docs/screenshots/09-gamepad-controller.png" alt="Built-in Virtual Gamepad" /></td>
  </tr>
</table>

</details>

## Signing and download verification

Package `app.yosei.pad.immersive`, version `0.9.36-pad.2-immersive.4` (`versionCode 41`). Android 13 and later use the `CN=Eternallwy` certificate. Android 10 through 12L use the original signing certificate.

Save the [APK](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk) and [SHA-256 file](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk.sha256) in the same directory. Run the following command there and look for `OK`.

```sh
shasum -a 256 -c Yosei-Mi-0.9.36.apk.sha256
```

## Build locally

Use JDK 21, Android SDK Platform 37, Gradle 9.4.1 and the Go version in [go.mod](tsnet-android/go.mod). The built-in Tailscale libraries are included. Install the Android NDK and run `./scripts/build-tsnet.sh` if you change the Go bridge.

```sh
git config core.hooksPath .githooks
./scripts/verify.sh --fast
./scripts/verify.sh
gradle :app:assembleRelease
```

The fast check runs project invariants, JVM tests and Go checks. Full verification adds Android Lint and a debug build. Release outputs are in `app/build/outputs/apk/release/`. For your own signing key, set `YOSEI_RELEASE_STORE_FILE`, `YOSEI_RELEASE_STORE_PASSWORD`, `YOSEI_RELEASE_KEY_ALIAS` and `YOSEI_RELEASE_KEY_PASSWORD` in the environment. Keep keys and passwords out of Git. Builds signed with a different key cannot update this repository’s APK in place.

[Android source](app/src/main/java/app/yosei/pad) · [Built-in Tailscale](tsnet-android) · [Build and verification scripts](scripts) · [Engineering guide](AGENTS.md) · [Community](https://linux.do)

## Acknowledgments

Thank you to Tomas Truben for creating [Yosei](https://yosei.app), the remote workspace for Mac.

Special thanks to [GuangYiDing](https://github.com/GuangYiDing/yosei-pad) for open-sourcing **Yosei Pad**. Yosei-Mi builds on `v0.9.29-pad.2` and carries forward the Android client, connection protocol and interaction design.
