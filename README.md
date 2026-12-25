<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="112" height="112" alt="Yosei-Mi" />
</p>

<h1 align="center">Yosei-Mi</h1>

<p align="center">
  <b>简体中文</b> · <a href="README.en.md">English</a>
</p>

<p align="center">
  在小米平板上全屏使用 Mac，调出工具栏或软键盘时也能保持桌面原有比例。
</p>

<p align="center">
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.32-pad.2-immersive.3/Yosei-Mi-0.9.32-UDP.apk"><b>下载 Yosei-Mi 0.9.32 正式版 APK（UDP 优化）</b></a> ·
  <a href="#下载与安装">安装说明</a> ·
  <span>Android 10+ (API 29+)</span> ·
  <span>16 KB Page Size Ready</span> ·
  <span>arm64-v8a &amp; x86_64</span>
</p>

<p align="center">
  <b>在小米平板上安装后，请将「Yosei-Mi」加入「游戏空间」。</b>
</p>

---

## Yosei-Mi 的改动

本分支基于 Yosei Pad `v0.9.29-pad.2`，针对小米平板优化了全屏显示和触控操作。

- **减少 UDP 视频的重复补包**。如果最后一个分片提前到达，客户端会给乱序分片留出 8 毫秒，再请求缺失的部分。后续重试间隔随网络延迟调整，过期的画面不再请求重传。按顺序到达的完整画面无需等待。
- **适配 Mac 端 Yosei 0.9.32，保留 0.9.29 兼容性**。开启 UDP 后，客户端会丢弃迟到的旧视频帧，在收到新关键帧时才切换 TCP 和 UDP。桌面工具栏显示当前画面实际使用的传输方式。
- **设置 → 关于** 可以直接打开本项目的 GitHub 仓库。
- **进入桌面后默认全屏**，自动隐藏 Android 状态栏、导航栏和应用的上下工具栏。从屏幕边缘滑动可以临时唤出系统栏。
- **四指轻点画面**即可显示或收起上下工具栏。也可以用 **Android 返回键或返回手势**切换工具栏。软键盘或会话面板打开时，返回操作会优先关闭它们。
- **桌面始终保持原有比例**。工具栏或软键盘占用空间时，画面会等比缩小并居中，边缘可能留黑。光标、触控和拖放位置会随画面一起调整。

在小米平板 6 Pro（Android 15）上连接 Mac 端 Yosei `0.9.29` 横屏实测，桌面全屏时为 **2880 × 1800**，展开上下工具栏后为 **2512 × 1570**，收起后恢复全屏。两种尺寸都保持 **16∶10**。

## 上游实机演示截图（2520×1680 实拍，隐私已脱敏）

### 首页、多设备、内置 Tailscale 与设置

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/01-home-single.png" alt="首页设备展示" />
      <br /><sub><b>首页「电脑」</b> · Liquid Glass 质感卡片与实时桌面预览</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/02-home-multi-grid.png" alt="多设备自适应网格" />
      <br /><sub><b>多设备自适应网格</b> · 横屏 3 列 / 竖屏 2 列，顺滑滚动无遮挡</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/04-builtin-tailscale.png" alt="内置免安装 Tailscale" />
      <br /><sub><b>内置 Tailscale (tsnet)</b> · 与系统 VPN 共存，自动探测已开 Yosei 的在线 Mac</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/05-settings.png" alt="可搜索 Liquid Glass 设置" />
      <br /><sub><b>可搜索 Liquid Glass 设置</b> · Noise XX 加密 / UDP 7703 / 内置 Tailscale / 自动解锁</sub>
    </td>
  </tr>
</table>

### 连接后的远程工作空间功能

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/03-remote-desktop.png" alt="低延迟 Retina 远程桌面" />
      <br /><sub><b>Retina 满屏远程桌面</b> · 硬件低延迟 HEVC 2520×1680 无黑边渲染 + 原生控制栏</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/06-session-panel.png" alt="实时会话控制面板" />
      <br /><sub><b>实时会话控制面板</b> · UDP 7703 延迟与帧率 / 麦克风 / 1260×840 缩放 / 直接与触控板切换</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/10-app-switcher.png" alt="切换 Mac App 与窗口" />
      <br /><sub><b>切换 Mac App 与窗口</b> · Liquid Glass 应用列表与窗口快速切换</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/07-shortcuts-menu.png" alt="macOS 快捷键浮层" />
      <br /><sub><b>Liquid Glass 快捷键菜单</b> · 一键触发 ⌘C/V/F/S、Spotlight 与切换 App</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/08-keyboard-ime.png" alt="macOS 修饰键与中文输入法" />
      <br /><sub><b>悬浮中文输入法 + 随 App 切换专属按键条</b> · USB HID 键码 + CJK 上下文联想</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/11-unlock1-auto-unlock.png" alt="原生 unlock/1 锁屏自动解锁" />
      <br /><sub><b>原生 <code>unlock/1</code> 锁屏自动解锁</b> · 零明文密码，Android Keystore P-256 硬件安全区保护</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/12-clarity-stress-test.png" alt="Retina 中文锐度与色彩网格实测" />
      <br /><sub><b>Retina 清晰度与色彩压测</b> · 高密度色彩网格与小号中文清晰锐利</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/09-gamepad-controller.png" alt="内置虚拟游戏手柄" />
      <br /><sub><b>内置虚拟游戏手柄</b> · 支持 Xbox / DualSense 皮肤、屏幕叠加与仅控制器模式</sub>
    </td>
  </tr>
