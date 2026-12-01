package com.naonao.snapcopy.cursor

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.InputType
import android.view.Choreographer
import android.widget.TextView
import com.naonao.snapcopy.SnapPrefs
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.io.File
import java.util.WeakHashMap
import kotlin.math.hypot

/**
 * 平滑光标（LSPosed 组件，和截屏 App 同一个 APK）。
 *
 * 做法：不画自己的光标，不改输入框。系统光标本身就是一个 Drawable，
 * Editor.updateCursorPosition(top, bottom, horizontal) 每次算好位置后给它定边界，
 * drawCursor 再把它画出来。我们只 hook 住这个方法，在原方法跑完后，
 * 把系统光标 Drawable 的边界滑向新位置，每帧 invalidate 一下。
 * 颜色、闪烁都还是系统自己的，所以不会出现两条光标打架。
 *
 * v8.0 彻底重构（用户原话：整个光标功能重构，总感觉怪怪的）。
 * 旧方案（v7）怪在哪里：每次按键都新建一个 ValueAnimator，动画还没滑完
 * 下一次按键又来了，旧动画被取消、新动画从半路接着滑；光标永远在追赶，
 * 永远追不上，打字就一顿一顿。更糟的是每次按键都算一次时长、开一次
 * 动画对象，取消/创建/插值全挤在打字的主线程里——动画本身成了卡顿的来源。
 *
 * 新架构（一个 Editor 一份状态 + 一个全局帧循环）：
 *
 * (a) 打字和跳跃分开。打字（选区折叠、位移 < 40px、距上次移动 < 300ms、
 *     且光标在文本末尾或文本刚变过——插入/删除）完全不做动画，直接落位，
 *     和系统自己一模一样。iOS 微信那个光标只在跳跃时滑，不在每次按键时滑；
 *     每次按键都滑是旧方案怪感的头号来源。跳跃（点一下换位置、方向键、
 *     选区变化、拖动、位移 > 40px、或不在文本末尾且文本没变）才平滑滑动。
 *
 * (b) 单一帧循环：不再每次移动建 ValueAnimator。系统每次设定新目标
 *     （updateCursorPosition / onSelectionChanged 入口），循环只记下
 *     TARGET 矩形；一个 Choreographer 驱动的全局帧循环每帧按恒定速度
 *     （总距离 ÷ 时长滑杆值）把 CURRENT 矩形推向 TARGET，差 < 0.5px 时
 *     精确落位并停循环。新目标到来时从 CURRENT 重新算速度，不重叠动画，
 *     没有取消/创建动画对象的开销。循环只在有 Editor 正在滑时跑，
 *     滑完就停，不占资源。
 *
 * (c) 闪烁：循环运行时压住（mRenderCursorRegardlessTiming = true +
 *     每帧刷新 mShowCursor，v7 同款、有 guard），停循环后恢复 makeBlink()。
 *
 * (d) 时长/宽度滑杆不变（时长 40–300ms 默认 120，宽度 1–4dp 默认 2，
 *     改真实系统光标 Drawable 的 bounds 宽）；插值设置随逐移动动画一起
 *     退役（恒定速度取代它）。配置通道不变：只读
 *     /data/local/tmp/snapcopy_cursor.json（App 改开关/滑杆、打开 App、
 *     开机时都会经 su 写一份，chmod 644），读不到回退 XSharedPreferences，
 *     再读不到默认开启（时长 120ms、宽度 2dp）。
 *     /sdcard/Android/data 那条路在 Android 11+ 分区存储下别的 App
 *     根本读不到，v4 已彻底删掉。
 *
 * (e) updateCursorPosition 不是 ColorOS 每次都调的路（比如点一下换位置
 *     可能只调 onSelectionChanged）：TextView.onSelectionChanged 也接
 *     同一个入口（从 TextView 的 mEditor 字段拿 Editor），只动真实
 *     Drawable，不画自己的。两个入口都靠“同一目标跳过”去重。
 *
 * (f) 测试模式、诊断、marker 文件不变（见 v4/v6）：测试模式开着时不跳过
 *     SnapCopy 自己；marker 只写 /data/local/tmp/snapcopy_hook_<包名>.txt。
 *     密码框跳过，选区不为空（正在选文字）时跳过。
 *
 * v9.0（用户：打错字母按退格时光标猛地一跳、像卡一下）：
 * 旧分类要求“小距离 + 300ms 内 + 在末尾/文本刚变”才算打字直接落位；
 * 打错后停顿一下再删（sinceLast > 300ms），或删的位置跨了行
 * （dist > 40px），就被当成“跳跃”按 120ms 从 current 滑过去——
 * current 要是上一次滑动还没跑完的半路位置，光标先被拉回旧位置
 * 再快滑，看着就是一跳。本版：
 * (a) 删除（文本变短）单独判，不管距离和间隔，一律直接落位、不滑；
 * (b) 每次新目标进来，先拿系统光标 Drawable 当前真正的边界
 *     （onSelectionChanged 入口里系统还没动 bounds，那才是光标
 *     现在实际画着的位置）和记的 current 对——不一样就以系统边界
 *     为准重定基点，滑动永不从陈旧位置起滑；
 * (c) 正在滑的时候来了删除/打字目标，立刻取消滑动、直接落位。
 * 滑杆不变（时长 40–300ms 默认 120，宽度 1–4dp 默认 2），
 * 仍是真实系统光标，不画。
 */
