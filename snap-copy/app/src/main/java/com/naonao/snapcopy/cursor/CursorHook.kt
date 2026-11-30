package com.naonao.snapcopy.cursor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.text.InputType
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import com.naonao.snapcopy.SnapPrefs
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.WeakHashMap

/**
 * 平滑光标（LSPosed 组件，和截屏 App 同一个 APK）。
 *
 * 做法：不画自己的光标，不改输入框。系统光标本身就是一个 Drawable，
 * Editor.updateCursorPosition(top, bottom, horizontal) 每次算好位置后给它定边界，
 * drawCursor 再把它画出来。我们只 hook 住这个方法，在原方法跑完后，
 * 把系统光标 Drawable 的边界从旧位置插值滑到新位置，每帧 invalidate 一下。
 * 颜色、粗细、闪烁都还是系统自己的，所以不会出现两条光标打架。
 *
 * 注意：
 * - updateCursorPosition(int, int, float) 是 Editor 的私有方法，无参那个版本
 *   内部也是调它，所以只 hook 这一个就够了。
 * - ColorOS 改过 Editor 的字段名也不怕：光标 Drawable 先试 mDrawableForCursor，
 *   再试旧名 mCursorDrawable，拿不到就直接跳过，绝不崩。
 * - 密码框跳过，选区不为空（正在选文字）时跳过。
 * - 配置用 XSharedPreferences 读本 App 的 cursor_prefs；那个文件靠 App 里
 *   SnapPrefs.makeCursorPrefsWorldReadable() 用 root 改成 644 才能被别的进程读。
 * - 首次在 LSPosed 启用 + 勾选 App 后要重启一次；之后开关和速度滑杆改完
 *   下次打字就生效，不用再重启。
 */
class CursorHook : IXposedHookLoadPackage {

    private val animators = WeakHashMap<Any, ValueAnimator>()
    private val lastBounds = WeakHashMap<Any, Rect>()

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // 自己的 App 和 system_server 里没有要动的输入框，跳过
        if (lpparam.packageName == "com.naonao.snapcopy" || lpparam.packageName == "android") {
            return
        }
        try {
            val editorClass = XposedHelpers.findClass(
                "android.widget.Editor", lpparam.classLoader
            )
            XposedHelpers.findAndHookMethod(
                editorClass,
                "updateCursorPosition",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            animateCursor(param)
                        } catch (_: Throwable) {
                            // 单个输入框出问题也不能影响打字
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            // ColorOS 签名和 AOSP 不一样时这里会失败，只记日志，不崩 App
            XposedBridge.log("SnapCopy CursorHook: hook Editor 失败: $t")
        }
    }

    private fun animateCursor(param: XC_MethodHook.MethodHookParam) {
        val editor = param.thisObject

        val prefs = try {
            de.robv.android.xposed.XSharedPreferences(
                "com.naonao.snapcopy", SnapPrefs.CURSOR_FILE
            ).apply { reload() }
        } catch (_: Throwable) {
            return
        }
        if (!prefs.getBoolean(SnapPrefs.KEY_CURSOR_ENABLED, false)) return
        val duration = prefs.getInt(SnapPrefs.KEY_CURSOR_DURATION_MS, 120)
            .toLong().coerceIn(60, 250)

        val textView = try {
            XposedHelpers.getObjectField(editor, "mTextView") as? TextView
        } catch (_: Throwable) {
            null
        } ?: return

        // 正在选文字时不画光标，不动它
        if (textView.selectionStart != textView.selectionEnd) return
        // 密码框不动
        val inputType = textView.inputType
        if (inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD ==
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        ) return
        if (inputType and InputType.TYPE_NUMBER_VARIATION_PASSWORD ==
            InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ) return

        val drawable = getCursorDrawable(editor) ?: return
        val target = Rect(drawable.bounds)

        // 第一次见到这个输入框：只记位置，不滑（避免打开键盘时光标从 0,0 飞过来）
        val prev = lastBounds[editor]
        if (prev == null) {
            lastBounds[editor] = Rect(target)
            return
        }
        val start = Rect(prev)
        if (start == target) return

        // 打字快时取消上一次动画，从当前位置接着滑，不会越滑越慢
        animators[editor]?.cancel()
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                drawable.bounds = Rect(
                    lerp(start.left, target.left, f),
                    lerp(start.top, target.top, f),
                    lerp(start.right, target.right, f),
                    lerp(start.bottom, target.bottom, f)
                )
                textView.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    lastBounds[editor] = Rect(target)
                }

                override fun onAnimationCancel(animation: Animator) {
                    lastBounds[editor] = Rect(drawable.bounds)
                }
            })
        }
        animators[editor] = animator
        animator.start()
    }

    private fun getCursorDrawable(editor: Any): Drawable? {
        for (name in arrayOf("mDrawableForCursor", "mCursorDrawable")) {
            try {
                val drawable = XposedHelpers.getObjectField(editor, name) as? Drawable
                if (drawable != null) return drawable
            } catch (_: Throwable) {
                // 字段名不对就试下一个
            }
        }
        return null
    }

    private fun lerp(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).toInt()
}