</table>

---

## 核心特性（对齐原生 iOS / iPadOS Yosei 体验）

### 1. 端到端加密与低延迟音视频流
- **端到端加密协议**：`Noise_XX_25519_AESGCM_SHA256` 握手 + 6 位数字 `CPace255` 配对 + `DatagramCipher`（HKDF-SHA256 / AES-256-GCM，64 包滑动窗口防重放）。
- **UDP 7703 硬件低延迟 HEVC Retina 视频**：优先调用 Qualcomm/平台 `low_latency` 硬件 HEVC 解码器与解耦输入线程；严格校验 HVCC 长度前缀、内联参数集与节流 NACK 恢复，消除黑屏与乱码卡顿。
- **双向 48 kHz Opus 音频**：支持 Mac 声音输出至平板/Mac/双端以及平板麦克风回传至 Mac。

### 2. 原生键鼠、中文输入法联想与触控手势
- **完整 USB HID 键码映射**：全面对齐 macOS `Yosei.app` v0.9.29 的 USB HID Usage IDs（Page `0x07`）与 5-bit 修饰键位掩码（`⌘ / ⌥ / ⌃ / ⇧ / Caps`），支持外接物理键盘、自定义快捷键条与快捷指令菜单。
- **中文输入法上下文联想（CJK-Safe IME）**：软键盘桥接保留已提交文本上下文并支持精确退格同步，兼容微信输入法（WeType）、Gboard 等中文输入法连续联想与选词。
- **直接触控 & 触控板双模式**：支持 1–4 指多点手势（点按、双指右键、三指中键/缩放、接力拖拽）、硬件蓝牙鼠标/触控板原生悬停与平滑滚轮，以及内置 Xbox / DualSense 屏幕游戏手柄与试用手柄沙盒。

### 3. 双向剪贴板同步与跨 App 拖放
- **文字与图片双向同步**：完整实现 Yosei `0x05` / `0x08`（16 KiB stop-and-wait 分块传输与 ACK）剪贴板协议，自动去回声同步文字与 PNG 图片，支持发送后有序触发 Mac 端 `⌘V` 粘贴。
- **跨应用拖放粘贴**：通过 `requestDragAndDropPermissions` 与 `FileProvider`，支持从系统截图、相册或其他分屏 App 直接拖入图片/文字到 Mac 窗口。

### 4. 自动分辨率适配与窗口填满
- **按设备分辨率动态重排**：在 Android 11+ 通过 `currentWindowMetrics` 精确计算虚拟显示器逻辑点尺寸，并在横竖屏旋转或分屏缩放时通过 `t="canvas"` 实时重排。
- **重连自动填满窗口**：对齐 Mac 端 `t="follow"`（`fill,caret,context`）控制协议，重连后 Mac 窗口自动按平板屏幕比例填满。

### 5. 免安装内置 Tailscale (`tsnet`) 与服务探测
- **纯用户态 WireGuard**：内置编译好的 Go `tailscale.com/tsnet` 原生库（`arm64-v8a` / `x86_64`，完整支持 Android 15/16/17 **16 KB ELF 页对齐**），无需安装独立 Tailscale App，也不占用 Android 系统 `VpnService` 槽位（可与系统代理 VPN 共存）。
- **智能 Yosei 服务探测与公钥去重**：仅对 Tailnet 中在线的 Mac 后台执行轻量 Noise XX `msg1 → msg2` 协议探测（不触发 Mac 配对弹窗），首页「电脑」只呈现真正开启了 Yosei 服务的 Mac，并按静态公钥自动与局域网已配对设备合并、支持外出自动故障转移；设置页保留全部 Tailnet 节点诊断状态。

### 6. 原生 `unlock/1` 锁屏检测与自动解锁 Mac
- **协议原生零误判**：完整对接 Mac Yosei v0.9.29 原生 `unlock/1`（`yosei.unlock.v1`）锁屏状态上报与挑战-应答解锁协议，由 Mac 系统精准感知锁屏并经 VirtualHID 安全输入密码，彻底避免误将密码输入到前台窗口。
- **零明文硬件级密钥保护**：Pad 端不保存明文 Mac 密码；首次绑定时 Mac 校验密码后加密存入 `macOS Keychain`，Pad 仅在 Android Keystore（TEE / StrongBox）保存每台 Mac 专属的 **ECDSA P-256 (`secp256r1`)** 签名私钥与 `AES-256-GCM` 封装的轮换分片密钥，支持局域网与 Tailscale 远程自动解锁以及顶部一键解锁胶囊提示。