class CursorHook : IXposedHookLoadPackage {

    /** 一个 Editor 一份滑动状态：系统给 TARGET，帧循环把 CURRENT 推向它。 */
    private class CursorState(
        var textView: TextView,
        var drawable: Drawable
    ) {
        /** 系统要光标去的位置（updateCursorPosition / onSelectionChanged 给的）。 */
        var target: Rect = Rect()
        /** 当前正在画的位置（每帧向 target 推进一步）。 */
        var current: Rect = Rect()
        /** 这次滑动的总距离（px），速度 = 总距离 ÷ 时长滑杆值。 */
        var totalDist: Float = 0f
        /** 恒定速度（px/ms）。 */
        var speedPxPerMs: Float = 0f
        /** 上一帧的时间（ms），用来算本帧该走多远。 */
        var lastFrameTime: Long = 0L
        /** 这次滑动是否正在跑（循环只在有 Editor 正在滑时跑）。 */
        var active: Boolean = false
        /** 第一次见过这个 Editor（第一次只记位置、不滑，避免从 0,0 飞过来）。 */
        var seen: Boolean = false
        /** 上一次移动的时间（ms），用来判断是不是在连续打字。 */
        var lastMoveTime: Long = 0L
        /** 上一次移动时的文本长度，插入/删除会变（方向键不会变），
         * 用来区分“打字”和“方向键/点一下”。 */
        var lastTextLen: Int = -1
    }

    private val states = WeakHashMap<Any, CursorState>()
    private val blinkSuppressed = WeakHashMap<Any, Boolean>()

