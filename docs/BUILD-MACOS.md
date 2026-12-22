# macOS 构建与运行（非官方移植）

本仓库是 [tidain/YunX-Desktop](https://github.com/tidain/YunX-Desktop)（Windows 桌面版）的
**非官方 macOS 移植**，沿用上游 AGPL-3.0 协议。支持 **Intel（x86_64）** 与 **Apple Silicon（arm64）**。
Intel 版在 macOS 15.8.3 / x86_64 上实测；arm64 版由 Intel 机器交叉组装（arm64 JDK + arm64 依赖 jar + `swiftc -target arm64-apple-macos11.0` 编译的 Swift helper + 交叉编译的 C launcher），并通过 `codesign --deep --sign -` 校验。`.github/workflows/macos-release.yml` 里的 `macos-15`（Apple Silicon）构建作为备选，GitHub arm64 runner 容量不足时会排队失败。

## 环境要求

| 依赖 | 说明 |
| --- | --- |
| macOS | 15.x（Intel x86_64 已验证；Apple Silicon 由 CI 构建） |
| JDK 21 | `jvmToolchain(21)`；`/usr/libexec/java_home -v 21` 可选到 |
| Xcode 命令行工具 | `swiftc` 用于编译菜单栏 helper 与 WKWebView 登录窗口 helper |
| Gradle 8.13 | 仓库只有 `gradle/wrapper/gradle-wrapper.jar`，没有 `gradlew` 脚本；可装 Gradle 8.13 或直接跑 wrapper 主类 |

FFmpeg（在线预览 / DASH 合轨，可选）：`brew install ffmpeg`。macOS 上应用不会自动下载 FFmpeg，
会从 PATH 里找 `ffplay` / `ffmpeg` / `ffprobe`。

## 运行

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
export GRADLE_USER_HOME=$PWD/.gradle-home      # 可改，不要把缓存写进仓库
gradle-8.13/bin/gradle -p . :desktop:run --no-daemon --console=plain
```

或使用仓库里的 wrapper jar：

```bash
java -Dorg.gradle.appname=gradlew \
  -cp gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain \
  :desktop:run --no-daemon
```

> `services.gradle.org` 直连超时时，可以从镜像下载 `gradle-8.13-bin.zip` 解压后使用。

数据目录默认 `~/.yunx-desktop`，可用环境变量 `YUNX_DESKTOP_DATA_DIR=/path` 覆盖。

## 打包（DMG / ZIP）

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
# 只生成 .app（不做 DMG，不依赖 hdiutil）
gradle -p . :desktop:createDistributable --no-daemon

APP=desktop/build/compose/binaries/main/app/YunX-Desktop.app
codesign --force --deep --sign - "$APP"          # 未配置 Developer ID 时 ad-hoc 签名

VERSION=$(head -n1 version.txt | tr -d '[:space:]')
ARCH=$(uname -m | sed 's/x86_64/x64/')
mkdir -p release-assets

STAGE=$(mktemp -d)
cp -R "$APP" "$STAGE/"
ln -s /Applications "$STAGE/Applications"
hdiutil create -volname "YunX-Desktop" -srcfolder "$STAGE" -ov -format UDZO -fs HFS+ \
  "release-assets/YunX-Desktop-${VERSION}-macos-${ARCH}.dmg"
rm -rf "$STAGE"

ditto -c -k --sequesterRsrc --keepParent "$APP" \
  "release-assets/YunX-Desktop-${VERSION}-macos-${ARCH}.zip"
```

`packageDmg` 在沙箱/受限环境里可能因 `hdiutil` 无法创建镜像而失败，一般环境直接用上面的脚本即可。
GitHub Actions 工作流 `.github/workflows/macos-release.yml` 会在 `macos-15-intel` 与 `macos-15`（arm64）
两个 runner 上分别构建并创建 Release（`workflow_dispatch` 传 tag，或推送 `v*-macos*` tag）。

### Apple Silicon 说明

- 依赖按宿主机自动切换：JavaFX `mac-aarch64`、JCEF `macosx-arm64`、Skiko `macos-awt-runtime-macos-arm64`
- SQLite（官方 `sqlite-jdbc` 3.47.1.0）与 JNA 自带 arm64 原生库
- Swift 辅助程序在 runner 上本地编译，天然是 arm64
- 打包出的 `.app` 内嵌 arm64 JRE（jlink 生成）
- 本地未签名/仅 ad-hoc 签名的 arm64 包在 Apple Silicon 上可直接运行，但首次打开需右键 →「打开」绕开 Gatekeeper 隔离

## macOS 适配点

`desktop/build.gradle.kts`：
- SQLite 换成官方 `org.xerial:sqlite-jdbc`（自带 mac 原生库）
- JavaFX `:win` → `:mac` classifier
- JCEF 原生包换成 `jcef-natives-macosx-amd64`（同版本 132.3.1）
- `jvmToolchain(21)`；关闭 Windows 的 `darkmode.dll`（MSVC）编译任务
- Compose `application.jvmArgs` 里给 JCEF 的 macOS 实现开模块包：
  `--add-exports/--add-opens java.desktop/sun.awt`、`sun.lwawt`、`sun.lwawt.macosx`
  （必须写在 `compose.desktop.application` DSL 中，写在 `tasks.withType<JavaExec>` 会被插件冲掉）
- 新增两个 Swift 辅助程序编译任务并作为资源打进 jar：
  - `desktop/native/mac/TrayHelper.swift` → 菜单栏图标（`NSStatusItem`；AWT TrayIcon 在 macOS 上会创建
    拦截点击的伴生窗口）
  - `desktop/native/mac/LoginWebViewHelper.swift` → 登录窗口（WKWebView / Safari 内核；独立进程，
    通过 `WKHTTPCookieStore` 回传含 HttpOnly 的 Cookie）

应用层：
- 登录页（macOS）：改用 WKWebView 独立窗口，Cookie 检测仍走原有自动保存流程
- 系统代理：`scutil --proxy` 解析 HTTP/HTTPS/SOCKS；PAC 提示不支持
- 下载时阻止休眠：`caffeinate -i -w <pid>`
- 数据库「较为严格」档：使用登录钥匙串（`security add/find-generic-password`）；普通档机器指纹用 `IOPlatformUUID`
- 浏览器 Cookie 导入：Chrome / Edge / Brave / Vivaldi / Chromium / Opera（钥匙串 Safe Storage 密钥 +
  AES-128-CBC，自动剥离 Chrome 130+ 的 SHA-256(host) 前缀）与 Firefox（明文 cookie 库）
- 位置遮罩选位器：Swing 透明全屏窗口（`MacPositionPicker`）
- 在 Finder 中显示 / 打开目录：`open -R` / `open`
- Gopeed 内核：自动匹配官方 `gopeed-web-*-macos-<arch>.zip`，可执行文件名为 `gopeed`
- 应用内更新：无 macOS 安装包，只打开 Release 页面
- 托盘图标 / 菜单：Swift `NSStatusItem`（显示主窗口 / 退出）
- 通知：下载全部完成时用 `osascript display notification` 发一条系统通知

## 已知限制（macOS）

- ffplay 窗口无法像 Windows 那样嵌入应用窗口，预览以独立窗口播放
- 系统通知没有 Windows 的进度条/实时速度原地刷新（只在全部完成时通知）
- 安装包为 ad-hoc 签名、未公证；上架/免提示分发需要 Apple Developer ID 签名与公证
- 下载完成后关机会调用 AppleScript 的 System Events，首次需要「自动化」授权
- 浏览器 Cookie 导入不覆盖 Safari
- 剪贴板分享链接弹窗使用 AWT POPUP 窗口，macOS 上未做完整回归

## 开源协议

AGPL-3.0（见 [LICENSE](../LICENSE)）。上游：<https://github.com/tidain/YunX-Desktop>。