### 7. iOS 26 Liquid Glass 平板界面
- AGSL 球面透镜折射与色散毛玻璃（`LiquidGlass.kt`）、纯矢量 SF 风格图标库（`YoseiIcons.kt`）、与 macOS `Yosei.app` 对齐的自适应/单色桌面图标、首页自适应多列设备网格（`LazyVerticalGrid`），以及内置可搜索设置页。

---

## 下载与安装

**[下载 Yosei-Mi 0.9.32 正式版 APK（UDP 优化）](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.32-pad.2-immersive.3/Yosei-Mi-0.9.32-UDP.apk)** · [版本说明](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/tag/v0.9.32-pad.2-immersive.3) · [SHA-256 校验文件](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.32-pad.2-immersive.3/Yosei-Mi-0.9.32-UDP.apk.sha256)

**从本仓库的旧版或测试版升级时，请先断开远程会话，再直接覆盖安装，以保留配对和设置。** Android 13 及以上使用新签名 `CN=Eternallwy`，Android 10–12L 沿用旧签名。

1. 在平板上打开下载的 APK，安装「Yosei-Mi」。
2. **小米平板用户需要打开「游戏空间」，将「Yosei-Mi」添加到应用列表。**
3. 打开「Yosei-Mi」，选择你的 Mac。首次连接时，输入 Mac 上显示的配对码。

Yosei-Mi（`app.yosei.pad.immersive`）可以和原版同时安装，两者各自保存设置和配对信息。

[GuangYiDing 的 Releases](https://github.com/GuangYiDing/yosei-pad/releases/latest) 提供上游原版 APK，不包含本分支的沉浸式修改。

- **系统要求**：Android 10 (API 29) 及以上，兼容 Android 15/16/17 16 KB 页大小设备。
- **Mac 端要求**：macOS 上运行 [Yosei.app](https://yosei.app)，支持 `0.9.29` 和 `0.9.32`。

---

## 本地构建与校验

```bash
# 0. 启用仓库 pre-commit 校验钩子（每个克隆执行一次）
git config core.hooksPath .githooks

# 1. 运行完整必过验证门禁（静态不变量 + JVM 单测 + Go vet/race + Android Lint + Debug APK）
./scripts/verify.sh

# 2. 快速提交前校验（静态不变量 + JVM 单测 + Go vet/race）
./scripts/verify.sh --fast

# 3. 重新编译内置 Go tsnet 原生库（需 Go + Android NDK，已内置 16 KB 页对齐链接参数）
./scripts/build-tsnet.sh
```

### 构建正式签名 Release APK

通过环境变量提供签名配置（**切勿将 `.jks` 或密码提交到仓库**）：

```bash
export YOSEI_RELEASE_STORE_FILE="$HOME/.android/yosei-pad-release.jks"
export YOSEI_RELEASE_STORE_PASSWORD="..."
export YOSEI_RELEASE_KEY_ALIAS="yosei-pad"
export YOSEI_RELEASE_KEY_PASSWORD="..."

gradle :app:assembleRelease
```

---

## 目录概览

- `app/src/main/java/app/yosei/pad/crypto/` — `Curve25519`、`NoiseXX`、`CPace255`、`DatagramCipher`、`PairingStore`
- `app/src/main/java/app/yosei/pad/protocol/` — `YoseiWire`、`YoseiSession`、`YoseiUdpTransport`、`ClipboardTransferEngine`、`MacDiscovery`
- `app/src/main/java/app/yosei/pad/media/` — `HevcVideoDecoder`、`OpusAudioPlayer`、`OpusMicStreamer`
- `app/src/main/java/app/yosei/pad/input/` — `MacKeyMap`（USB HID）、`TouchInputController`、`GamepadController`、`AppShortcuts`、`CustomKeyStore`
- `app/src/main/java/app/yosei/pad/tailnet/` — `BuiltInTailnetManager`、`TsnetNative`
- `app/src/main/java/app/yosei/pad/ui/` — `HomeScreen`、`RemoteDesktopScreen`、`SettingsSheet`、`LiquidGlass`、`PadUiLogic`、`YoseiIcons`
- `tsnet-android/` — Go `tailscale.com/tsnet` c-shared 桥接与 JNI 胶水层

完整工程规范与强制不变量见 [AGENTS.md](AGENTS.md)。

---

## 致谢与社区

- 感谢 **Yosei Pad** 的作者 [GuangYiDing](https://github.com/GuangYiDing/yosei-pad) 开源这个项目，让我们能在 Android 平板上远程操作 Mac。
- **Yosei 原作**：感谢 [Yosei.app](https://yosei.app) 作者 Tomas Truben 创造了如此出色的 macOS 虚拟工作空间体验，推荐 iOS / iPadOS 用户购买官方正版支持原作者。
- **社区交流**：欢迎在 [LINUX DO](https://linux.do) 社区与大家一起交流反馈与使用体验。
