# SnapCopy v1.0

一加 15（ColorOS 16 / Android 16，已 root）用的截屏复制工具 + 全局平滑光标。

## 功能

1. **截屏直接复制，不存相册**：`su -c screencap -p` 截到 App 私有缓存，
   FileProvider URI 放进剪贴板。相册永远看不到。历史最多 30 张，存在私有缓存。
2. **手势触发（无障碍服务，不用重启）**：左右边缘 24dp 薄区向内滑 = 截屏；
   边缘长按 400ms 后画手势；底部向上滑 = 打开剪贴板。总开关改完立即生效。
3. **自定义手势 + 调试**：手势编辑器里画 2–3 遍、起名保存；预置 Z=截屏、C=剪贴板。
   松手显示识别名/分数/触发与否；最近 20 次尝试记在调试日志里。
   阈值、边缘宽度、长按时间都是滑杆。
4. **两种区域模式**：A 全屏后裁剪（拖框/移动/改大小）；B 直接在真屏上画框再截框里。
   两种都不存相册。
5. **剪贴板**：点缩略图重新复制；按住拖出来松手 = 先放进剪贴板，
   再由无障碍服务往当前输入框 ACTION_PASTE（拖拽当粘贴）。
   微信聊天输入框没实现拖放接收，所以不走拖放、走粘贴。
6. **iOS 27 液态玻璃 UI**：Haze 背景模糊 + 白 18% 底 + 白 35% 描边 + 顶部高光，
   弹簧动画 dampingRatio 0.7 / stiffness 300，按压缩到 0.96。
7. **平滑光标（LSPosed 组件，同 APK）**：hook `Editor.updateCursorPosition`，
   把系统光标 Drawable 的边界从旧位置插值滑到新位置。不画自己的光标，
   不改输入框，颜色粗细闪烁都是系统自己的。首次在 LSPosed 启用后需重启一次，
   之后开关和速度滑杆改完立即生效。

## 构建

GitHub Actions：推到 `NaoNao29/Android` 后，`.github/workflows/build-snapcopy.yml`
自动构建，产物 `SnapCopy-apk`（`app-debug.apk`）。

本地构建（需要 Android SDK + JDK 17）：

```bash
export JAVA_HOME=~/jdk17
export ANDROID_HOME=~/android-sdk
./gradle-8.7/bin/gradle :app:assembleDebug
```

注意：`NaoNao29/Android` 是私有库，安卓 Linux 构建每月免费 2000 分钟，
够用，不必改公有。

## 首次设置

1. 装 APK，授予 root。
2. 进 App 开总开关 → 去无障碍设置里开启 SnapCopy。
3. 允许悬浮窗。
4. 平滑光标（可选）：LSPosed 里启用 SnapCopy，勾选要生效的 App（或全选），重启一次。

## 已知限制

- 画框截取（模式 B）松手后要等 250ms 再截屏，否则截到的图里会有遮罩；这是故意的。
- 剪贴板面板底下是别的 App 的画面，Haze 模糊不到它，所以面板只用半透明底；
  玻璃模糊只用在 App 自己的页面里。
- 网页输入框、Flutter 自绘输入框、游戏内输入框不是系统 TextView，光标平滑可能不生效；
  密码框默认跳过。
- ColorOS 改过系统类的字段名时，光标 hook 会静默跳过，不会崩 App。
