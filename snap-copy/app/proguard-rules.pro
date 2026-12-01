# SnapCopy v9.0 瘦身用混淆规则。
#
# 原则：R8 只缩库代码和无用资源，绝不动我们自己的代码。
# CursorHook 靠 Xposed 反射读 Editor/TextView 的字段（mDrawableForCursor、
# mRenderCursorRegardlessTiming 等），无障碍服务、BootReceiver、
# FileProvider 都在 Manifest 里声明——这些入口一个都不能被改名或删掉，
# 所以整包 com.naonao.snapcopy 全 keep。
-keep class com.naonao.snapcopy.** { *; }
-keepattributes *Annotation*, Signature, Exceptions, InnerClasses, EnclosingMethod

# Xposed API 只是 compileOnly（运行时由 LSPosed 框架提供），R8
# 处理引用时不要因为它报缺类警告；框架自己的类本来就不进 APK。
-dontwarn de.robv.android.xposed.**
-keep class de.robv.android.xposed.** { *; }

# ML Kit / Play Services 自带 consumer 规则，这里只补一句，
# 防止 R8 把 recognizer 的工厂类当无用代码剥掉。
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Compose / Haze 自带 consumer 规则，不用额外 keep。
-dontwarn androidx.compose.**
-dontwarn dev.chrisbanes.haze.**
