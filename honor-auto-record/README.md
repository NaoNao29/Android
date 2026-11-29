# 王者录屏自动允许（LSPosed 模块）

设备：OnePlus 15 / ColorOS 16.0.7 / KernelSU + LSPosed
目标：王者荣耀开「王者时刻」，每局开局系统弹录屏授权弹窗，自动点掉。

## 弹窗到底是谁弹的

不是王者弹的，是 Android 系统的 MediaProjection 授权弹窗。
官方说法：「在王者荣耀中打开王者时刻、自由录制、高清录制其中一个开关后，
以后进入游戏都会提示此消息。此为安卓系统为保护用户隐私，在三方应用使用
此功能时给到用户弹框提示」——只能点「立即开始」或取消，系统本身没有
「默认允许」的开关。

所以 hook 点不在王者，而在 SystemUI 的
`com.android.systemui.media.MediaProjectionPermissionActivity`。
AOSP 源码里它就是一个 AlertDialog，正面按钮点下去才 setResult(RESULT_OK)
把录屏 token 交回王者。

## 做法

- 作用域只勾 SystemUI，不 hook 王者本身
- 只认调用方是 `com.tencent.tmgp.sgame` 才自动允许，其他应用不动
- onCreate 后 200 / 600 / 1200ms 各试一次：
  1. 先勾对话框里的「不再询问 / 记住选择」复选框（有的话）
  2. 点 `mDialog.getButton(BUTTON_POSITIVE)`，不行就直接调
     Activity 的 `onClick(dialog, BUTTON_POSITIVE)`
  3. 兜底扫窗口找文案含「开始 / 立即 / 允许」的按钮点掉
- ColorOS 16 的类名可能有 Oplus 变体，代码里四个候选类名都试了

## v1.2（弹窗完全不出现）

v1.1 能自动点掉，但弹窗还是会先闪一下。v1.2 改成在 onCreate 之后、
onResume 之前立刻点——窗口还没画第一帧就 finish 了，用户眼里就是
「完全没弹过」。点成功后的 Toast 也去掉了，开局什么都不弹。
另外：AOSP 里其实有「永久授权」机制（第一次允许后系统记住，下次直接放行
不弹框），但 ColorOS 上对王者没生效，每局都弹；要硬改那条路得 hook
system_server，搞错会开不了机，所以先用「画出来之前点掉」达到同样效果。

v1.0 在一加 15 上实测无效：ColorOS 16 的弹窗不是 AOSP 原版，标题是
「要开始使用王者荣耀录制或投放吗？」，还多了「整个屏幕」下拉框，按钮是
「取消 / 开始」，类名和布局都跟 AOSP 不一样，v1.0 只认 AOSP 类名所以没命中。
v1.1 改成不认类名、只认文案：SystemUI 里任何 Activity，只要窗口文案同时出现
「王者荣耀」+「录制/投放」就认作目标；再校验调用方是王者（四路任一对上），
然后每 250ms 扫一次窗口、持续 5 秒，找到「开始」就点掉，点成功弹 Toast
「已自动开始」确认。其他应用不动。

## 构建

```bash
./gradlew :app:assembleDebug
# 产物 app/build/outputs/apk/debug/app-debug.apk
```

也可以用 GitHub Actions（见 .github/workflows/build.yml）。

## 安装

1. 装 APK，在 LSPosed 里启用本模块
2. 作用域只勾「系统界面」（com.android.systemui）
3. 重启手机
4. 进王者开一局验证
