package com.naonao.snapcopy

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * v4.0 剪贴板面板：纯 View 实现（LinearLayout + ScrollView + 双列），
 * 不再用 Compose。
 *
 * 为什么重写：v3 的面板是挂在无障碍服务里的 ComposeView（自己拼的
 * OverlayLifecycleOwner + SavedStateRegistry + WindowRecomposerPolicy）。
 * 用户一点“打开剪贴板”就直接退回桌面——服务和 App 是同一个进程，
 * 服务主线程上一个未捕获异常（面板打开时的 lifecycle/recomposer 初始化）
 * 会把整个进程拖垮，表现就是 App 直接消失。静态读代码定位不到是哪一行
 * 先炸（setContent 本身不同步执行，异常发生在重组时），
 * 所以本版把整条可疑链路（ComposeView / LifecycleOwner /
 * SavedStateRegistry / recomposer / DropdownMenu 的 PopupWindow）一次
 * 拆掉：面板里没有任何 Compose，打开面板不可能再死在那上面。
 *
 * 外观保持 v2/v3：深色磨砂底、顶部“剪贴板”标题、全部 / 收藏 / 图片 /
 * 文本小药丸 tab（文件 / 链接灰掉，不造假数据）、两列瀑布流卡片、
 * 每张卡片带相对时间、收藏星和 ... 菜单（点开是卡片内展开的一排小按钮，
 * 不用 PopupWindow，免得在 overlay 窗口里弹不出）、图片卡按原图比例、
 * 文字卡大字。点卡片 = 重新复制；长按卡片 = 复制 + 粘贴到当前输入框
 * （和之前“拖出来松手粘贴”一个效果，只是改成长按，免得和滚动抢手势）。
 *
 * 宿主有两个：无障碍服务里的 overlay（ClipboardPanelView 直接挂进
 * FrameLayout 窗口框）和 ClipboardActivity（App 里主动打开时用）。
 */
