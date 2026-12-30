<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="112" height="112" alt="Yosei-Mi" />
</p>

<h1 align="center">Yosei-Mi</h1>

<p align="center">
  <b>简体中文</b> · <a href="README.en.md">English</a>
</p>

<p align="center">在小米平板上全屏使用 Mac。四指轻点即可呼出工具栏，展开键盘时桌面保持原有比例。</p>

<p align="center">
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk"><b>下载 Yosei-Mi 0.9.36 正式版 APK</b></a> ·
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/tag/v0.9.36-pad.2-immersive.4">更新说明</a> ·
  <a href="https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk.sha256">SHA-256 校验文件</a>
</p>

## 首次连接与升级

- **平板**需要 Android 10（API 29）或更高版本。建议使用 64 位系统，内置 Tailscale 提供 `arm64-v8a` 和 `x86_64` 原生库。
- **Mac** 需要运行 [Yosei](https://yosei.app)。本版按 Mac 端 `0.9.36`（3500）适配，保留 `0.9.29`、`0.9.32` 和 `0.9.35` 的兼容处理。旧版能用的功能取决于主机支持。
- **从本仓库旧正式版或 Test32 升级**，请先保存工作，在平板点「⋯ → 断开连接」，然后打开新 APK 覆盖安装。无需卸载，可保留配对和设置。上游原版可与 Yosei-Mi 并存，配对记录各自独立。

1. 在平板上安装 APK。**小米平板安装后，请打开「游戏空间」，把「Yosei-Mi」加入应用列表。**
2. 首次配对建议让平板和 Mac 接入同一局域网。在 Mac 上打开 Yosei，允许连接。
3. 在平板首页点选 Mac。找不到时，点「＋ → 通过地址添加…」，输入 Mac 的局域网地址和端口（默认 `7700`）。
4. 在平板输入 Mac 上显示的 6 位配对码。进入桌面后，**四指轻点**或使用 **Android 返回键或返回手势**即可显示或收起上下工具栏。打开面板或软键盘时，返回会先关闭当前层。

## 本版界面

本版参照 iOS 1.1 调整了会话侧栏和设置。点侧栏顶部的 **Mac 名称**进入「连接」，画质参数集中在这里。返回时保留上一级滚动位置，点「完成」关闭面板。

<table>
  <tr>
    <th width="28%">会话侧栏</th>
    <th width="28%">连接与画质</th>
    <th width="44%">每台 Mac 的显示大小</th>
  </tr>
  <tr>
    <td valign="top"><a href="docs/screenshots/mi-session.png"><img src="docs/screenshots/mi-session.png" width="100%" alt="会话侧栏" /></a></td>
    <td valign="top"><a href="docs/screenshots/mi-connection.png"><img src="docs/screenshots/mi-connection.png" width="100%" alt="连接与画质" /></a></td>
    <td valign="top"><a href="docs/screenshots/mi-display-size.png"><img src="docs/screenshots/mi-display-size.png" width="100%" alt="每台 Mac 的显示大小" /></a></td>
  </tr>
</table>

以上是中文版界面测试渲染图，点图可放大。设备、地址和延迟均为示例数据。

## 桌面、触摸和画质

| 想做什么 | 在平板上操作 |
| --- | --- |
| 放大文字或容纳更多窗口 | 会话「⋯ → 显示大小」里，左侧大 A 放大文字，右侧小 A 增加桌面空间。中间显示 Mac 确认的尺寸。 |
| 为一台 Mac 保存布局 | 首页该 Mac 的「⋯ → Mac 设置… → 显示大小」提供五档。打开「显示所有分辨率」可从列表细选，点「跟随通用设置」恢复通用偏好。 |
| 切换输入方式 | 会话「⋯ → 触摸」可选「直接」或「触控板」。主机支持并接管时，「直接」使用 Mac 原生触摸。本版优化了快滑、拖动和松手时的事件顺序。 |
| 使用第二块屏幕 | 「⋯ → 屏幕 → 在 Mac 旁边」让两块屏幕同时使用。「仅此屏幕」让平板成为远控时的工作屏幕。当前没有 iOS 的「镜像你的 Mac」选项。 |
| 找回其他屏幕上的窗口 | 在普通桌面点「⋯ → 屏幕 → 将窗口移到这里」。Mac 端负责程序坞和窗口迁移，全屏应用或其他桌面的窗口可能留在原处。 |
| 查看主机状态 | 连接时在「设置 → Mac」中查看主机上报的电量和合盖保活状态。支持的主机还可设置「断开连接后锁定」。 |

### 按连接方式调画质

离线时打开该 Mac 的「Mac 设置… → 画质」，按本地网络、USB、Tailscale 或专用 VPN 等连接方式分别保存。连接中点「⋯ → 顶部 Mac 名称」，在「画面」里关闭「自动」即可调整当前线路。重新开启「自动」会保留之前的手动值。

| 项目 | 可选设置 |
| --- | --- |
| 比特率 | 1、2、4、8、15、25、40、60 Mbit/s |
| 帧速率 | 120、60、30、15 fps |
| 分辨率 | 完整、移动时一半、一半 |
| 颜色 | 标准。使用本地网络或 USB 且设备支持 HEVC Main10 解码时，可选 10 位。 |

**「显示大小」改变桌面布局，「分辨率」影响视频清晰度。** 想让字更大就调前者，想改善细节就调后者。「完整」仍受 Mac 对当前线路的采集尺寸限制。60 Mbit/s 和 120 fps 是上限，实际值会随画面内容和网络变化。

虚拟屏刷新率在「设置 → 显示大小」中单独选择。本版保留 120 Hz 尺寸保护，超出支持范围的尺寸会置灰。调整大小时请等 Mac 确认后再切下一档。

## 外出连接与故障排查

- **内置 Tailscale**　到「设置 → 连接 → 内置 Tailscale」登录并刷新设备列表。内置连接不占用 Android 系统 VPN。
- **独立 Tailscale**　先在独立应用里连接 VPN，再到已配对电脑的「Mac 设置… → 专用 VPN」保存 Mac 的 Tailscale 地址，点「通过专用 VPN 连接」。这条线路使用「专用 VPN」画质配置。要区分直连和中继，请查看独立 Tailscale 的线路信息。

| 遇到的情况 | 建议操作 |
| --- | --- |
| 出门前想检查远程线路 | 首页已配对电脑的「⋯ → 外出时…」会检查已配置的外出线路。「测试外出连接」可以重试，不会开启远控或改用局域网。 |
| 已经连上，操作有延迟 | 点「⋯ → 顶部 Mac 名称 → 画面 → 检查连接」查看当前会话的往返时间。要看传输方式，点「查看连接线路」。往返时间无法反映可用带宽。 |
| 首帧出现后画面停住 | 等显示大小调整结束，在支持的主机上点一次「⋯ → 顶部 Mac 名称 → 刷新会话」。「已提交刷新请求」仅表示请求已排队，是否恢复以实际画面为准。 |

本版支持 UDP 冗余纠错、缺片重传和关键帧恢复。网络条件变化时，视频仍可能切换到 TCP。遇到持续模糊或卡顿，可以先开启「自动」，再对照当前线路检查延迟。

## 键盘、音频与桌面预览

- **键盘与快捷键**　支持外接键鼠、中文输入法和自定义快捷键。在首页电脑菜单里也可选择「用作键盘和触控板」或「用作控制器」。
- **音频与剪贴板**　可选择让声音从平板、Mac 或两端播放，按需开启麦克风回传。剪贴板支持双向同步文本和图片。
- **桌面预览**　在设置中搜索「显示 Mac 预览」。开启后可把会话画面用作该 Mac 的封面。关闭会清除平板缓存的预览图和壁纸。

<details>
<summary>可选操作 · 从 Mac 通过 USB 导入壁纸</summary>

开启「显示 Mac 预览」，在 Mac 上安装 Python 3 和 Android Platform Tools，用数据线连接已授权 USB 调试的平板。在仓库根目录运行 [壁纸同步脚本](scripts/sync-wallpapers.command)。

```sh
python3 scripts/sync-wallpapers.command --check
python3 scripts/sync-wallpapers.command
```

第一条命令只检查 Mac 端 Yosei 缓存。第二条会列出目标设备，确认后只复制壁纸图片。连接时，平板根据主机上报的桌面信息匹配缓存。没有匹配图片时会使用备用过渡效果。

</details>

## 上游实机演示截图（2520×1680 实拍，隐私已脱敏）

<details>
  <summary>展开上游 Yosei Pad 的 12 张截图。部分菜单与当前小米版不同。</summary>

<table>
  <tr>
    <td width="50%"><img src="docs/screenshots/01-home-single.png" alt="首页设备展示" /></td>
    <td width="50%"><img src="docs/screenshots/02-home-multi-grid.png" alt="多设备自适应网格" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/04-builtin-tailscale.png" alt="内置免安装 Tailscale" /></td>
    <td width="50%"><img src="docs/screenshots/05-settings.png" alt="可搜索 Liquid Glass 设置" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/03-remote-desktop.png" alt="低延迟 Retina 远程桌面" /></td>
    <td width="50%"><img src="docs/screenshots/06-session-panel.png" alt="实时会话控制面板" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/10-app-switcher.png" alt="切换 Mac App 与窗口" /></td>
    <td width="50%"><img src="docs/screenshots/07-shortcuts-menu.png" alt="macOS 快捷键浮层" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/08-keyboard-ime.png" alt="macOS 修饰键与中文输入法" /></td>
    <td width="50%"><img src="docs/screenshots/11-unlock1-auto-unlock.png" alt="原生 unlock/1 锁屏自动解锁" /></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/screenshots/12-clarity-stress-test.png" alt="Retina 中文锐度与色彩网格实测" /></td>
    <td width="50%"><img src="docs/screenshots/09-gamepad-controller.png" alt="内置虚拟游戏手柄" /></td>
  </tr>
</table>

</details>

## 签名与下载校验

本版包名为 `app.yosei.pad.immersive`，版本 `0.9.36-pad.2-immersive.4`（`versionCode 41`）。Android 13 及以上使用 `CN=Eternallwy`，Android 10–12L 沿用原签名。

将 [APK](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk) 和 [SHA-256 校验文件](https://github.com/Eternallwy/yosei-pad-for-xiaomi/releases/download/v0.9.36-pad.2-immersive.4/Yosei-Mi-0.9.36.apk.sha256) 下载到同一目录，在该目录运行以下命令。输出 `OK` 表示文件与发布版本一致。

```sh
shasum -a 256 -c Yosei-Mi-0.9.36.apk.sha256
```

## 本地构建

使用 JDK 21、Android SDK Platform 37、Gradle 9.4.1 和 [go.mod](tsnet-android/go.mod) 指定的 Go 版本。仓库已包含内置 Tailscale 原生库，修改 Go 桥接层后才需要安装 Android NDK 并运行 `./scripts/build-tsnet.sh`。

```sh
git config core.hooksPath .githooks
./scripts/verify.sh --fast
./scripts/verify.sh
gradle :app:assembleRelease
```

快速检查涵盖工程约束、JVM 单元测试和 Go 检查。完整检查另含 Android Lint 和 Debug 构建。Release 输出位于 `app/build/outputs/apk/release/`。自行签名可通过环境变量配置 `YOSEI_RELEASE_STORE_FILE`、`YOSEI_RELEASE_STORE_PASSWORD`、`YOSEI_RELEASE_KEY_ALIAS` 和 `YOSEI_RELEASE_KEY_PASSWORD`。请勿提交私钥或密码。自行签名的 APK 无法直接覆盖本仓库的正式版。

[Android 源码](app/src/main/java/app/yosei/pad) · [内置 Tailscale](tsnet-android) · [构建与检查脚本](scripts) · [工程规范](AGENTS.md) · [社区交流](https://linux.do)

## 致谢

感谢 Tomas Truben 开发 [Yosei](https://yosei.app)，为 Mac 提供远程工作空间。

特别感谢 [GuangYiDing](https://github.com/GuangYiDing/yosei-pad) 开源 **Yosei Pad**。Yosei-Mi 基于其 `v0.9.29-pad.2` 版本开发，延续了上游的 Android 客户端、连接协议和交互设计。