    /** 全局唯一的帧循环：Choreographer 每帧推所有正在滑的 Editor。 */
    private var frameLoopRunning = false
    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        stepFrame(frameTimeNanos / 1_000_000L)
    }

    /** v8.0：时长 + 宽度（光标页两个滑杆）。速度/最短/最长/插值已退役。 */
    private data class CursorConfig(
        val enabled: Boolean,
        val durationMs: Int,
        val widthDp: Int
    )

    private var cachedConfig: CursorConfig? = null
    private var cachedAt = 0L

    /** 只记一次的日志，避免 LSPosed 日志被打字刷爆。key = 包名:事件。 */
    private val loggedOnce = mutableSetOf<String>()

    private fun logOnce(key: String, msg: String) {
        if (loggedOnce.add(key)) {
            XposedBridge.log("SnapCopy CursorHook: $msg")
        }
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        val pkg = lpparam.packageName
        // 测试模式开着时不跳过自己，让用户在 App 里的测试框验证；
        // 平时自己的 App 和 system_server 里没有要动的输入框，跳过。
        val testMode = try {
            File(SnapPrefs.CURSOR_TEST_FLAG).exists()
        } catch (_: Exception) {
            false
        }
        if ((pkg == "com.naonao.snapcopy" && !testMode) || pkg == "android") {
            return
        }
        var hookedUpdate = 0
        var hookedSelection = 0
        var hookedProbe = 0
        try {
            val editorClass = XposedHelpers.findClass(
                "android.widget.Editor", lpparam.classLoader
            )
            // 主路径：updateCursorPosition 3 参 / 4 参
            for (params in listOf(
                arrayOf<Class<*>>(
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE,
                    java.lang.Float.TYPE
                ),
                arrayOf<Class<*>>(
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE,
                    java.lang.Float.TYPE,
                    java.lang.Boolean.TYPE
                )
            )) {
                try {
                    XposedHelpers.findAndHookMethod(
                        editorClass, "updateCursorPosition", *params, cursorHook()
                    )
                    hookedUpdate++
                } catch (t: Throwable) {
                    logOnce("$pkg:ucp${params.size}", "updateCursorPosition ${params.size} 参 hook 失败: $t")
                }
            }
            // drawCursor 只做探针：证明 ColorOS 调不调它。不画自己的光标，
            // 不动系统 Drawable 的 alpha（用户纠正：真实系统光标）。
            for (params in listOf(
                arrayOf<Class<*>>(Canvas::class.java),
                arrayOf<Class<*>>(Canvas::class.java, java.lang.Integer.TYPE)
            )) {
                try {
                    XposedHelpers.findAndHookMethod(
                        editorClass, "drawCursor", *params,
                        probeHook(pkg, "Editor.drawCursor")
                    )
                    hookedProbe++
                } catch (t: Throwable) {
                    logOnce("$pkg:drawfail${params.size}", "drawCursor ${params.size} 参 hook 失败: $t")
                }
            }
            // 只记日志的探针：证明 Editor 到底动没动
            try {
                XposedHelpers.findAndHookMethod(
                    editorClass, "onDraw", Canvas::class.java,
                    probeHook(pkg, "Editor.onDraw")
                )
                hookedProbe++
            } catch (t: Throwable) {
                logOnce("$pkg:ondrawfail", "Editor.onDraw hook 失败（本机可能没有这个方法）: $t")
            }
        } catch (t: Throwable) {
            XposedBridge.log("SnapCopy CursorHook: hook Editor 失败 ($pkg): $t")
        }
        // v7.0：TextView.onSelectionChanged 也接动画入口——ColorOS 有些移动
        // （比如点一下换位置）可能不调 updateCursorPosition，只调这里。
        // 和主路径共用 onCursorMoved，靠“同一目标跳过”去重。
        try {
            val textViewClass = XposedHelpers.findClass(
                "android.widget.TextView", lpparam.classLoader
            )
            XposedHelpers.findAndHookMethod(
                textViewClass, "onSelectionChanged",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                selectionHook()
            )
            hookedSelection++
        } catch (t: Throwable) {
            logOnce("$pkg:selfail", "TextView.onSelectionChanged hook 失败: $t")
        }
        if (hookedUpdate > 0 || hookedSelection > 0 || hookedProbe > 0) {
            writeMarker(pkg)
            XposedBridge.log(
                "SnapCopy CursorHook: 已加载到 $pkg " +
                    "（updateCursorPosition x$hookedUpdate，onSelectionChanged x$hookedSelection，探针 x$hookedProbe）"
            )
        }
    }

    /** 只记日志的探针 hook：第一次触发时记一条，之后不再记。 */
    private fun probeHook(pkg: String, method: String): XC_MethodHook {
        return object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                logOnce("$pkg:probe:$method", "$method 已触发（$pkg）——hook 在工作，输入框在动")
            }
        }
    }

    private fun cursorHook(): XC_MethodHook {
        return object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    onCursorMoved(param.thisObject)
                } catch (_: Throwable) {
                    // 单个输入框出问题也不能影响打字
                }
            }
        }
    }

    private fun selectionHook(): XC_MethodHook {
        return object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    val textView = param.thisObject as? TextView ?: return
                    val editor = try {
                        XposedHelpers.getObjectField(textView, "mEditor")
                    } catch (_: Throwable) {
                        logOnce("noeditor", "TextView 没有 mEditor 字段，onSelectionChanged 动画入口不可用")
                        return
                    } ?: return
                    onCursorMoved(editor)
                } catch (_: Throwable) {
                    // 单个输入框出问题也不能影响打字
                }
            }
        }
    }

    /**
     * hook 成功后留个标记，让 App 能证明这个 App 里确实加载了。
     * v4.0 只写 /data/local/tmp（App 经 su 读）；/sdcard 那份删了，
     * 别的 App 根本写不进 /sdcard/Android/data/<别人的包名>/。
     */
    private fun writeMarker(packageName: String) {
        val safe = packageName.replace(Regex("[^A-Za-z0-9_]"), "_")
        val content = "$packageName\n${System.currentTimeMillis()}\n"
        try {
            File("/data/local/tmp/snapcopy_hook_$safe.txt").writeText(content)
        } catch (_: Exception) {
        }
    }

    /**
     * 读配置：/data/local/tmp 的 JSON → XSharedPreferences → 默认
     * （开启，时长 120ms，宽度 2dp）。2 秒缓存一次，打字时不会每次按键都读文件。
     */
    private fun loadConfig(): CursorConfig {
        val now = System.currentTimeMillis()
        val cached = cachedConfig
        if (cached != null && now - cachedAt < 2000) return cached
        val config = readConfigFromTmp() ?: readConfigFromXSharedPrefs()
            ?: CursorConfig(true, 120, 2)
        cachedConfig = config
        cachedAt = now
        return config
    }

    private fun readConfigFromTmp(): CursorConfig? {
        return try {
            val file = File(SnapPrefs.CURSOR_JSON_TMP)
            if (!file.exists()) return null
            val text = file.readText().replace("\\s".toRegex(), "")
            val enabled = when {
                text.contains("\"enabled\":true") -> true
                text.contains("\"enabled\":false") -> false
                else -> return null
            }
            val durationMs = Regex("\"durationMs\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(40, 300) ?: 120
            val widthDp = Regex("\"widthDp\":(\\d+)")
                .find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.coerceIn(1, 4) ?: 2
            CursorConfig(enabled, durationMs, widthDp)
        } catch (_: Exception) {
            null
        }
    }

    private fun readConfigFromXSharedPrefs(): CursorConfig? {
        return try {
            val prefs = XSharedPreferences(
                "com.naonao.snapcopy", SnapPrefs.CURSOR_FILE
            ).apply { reload() }
            if (!prefs.file.exists()) return null
            CursorConfig(
                prefs.getBoolean(SnapPrefs.KEY_CURSOR_ENABLED, false),
                prefs.getInt(SnapPrefs.KEY_CURSOR_DURATION_MS, 120).coerceIn(40, 300),
                prefs.getInt(SnapPrefs.KEY_CURSOR_WIDTH_DP, 2).coerceIn(1, 4)
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 移动入口（updateCursorPosition 和 onSelectionChanged 共用）：
     * 系统刚把真实系统光标 Drawable 的边界设到新位置，我们只决定
     * “直接落位还是滑过去”，目标记进状态，滑动交给帧循环。
     */
    private fun onCursorMoved(editor: Any) {
        val config = loadConfig()
        if (!config.enabled) return

        val textView = try {
            XposedHelpers.getObjectField(editor, "mTextView") as? TextView
        } catch (_: Throwable) {
            null
        } ?: return

        // 正在选文字时不动它
        if (textView.selectionStart != textView.selectionEnd) return
        // 密码框不动
        val inputType = textView.inputType
        if (inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD ==
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        ) return
        if (inputType and InputType.TYPE_NUMBER_VARIATION_PASSWORD ==
            InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ) return

        val drawable = getCursorDrawable(editor, textView) ?: return
        val widthPx = (config.widthDp * textView.resources.displayMetrics.density)
            .toInt().coerceAtLeast(1)
        // 目标边界：系统算好的位置，但宽度按用户设的宽度来写
        // （真实系统光标变粗/变细，不是画出来的）。
        val target = withWidth(Rect(drawable.bounds), widthPx)

        val state = states.getOrPut(editor) { CursorState(textView, drawable) }
        state.textView = textView
        state.drawable = drawable
        val now = SystemClock.uptimeMillis()

        // 第一次见到这个输入框：只记位置并把宽度写上，不滑
        // （避免打开键盘时光标从 0,0 飞过来）。
        if (!state.seen) {
            state.current = Rect(target)
            state.target = Rect(target)
            state.seen = true
            state.lastMoveTime = now
            state.lastTextLen = textView.text?.length ?: -1
            drawable.bounds = Rect(target)
            return
        }

        // v9.0(b)：先拿系统光标当前真正的边界。updateCursorPosition 入口
        // 里系统已经把 bounds 设成 target（和 target 一样，不用动）；
        // onSelectionChanged 入口里系统还没动 bounds，bounds 还是光标
        // 现在实际画着的位置——如果它和我们记的 current 不一样，说明
        // 系统在我们循环之外挪过光标（输入法重排、布局变化等），
        // 滑动必须从这个真实位置起滑，不能从陈旧的 current 起滑。
        // 注意不能无条件 current = bounds：updateCursorPosition 入口
        // 里 bounds 就是 target，无条件同步等于直接落位，跳跃就没了。
        val sysBounds = Rect(drawable.bounds)
        if (sysBounds != target) {
            state.current = sysBounds
        }

        val sinceLast = now - state.lastMoveTime
        state.lastMoveTime = now
        val textLen = textView.text?.length ?: -1
        // v9.0(a)：删除（文本变短）单独判——打错字母按退格时，v8 的分类
        // 要求“小距离 + 300ms 内 + 在末尾/文本刚变”才算打字；打错后
        // 停顿一下再删（sinceLast > 300ms），或删的位置跨了行
        // （dist > 40px），就被当成“跳跃”，按 120ms 从陈旧的 current
        // 滑过去——光标先被拉回旧位置再快滑，看着就是猛地一跳、卡一下。
        // 删除和打字一样：直接落位，不滑；正在滑的也立刻取消。
        // 放在“同一目标跳过”之前：删完光标回到之前到过的位置时，
        // target 可能和 state.target 一样，但状态必须同步，不能直接跳过。
        val deleted = state.lastTextLen != -1 && textLen < state.lastTextLen
        val textChanged = state.lastTextLen != -1 && textLen != state.lastTextLen
        state.lastTextLen = textLen
        if (deleted) {
            state.active = false
            state.current = Rect(target)
            state.target = Rect(target)
            drawable.bounds = Rect(target)
            resumeBlink(editor)
            textView.invalidate()
            return
        }

        // 同一目标重复触发（updateCursorPosition 和 onSelectionChanged
        // 都调了同一次移动）：直接跳过，不重复开滑动。
        if (state.target == target) return

        val dist = hypot(
            (target.centerX() - state.current.centerX()).toFloat(),
            (target.centerY() - state.current.centerY()).toFloat()
        )
        if (dist < 0.5f) {
            // 已经在那了：精确落位，不开循环
            finishGlide(editor, state, target)
            return
        }

        // 打字还是跳跃：打字 = 小距离（< 40px）+ 连续（300ms 内又动了）
        // + 光标在文本末尾或文本刚变过（插入；删除在上面已单独处理，
        // 直接落位）。打字直接落位，不做动画；跳跃才滑。方向键不改文本，
        // 所以在文本中间按方向键会滑；但在文本末尾按方向键（小距离、连续）
        // 会按打字处理——15px 的移动滑 120ms 和直接落位肉眼看不出区别，
        // 重要的是打字不卡。
        val atEnd = try {
            textView.selectionStart == (textView.text?.length ?: -1)
        } catch (_: Exception) {
            false
        }
        if (dist < 40f && sinceLast < 300 && (atEnd || textChanged)) {
            state.active = false
            state.current = Rect(target)
            state.target = Rect(target)
            drawable.bounds = Rect(target)
            resumeBlink(editor)
            textView.invalidate()
            return
        }

        // 跳跃：记下目标，按恒定速度滑过去（总距离 ÷ 时长滑杆值）。
        // 新目标到来时从 CURRENT 重新算速度，不重叠动画。
        state.target = Rect(target)
        state.totalDist = dist
        state.speedPxPerMs = dist / config.durationMs.toFloat()
        state.lastFrameTime = now
        state.active = true
        // 立刻把 Drawable 写回 CURRENT 边界——系统刚把 bounds 设成目标，
        // 不写回的话下一帧重画前会闪一帧最终位置。
        drawable.bounds = Rect(state.current)
        suppressBlink(editor)
        ensureFrameLoop()
    }

    /** 启动全局帧循环（只在有 Editor 正在滑时跑，滑完就停）。 */
    private fun ensureFrameLoop() {
        if (frameLoopRunning) return
        try {
            frameLoopRunning = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } catch (_: Throwable) {
            // 没有 Looper 的线程（理论上不会，hook 都在主线程）：
            // 循环起不来就直接落位，别让光标卡在半路。
            frameLoopRunning = false
            logOnce("nochoreo", "Choreographer 拿不到，跳跃直接落位")
            for ((editor, state) in states.entries.toList()) {
                if (state.active) finishGlide(editor, state, state.target)
            }
        }
    }

    /** 帧循环的一帧：把每个正在滑的 Editor 的 CURRENT 向 TARGET 推进一步。 */
    private fun stepFrame(nowMs: Long) {
        var anyActive = false
        for ((editor, state) in states.entries.toList()) {
            if (!state.active) continue
            val target = state.target
            val remaining = hypot(
                (target.centerX() - state.current.centerX()).toFloat(),
                (target.centerY() - state.current.centerY()).toFloat()
            )
            if (remaining < 0.5f) {
                finishGlide(editor, state, target)
                continue
            }
            // 本帧走的距离 = 恒定速度 × 距上一帧的时间（夹 100ms，
            // 防止主线程卡了一下后光标一跳跳过头）。
            val dt = (nowMs - state.lastFrameTime).coerceIn(0, 100)
            state.lastFrameTime = nowMs
            val step = state.speedPxPerMs * dt
            val f = (step / remaining).coerceIn(0f, 1f)
            // 按同一比例向目标插值（直线滑过去），宽度保持目标宽度不变。
            val newLeft = lerp(state.current.left, target.left, f)
            val newTop = lerp(state.current.top, target.top, f)
            val newBottom = lerp(state.current.bottom, target.bottom, f)
            val width = target.right - target.left
            val current = Rect(newLeft, newTop, newLeft + width, newBottom)
            state.current = current
            try {
                state.drawable.bounds = Rect(current)
                // 滑动全程保持亮着（每帧刷新 mShowCursor）
                XposedHelpers.setLongField(editor, "mShowCursor", SystemClock.uptimeMillis())
            } catch (_: Throwable) {
            }
            try {
                state.textView.invalidate()
            } catch (_: Throwable) {
            }
            anyActive = true
        }
        if (anyActive) {
            try {
                Choreographer.getInstance().postFrameCallback(frameCallback)
            } catch (_: Throwable) {
                frameLoopRunning = false
            }
        } else {
            frameLoopRunning = false
        }
    }

    /** 滑动结束：精确落在目标边界，恢复正常闪烁。 */
    private fun finishGlide(editor: Any, state: CursorState, target: Rect) {
        state.active = false
        state.current = Rect(target)
        state.target = Rect(target)
        try {
            state.drawable.bounds = Rect(target)
        } catch (_: Throwable) {
        }
        resumeBlink(editor)
        try {
            state.textView.invalidate()
        } catch (_: Throwable) {
        }
    }

    /** 把边界的宽度按用户设的宽度写：right = left + 宽度。 */
    private fun withWidth(rect: Rect, widthPx: Int): Rect =
        Rect(rect.left, rect.top, rect.left + widthPx, rect.bottom)

    /**
     * 滑动期间压住闪烁：mRenderCursorRegardlessTiming = true 让
     * shouldRenderCursor() 直接返回 true（不看时间），光标全程亮着；
     * 滑动结束还原标志并调 makeBlink() 恢复正常闪烁。
     * 字段/方法名在 ColorOS 上可能不同，全部 try/catch，失败就当没压住
     * （滑动本身照常跑，只是可能还会闪一下）。
     */
    private fun suppressBlink(editor: Any) {
        if (blinkSuppressed[editor] == true) return
        try {
            XposedHelpers.setBooleanField(editor, "mRenderCursorRegardlessTiming", true)
            blinkSuppressed[editor] = true
        } catch (_: Throwable) {
            logOnce("blinkflag", "mRenderCursorRegardlessTiming 字段不存在（ColorOS），闪烁压不住")
        }
        try {
            XposedHelpers.setLongField(editor, "mShowCursor", SystemClock.uptimeMillis())
        } catch (_: Throwable) {
        }
    }

    private fun resumeBlink(editor: Any) {
        if (blinkSuppressed[editor] != true) return
        blinkSuppressed[editor] = false
        try {
            XposedHelpers.setBooleanField(editor, "mRenderCursorRegardlessTiming", false)
        } catch (_: Throwable) {
        }
        try {
            XposedHelpers.callMethod(editor, "makeBlink")
        } catch (_: Throwable) {
        }
    }

    /**
     * 光标 Drawable 多试几个字段：Editor 的 mDrawableForCursor /
     * mCursorDrawable，TextView 的 mCursorDrawable / mDrawableForCursor
     * （ColorOS 可能把字段改名或挪到 TextView 上）。
     * 第一次拿到非空的记一条日志，说清是哪个字段、哪个 App。
     */
    private fun getCursorDrawable(editor: Any, textView: TextView): Drawable? {
        val candidates = listOf(
            editor to "mDrawableForCursor",
            editor to "mCursorDrawable",
            textView to "mCursorDrawable",
            textView to "mDrawableForCursor"
        )
        for ((owner, name) in candidates) {
            try {
                val drawable = XposedHelpers.getObjectField(owner, name) as? Drawable
                if (drawable != null) {
                    val ownerName = if (owner === editor) "Editor" else "TextView"
                    logOnce("drawable:$ownerName:$name", "光标 Drawable 来自 $ownerName.$name")
                    return drawable
                }
            } catch (_: Throwable) {
                // 字段名不对就试下一个
            }
        }
        return null
    }

    private fun lerp(a: Int, b: Int, f: Float): Int = (a + (b - a) * f).toInt()
}