class ClipboardPanelView(
    context: Context,
    private val onClose: () -> Unit
) : LinearLayout(context) {

    private enum class ClipTab { ALL, FAV, IMAGE, TEXT }

    private var items: List<ClipItem> = emptyList()
    private var tab = ClipTab.ALL
    private var query = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private var openMenu: View? = null
    /** v6.0：面板正在关闭时，刷新线程回主线程的 rebuild 不再执行——
     * 之前关闭动画播着、广播一到就 rebuild，内容在淡出里重排，肉眼就是闪一下。 */
    private var closing = false
    /** v9.0：刷新代次——每次点“清空全部”就 +1。refresh() 是异步的
     * （后台线程读历史、再 post 回主线程 rebuild），清空前已经在路上
     * 的旧刷新线程读到的还是清空前的旧列表，它的 post 要是晚于清空
     * 回来，就会把删掉的卡片又画回去。代次对不上就直接丢弃，
     * 只有最新一次 refresh 的结果才能上屏。 */
    private var refreshGen = 0

    /**
     * v12.1：快照磨砂底 + 拖动“抬起”态。
     * setFrostBackground：有磨砂图就用磨砂 + 玻璃层，没有就回退纯玻璃底；
     * refresh() 只重建卡片，不碰 background，磨砂不会被刷新刷掉。
     * setLifted：拖动中描边/高光更亮一档（GlassKit lifted），看着像浮起来了；
     * 磨砂有就带着磨砂一起换，没磨砂就换纯玻璃底——磨砂不会丢。
     */
    private var currentFrost: Bitmap? = null
    fun setFrostBackground(frost: Bitmap?) {
        currentFrost = frost
        background = if (frost != null) {
            GlassKit.panelBackgroundWithFrost(context, 24, frost)
        } else {
            GlassKit.panelBackground(context, 24)
        }
    }
    fun setLifted(lifted: Boolean) {
        val frost = currentFrost
        background = if (frost != null) {
            GlassKit.panelBackgroundWithFrost(context, 24, frost, lifted = lifted)
        } else {
            GlassKit.panelBackground(context, 24, lifted = lifted)
        }
    }

    private fun registerClipReceiver() {
        if (receiverRegistered) return
        try {
            context.registerReceiver(
                clipChangedReceiver,
                IntentFilter(SnapAccessibilityService.ACTION_CLIPBOARD_CHANGED),
                Context.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        } catch (_: Exception) {
        }
    }
    /**
     * v6.0：关闭前调——先把剪贴板广播接收器注销、拦住还没回来的刷新。
     * v8.0：关闭动画已删（closeClipboardOverlay 立即移除），shutdown 后
     * 面板立刻从 WindowManager 摘掉，closing 拦的是摘掉前一刻已经在
     * 路上的刷新/解码回调，别让它们在摘掉的瞬间改布局。
     */
    fun shutdown() {
        closing = true
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(clipChangedReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
    }

    /**
     * v5.0：剪贴板一有新内容（截屏复制、裁剪复制、卡片重拷、文字复制）
     * 就收到广播、立刻刷新——之前面板只在创建时读一次历史，面板开着
     * 的时候再复制一张图，面板里永远看不到它。
     */
    private val clipChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
        }
    }
    private var receiverRegistered = false

    override fun onDetachedFromWindow() {
        shutdown()
        super.onDetachedFromWindow()
    }

    /**
     * v6.0 根因：两列卡片一直看不见，就是这两行的 LayoutParams 写错了。
     * columnLeft/columnRight 是 LinearLayout，LayoutParams(0, WRAP_CONTENT, 1f)
     * 是 LinearLayout 的权重布局——但它俩是被塞进 leftWrap/rightWrap
     * 两个 FrameLayout 里的。FrameLayout 收到不是自己家的 LayoutParams
     * 会原样转一份：宽 0 留下、权重 1f 直接丢掉，两列实际宽 0px。
     * 卡片都建出来了（所以左下角“ N 条”的计数一直是对的），
     * 只是 0 宽所以一张都看不见。修法：直接给 FrameLayout 的
     * LayoutParams(MATCH_PARENT, WRAP_CONTENT)，两列各占一半。
     */
    private val columnLeft = LinearLayout(context).apply {
        orientation = VERTICAL
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
    }
    private val columnRight = LinearLayout(context).apply {
        orientation = VERTICAL
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
    }
    private val countText = TextView(context).apply {
        textSize = 13f
        setTextColor(0x8CFFFFFF.toInt())
        layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
    }
    private val emptyText = TextView(context).apply {
        textSize = 15f
        setTextColor(0x99FFFFFF.toInt())
        gravity = Gravity.CENTER
        visibility = View.GONE
        layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(32) }
    }
    private val searchField = EditText(context).apply {
        hint = "搜文字卡片…"
        textSize = 14f
        setTextColor(0xFFFFFFFF.toInt())
        setHintTextColor(0x80FFFFFF.toInt())
        setSingleLine()
        background = GradientDrawable().apply {
            setColor(0xFF3A3A3C.toInt())
            cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(12), dp(8), dp(12), dp(8))
        visibility = View.GONE
        layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
    }

    init {
        orientation = VERTICAL
        // v11.0：液态玻璃底（半透明 + 顶部高光 + 淡描边，24dp 圆角）。
        background = GlassKit.panelBackground(context, 24)
        setPadding(dp(16), dp(12), dp(16), dp(12))

        // 顶栏：标题 + 搜索开关 + 关闭（v6.0：三个按钮的点按区加到 48dp，
        // 之前只有 8/4dp padding，实际可点高度不到 30dp，手指点不中）
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "剪贴板"
            textSize = 22f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val searchBtn = TextView(context).apply {
            text = "⌕"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener {
                val show = searchField.visibility != View.VISIBLE
                searchField.visibility = if (show) View.VISIBLE else View.GONE
                if (!show) {
                    query = ""
                    searchField.setText("")
                    rebuild()
                }
            }
        }
        // v5.0：手动刷新按钮——面板开着时点一下就重读历史 + 系统剪贴板。
        val refreshBtn = TextView(context).apply {
            text = "↻"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { refresh() }
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { onClose() }
        }
        // v12.1：三个顶栏按钮按压回缩。
        OverlayAnim.pressFeedback(searchBtn, 0.9f)
        OverlayAnim.pressFeedback(refreshBtn, 0.9f)
        OverlayAnim.pressFeedback(closeBtn, 0.9f)
        header.addView(title)
        header.addView(refreshBtn)
        header.addView(searchBtn)
        header.addView(closeBtn)
        addView(header)
        addView(searchField)
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                rebuild()
            }
        })

        // tab 行：小药丸（11sp、24dp 高）
        val tabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        fun tabChip(label: String, target: ClipTab?, enabled: Boolean = true): TextView {
            return TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(
                    if (!enabled) 0x59FFFFFF.toInt() else 0xFFFFFFFF.toInt()
                )
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(
                        when {
                            !enabled -> 0x0FFFFFFF.toInt()
                            target != null && tab == target -> GlassKit.PRIMARY_GREEN
                            else -> 0x1FFFFFFF.toInt()
                        }
                    )
                    cornerRadius = dp(12).toFloat()
                }
                setPadding(dp(6), 0, dp(6), 0)
                layoutParams = LayoutParams(
                    LayoutParams.WRAP_CONTENT, dp(24)
                ).apply { marginEnd = dp(6) }
                if (enabled && target != null) {
                    setOnClickListener {
                        tab = target
                        refresh()
                    }
                }
                // v12.1：按压回缩。
                OverlayAnim.pressFeedback(this, 0.94f)
            }
        }
        tabs.addView(tabChip("全部", ClipTab.ALL))
        tabs.addView(tabChip("收藏", ClipTab.FAV))
        tabs.addView(tabChip("图片", ClipTab.IMAGE))
        tabs.addView(tabChip("文本", ClipTab.TEXT))
        tabs.addView(tabChip("文件", null, enabled = false))
        tabs.addView(tabChip("链接", null, enabled = false))
        addView(tabs)

        // 提示行
        val hint = TextView(context).apply {
            text = "点一下重新复制 · 长按直接粘贴到输入框"
            textSize = 12f
            setTextColor(0x8CFFFFFF.toInt())
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        addView(hint)
        addView(emptyText)

        // 双列瀑布流：ScrollView 里左右两个竖列，按估算高度分到短的那边
        val columns = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(12) }
        }
        val scroll = ScrollView(context).apply {
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT
            )
        }
        val columnsInner = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            )
        }
        val leftWrap = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(5)
            }
        }
        val rightWrap = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(5)
            }
        }
        leftWrap.addView(columnLeft)
        rightWrap.addView(columnRight)
        columnsInner.addView(leftWrap)
        columnsInner.addView(rightWrap)
        scroll.addView(columnsInner)
        columns.addView(scroll)
        addView(columns)

        // 底栏：条数 + 保存文字 + 清空
        val bottom = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        bottom.addView(countText)
        bottom.addView(pillButton("保存文字") {
            val text = ScreenshotHelper.readSystemClipboardText(context)
            if (text == null) {
                Toast.makeText(context, "剪贴板里没有文字", Toast.LENGTH_SHORT).show()
            } else {
                val saved = ClipboardHistory.addText(context, text)
                if (saved == null) {
                    Toast.makeText(context, "这条文字已经存过了", Toast.LENGTH_SHORT).show()
                } else {
                    refresh()
                    Toast.makeText(context, "已保存文字", Toast.LENGTH_SHORT).show()
                }
            }
        })
        bottom.addView(pillButton("清空全部") {
            // v9.0：之前只清历史文件 + meta，文字卡点完还留在屏上，
            // 要关了面板才消失。根因有两个：
            //   ① refresh() 每次都会把系统剪贴板里正有的文字当一条
            //      “sysclip”临时卡片加到最前面（v5 的设计：不写历史，
            //      点一下就能重拷）。只清历史不清系统剪贴板，刷新一跑
            //      这条文字卡就原样回来——图清了（系统剪贴板里没图可同步），
            //      文字还挂着。
            //   ② refresh() 是异步的：清空前已经在路上的旧刷新线程读到
            //      的还是旧列表，它的 post 晚于清空回来，就会把删掉的
            //      卡片又画回去（见 refreshGen）。
            // 修法：清空历史的同时把系统剪贴板也清空（clearPrimaryClip，
            // API 28+，本工程 minSdk 28），再把 sync 的“已同步 URI”
            // 记号清掉（不然下次再拷同一张图会被当成已同步而跳过），
            // 代次 +1 让在路上的旧刷新全部作废，最后 refresh() 立即重建——
            // 图片卡和文字卡同一帧消失，不用关面板。
            ClipboardHistory.clear(context)
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.clearPrimaryClip()
            } catch (_: Exception) {
            }
            SnapPrefs.setLastSyncedClipUri(context, null)
            refreshGen++
            refresh()
            Toast.makeText(context, "已清空", Toast.LENGTH_SHORT).show()
        })
        addView(bottom)

        refresh()
        registerClipReceiver()
    }

    private fun pillButton(label: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setTextColor(0xFFFFFFFF.toInt())
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                setColor(0x1FFFFFFF.toInt())
                cornerRadius = dp(18).toFloat()
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            setOnClickListener { onClick() }
        }
    }

    /**
     * 重新读历史（后台线程读，主线程重建卡片）。
     * v9.0：代次检查——出发时记下 refreshGen，post 回来时对不上
     * （中途有人点了“清空全部”）就直接丢弃，别把旧列表画回去。
     * v5.0：每次刷新都先做两件事——① 把系统剪贴板里正有的图片同步
     * 进历史（别的 App 拷的图也能在面板里看到）；② 系统剪贴板里
     * 正有文字、历史里又没有它时，当一条临时卡片放最前面（不写
     * 历史，关面板就没了，点一下就能重新复制它）。
     */
    fun refresh() {
        val gen = refreshGen
        Thread {
            ClipboardHistory.syncFromSystemClipboard(context)
            val all = ClipboardHistory.listItems(context).toMutableList()
            val sysText = ClipboardHistory.systemClipboardText(context)?.trim()
            if (!sysText.isNullOrBlank() &&
                all.none { it.type == ClipType.TEXT && it.text == sysText }
            ) {
                all.add(
                    0,
                    ClipItem(
                        id = "sysclip",
                        type = ClipType.TEXT,
                        filePath = null,
                        text = sysText,
                        timeMs = System.currentTimeMillis(),
                        favorite = false
                    )
                )
            }
            mainHandler.post {
                if (closing || gen != refreshGen) return@post
                items = all
                rebuild()
            }
        }.start()
    }

    private fun filtered(): List<ClipItem> {
        return items.filter { item ->
            val tabOk = when (tab) {
                ClipTab.ALL -> true
                ClipTab.FAV -> item.favorite
                ClipTab.IMAGE -> item.type == ClipType.IMAGE
                ClipTab.TEXT -> item.type == ClipType.TEXT
            }
            val queryOk = query.isBlank() ||
                (item.type == ClipType.TEXT && (item.text ?: "").contains(query, ignoreCase = true))
            tabOk && queryOk
        }
    }

    private fun rebuild() {
        columnLeft.removeAllViews()
        columnRight.removeAllViews()
        openMenu = null
        val list = filtered()
        countText.text = "${items.size} 条"
        emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        emptyText.text = if (items.isEmpty()) "还没有复制过的内容" else "这个分类里没有内容"
        var leftH = 0
        var rightH = 0
        for (item in list) {
            val card = buildCard(item)
            // 按估算高度分到短的列：图片按宽高比估，文字按字数估
            val estH = when (item.type) {
                ClipType.IMAGE -> 180
                ClipType.TEXT -> 90 + minOf((item.text?.length ?: 0) / 12, 6) * 24
            }
            if (leftH <= rightH) {
                columnLeft.addView(card)
                leftH += estH
            } else {
                columnRight.addView(card)
                rightH += estH
            }
        }
    }

    private fun buildCard(item: ClipItem): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF2C2C2E.toInt())
                cornerRadius = dp(24).toFloat()
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        // 卡片头：相对时间 + 收藏星 + ... 菜单
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val time = TextView(context).apply {
            text = formatRelativeTime(item.timeMs)
            textSize = 12f
            setTextColor(0x99FFFFFF.toInt())
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        val star = TextView(context).apply {
            text = if (item.favorite) "★" else "☆"
            textSize = 18f
            setTextColor(
                if (item.favorite) 0xFFFFC107.toInt() else 0x99FFFFFF.toInt()
            )
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                ClipboardHistory.toggleFavorite(context, item.id)
                refresh()
            }
        }
        val more = TextView(context).apply {
            text = "⋯"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(0xB3FFFFFF.toInt())
            setPadding(dp(4), 0, dp(4), 0)
        }
        header.addView(time)
        header.addView(star)
        header.addView(more)
        card.addView(header)

        // ... 菜单：卡片内展开的一排小按钮（不用 PopupWindow）
        val menu = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        fun menuItem(label: String, action: () -> Unit) {
            val tv = TextView(context).apply {
                text = label
                textSize = 14f
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setOnClickListener {
                    menu.visibility = View.GONE
                    openMenu = null
                    action()
                }
                // v12.1：菜单项按压回缩。
                OverlayAnim.pressFeedback(this, 0.97f)
            }
            menu.addView(tv)
        }
        menuItem("复制") { copyItem(item) }
        menuItem("粘贴到输入框") {
            copyItem(item)
            SnapAccessibilityService.requestPaste(context)
        }
        menuItem(if (item.favorite) "取消收藏" else "收藏") {
            ClipboardHistory.toggleFavorite(context, item.id)
            refresh()
        }
        if (item.type == ClipType.IMAGE) {
            menuItem("识别文字 / 扫码") {
                item.filePath?.let { ScreenshotHelper.requestOcr(context, File(it)) }
            }
            menuItem("钉住到屏幕上") {
                item.filePath?.let { ScreenshotHelper.requestPin(context, File(it)) }
            }
        } else {
            menuItem("钉住这段文字") {
                item.text?.let { ScreenshotHelper.requestPinText(context, it) }
            }
        }
        menuItem("删除") {
            if (item.id == "sysclip") {
                // 临时卡片（系统剪贴板里的文字）不在历史里，直接从列表里拿掉
                items = items.filter { it.id != "sysclip" }
                rebuild()
            } else {
                ClipboardHistory.deleteItem(context, item)
                refresh()
            }
        }
        more.setOnClickListener {
            if (menu.visibility == View.VISIBLE) {
                menu.visibility = View.GONE
                openMenu = null
            } else {
                openMenu?.visibility = View.GONE
                menu.visibility = View.VISIBLE
                openMenu = menu
            }
        }
        card.addView(menu)

        // 内容：图片按原图比例，文字大字
        when (item.type) {
            ClipType.IMAGE -> {
                // v6.0：图片打不开时显示占位字，不再悄悄留一张空白卡；
                // 解码成功后按宽高比把 ImageView 的高定死（之前只靠
                // adjustViewBounds + WRAP_CONTENT，位图回来之前高度是 0）。
                val image = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    layoutParams = LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                        }
                    }
                    clipToOutline = true
                }
                val placeholder = TextView(context).apply {
                    text = "图片打不开"
                    textSize = 13f
                    setTextColor(0x99FFFFFF.toInt())
                    gravity = Gravity.CENTER
                    visibility = View.GONE
                    layoutParams = LayoutParams(
                        LayoutParams.MATCH_PARENT, dp(80)
                    ).apply { topMargin = dp(4) }
                }
                card.addView(image)
                card.addView(placeholder)
                Thread {
                    var bmp: Bitmap? = null
                    var aspect = 1f
                    try {
                        val path = item.filePath
                        if (path != null) {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(path, bounds)
                            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                                aspect = bounds.outWidth.toFloat() / bounds.outHeight
                                var sample = 1
                                while (bounds.outWidth / sample > 480) sample *= 2
                                bmp = BitmapFactory.decodeFile(
                                    path, BitmapFactory.Options().apply { inSampleSize = sample }
                                )
                            }
                        }
                    } catch (_: Exception) {
                        bmp = null
                    }
                    val decoded = bmp
                    val ratio = aspect
                    mainHandler.post {
                        if (closing) return@post
                        if (decoded != null) {
                            image.setImageBitmap(decoded)
                            // 高度按列宽和宽高比定死，不等 measure 猜
                            // v8.0：内层 post 也要查 closing——外层 post 查过
                            // 不代表这里还活着：解码在关闭前一刻完成，内层
                            // post 回来时面板可能已经在关了，再 requestLayout
                            // 就是关闭过程中的一次内容跳变（闪一下的第三条路）。
                            image.post {
                                if (closing) return@post
                                val w = image.width
                                if (w > 0) {
                                    val h = (w / ratio).toInt().coerceAtLeast(dp(60))
                                    if (image.layoutParams.height != h) {
                                        image.layoutParams =
                                            LayoutParams(LayoutParams.MATCH_PARENT, h)
                                        image.requestLayout()
                                    }
                                }
                            }
                        } else {
                            placeholder.visibility = View.VISIBLE
                        }
                    }
                }.start()
            }
            ClipType.TEXT -> {
                val tv = TextView(context).apply {
                    text = item.text ?: ""
                    textSize = 18f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(0xFFFFFFFF.toInt())
                    maxLines = 8
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LayoutParams(
                        LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                card.addView(tv)
            }
        }

        // 点一下 = 重新复制；长按 = 复制 + 粘贴到当前输入框
        card.setOnClickListener { copyItem(item) }
        card.setOnLongClickListener {
            card.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            copyItem(item)
            SnapAccessibilityService.requestPaste(context)
            true
        }
        // v12.1：卡片按压回缩（轻一点，0.98）。
        OverlayAnim.pressFeedback(card, 0.98f)
        return card
    }

    private fun copyItem(item: ClipItem) {
        when (item.type) {
            ClipType.IMAGE -> item.filePath?.let {
                ScreenshotHelper.copyImageToClipboard(context, File(it), saveHistory = false)
            }
            ClipType.TEXT -> item.text?.let {
                ScreenshotHelper.copyTextToClipboard(context, it)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
