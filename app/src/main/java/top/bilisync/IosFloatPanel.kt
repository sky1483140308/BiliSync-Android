package top.bilisync.clean

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * 全屏播放器二级页面面板（App 设计强制组件之一）。
 *
 * 尺寸与排布按 Material Design 3 Side Sheets 官方指南 + open-ani/animeko 落地实现：
 * - 横屏（Expanded 断点）：贴右侧栏、固定宽 (可用宽×0.28).coerceIn(300dp,400dp)、靠右不内缩、
 *   圆角 16dp；高度按内容包高、上限满高（M3 Anatomy：容器尺寸由内容决定，避免内容少时大片留白）；
 * - 竖屏（Compact 断点）：底部 sheet，对齐 IosSheet 规范（左右/底 14dp、圆角 30dp、上限 62%）；
 * - 右上角圆形 X 关闭，点进下一级时在同一框内替换整页内容（旧页立即退出，绝不叠加两个浮层）。
 * 主色调延续 Clean UI：跟随深浅色主题的 [AppUi.SHEET_BG] / [Ios.LABEL] / [Ios.SUBTITLE] /
 * [AppUi.PRIMARY] / [AppUi.ON_PRIMARY]，不做深色毛玻璃或独立配色。
 *
 * 字阶统一走 [Ios.Type] / [Ios.Grid]，调用点只许引用语义名，禁止散填裸 sp；
 * 8dp 网格 + 48dp 触控热区（视觉尺寸可更小，热区不小于 48dp）。
 */
class IosFloatPanel private constructor(private val act: Activity) {
    private val dialog = Dialog(act, android.R.style.Theme_Translucent_NoTitleBar)
    private val scrim: View
    private val panel: LinearLayout
    private val head: LinearLayout
    private val closeBtn: TextView
    private val titleTv: TextView
    val body: LinearLayout
    private var panelRadius = RADIUS_PANEL
    var onDismiss: (() -> Unit)? = null

    // ===== Clean UI 语义色（动态读取当前主题，深浅色自动跟随）=====
    companion object {
        /** 悬浮框底：Clean UI 浮层底 */
        val PANEL_BG: Int get() = AppUi.SHEET_BG
        /** 内部卡片条：分组灰底 */
        val BAR_BG: Int get() = Ios.FILL
        /** 主文字 / 次级文字 */
        val TEXT: Int get() = Ios.LABEL
        val SUB: Int get() = Ios.SUBTITLE
        /** 选中态（深底浅字、浅底深字） */
        val SELECTED_BG: Int get() = AppUi.PRIMARY
        val SELECTED_TEXT: Int get() = AppUi.ON_PRIMARY

        /** 形状族：外层侧栏 16 / 竖屏 sheet 30 / 卡片 12 / 控件 8，与 8dp 网格一致 */
        const val RADIUS_PANEL = 16
        const val RADIUS_SHEET = 30
        const val RADIUS_CARD = 12
        const val RADIUS_CTRL = 8
        /** 触控热区最小 48dp */
        const val TOUCH = 48

        fun create(act: Activity): IosFloatPanel = IosFloatPanel(act)
    }

    init {
        val c = act
        val root = FrameLayout(c)
        scrim = View(c).apply { setBackgroundColor(0x4D000000.toInt()) }
        root.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        scrim.setOnClickListener { dismiss() }

        panel = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(PANEL_BG)
                cornerRadius = Ios.dpf(c, panelRadius).toFloat()
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, Ios.dpf(c, panelRadius).toFloat())
                }
            }
            elevation = Ios.dp(c, 8).toFloat()
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(panel)

        // 顶部栏：左大标题 + 右上角圆形 X（视觉 24dp，热区 48dp）
        head = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Ios.dp(c, 16), Ios.dp(c, 8), Ios.dp(c, 8), Ios.dp(c, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        titleTv = Ios.tv(c, "", Ios.Type.TITLE, TEXT, 2).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeHit = FrameLayout(c).apply {
            layoutParams = LinearLayout.LayoutParams(Ios.dp(c, TOUCH), Ios.dp(c, TOUCH))
            isClickable = true
            foreground = IosUi.ripple(c)
            setOnClickListener { dismiss() }
        }
        closeBtn = TextView(c).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, Ios.Type.CAPTION)
            setTextColor(Ios.SUBTITLE)
            typeface = Ios.tv(c, "", Ios.Type.CAPTION, weight = 1).typeface
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Ios.FILL)
            }
            layoutParams = FrameLayout.LayoutParams(Ios.dp(c, 24), Ios.dp(c, 24), Gravity.CENTER)
        }
        closeHit.addView(closeBtn)
        head.addView(titleTv)
        head.addView(closeHit)
        panel.addView(head)

        val scroll = ScrollView(c).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        body = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ios.dp(c, 8), 0, Ios.dp(c, 16))
        }
        scroll.addView(body, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        panel.addView(scroll)

        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.setOnDismissListener { onDismiss?.invoke() }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                dismiss(); true
            } else false
        }
    }

    /**
     * 在当前面板内替换整页内容：旧页立即退出，绝不叠加。
     * 形态按屏幕方向分流（M3 Side Sheets + 断点自适应）：
     * - 横屏（Expanded）：贴右侧栏、固定宽 (可用宽×0.28).coerceIn(300dp,400dp)、靠右不内缩、圆角 16dp；
     * - 竖屏（Compact）：底部 sheet，对齐 IosSheet 规范（左右/底 14dp、圆角 30dp、上限 62%），从底部滑入。
     * 两态均「按内容包高、上限截断、内部滚动」，内容少时贴合内容不留大片空白。
     */
    fun showPage(title: String? = null, build: IosFloatPanel.() -> Unit): IosFloatPanel {
        titleTv.text = title.orEmpty()
        titleTv.setTextColor(TEXT)
        titleTv.visibility = if (title.isNullOrEmpty()) View.GONE else View.VISIBLE
        closeBtn.setTextColor(Ios.SUBTITLE)
        (closeBtn.background as? GradientDrawable)?.setColor(Ios.FILL)
        body.removeAllViews()
        build()
        applySize()
        if (!dialog.isShowing) {
            dialog.show()
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (!isLandscape()) slideUpFromBottom()
        }
        return this
    }

    /** 按当前内容重新量高（异步加载结果填充后调用，避免高度停在加载态） */
    fun relayout() {
        if (!dialog.isShowing) return
        applySize()
    }

    private fun isLandscape(): Boolean {
        val wm = act.resources.displayMetrics
        return wm.widthPixels > wm.heightPixels
    }

    private fun slideUpFromBottom() {
        panel.post {
            val h = panel.height.toFloat() + Ios.dp(act, 40)
            panel.translationY = h
            scrim.alpha = 0f
            panel.animate().translationY(0f).setDuration(300)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f)).start()
            scrim.animate().alpha(1f).setDuration(240).start()
        }
    }

    private fun applySize() {
        val wm = act.resources.displayMetrics
        val isLand = wm.widthPixels > wm.heightPixels
        val lp = panel.layoutParams as FrameLayout.LayoutParams

        // 横屏 = M3 Side Sheets（Expanded）：贴右、固定宽 (可用宽×0.28).coerceIn(300,400)dp、
        // 靠右不内缩、圆角 16dp；竖屏 = M3 Bottom sheet（Compact）：左右/底 14dp、圆角 30dp。
        // 两态均「按内容包高、上限截断、内部滚动」：内容少时贴合内容不留大片空白，
        // 内容多时到上限内部滚动（M3 Anatomy：容器尺寸由元素占据空间决定）。
        val panelW: Int
        val maxH: Int
        if (isLand) {
            panelRadius = RADIUS_PANEL
            panelW = (wm.widthPixels * 0.28f).toInt()
                .coerceIn(Ios.dp(act, 300), Ios.dp(act, 400))
            maxH = wm.heightPixels
            lp.gravity = Gravity.CENTER_VERTICAL or Gravity.END
            lp.topMargin = 0
            lp.bottomMargin = 0
            lp.leftMargin = 0
            lp.rightMargin = 0
        } else {
            panelRadius = RADIUS_SHEET
            panelW = wm.widthPixels - Ios.dp(act, 28)
            maxH = (wm.heightPixels * 0.62f).toInt()
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            lp.topMargin = 0
            lp.bottomMargin = Ios.dp(act, 14)
            lp.leftMargin = 0
            lp.rightMargin = 0
        }
        (panel.background as? GradientDrawable)?.cornerRadius = Ios.dpf(act, panelRadius).toFloat()
        panel.invalidateOutline()

        val wSpec = View.MeasureSpec.makeMeasureSpec(panelW, View.MeasureSpec.EXACTLY)
        head.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        body.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val chromeH = head.measuredHeight + Ios.dp(act, 8 + 16)
        val panelH = (chromeH + body.measuredHeight).coerceAtMost(maxH)
        lp.width = panelW
        lp.height = panelH
        panel.layoutParams = lp
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun dismiss() {
        if (dialog.isShowing) {
            try { dialog.dismiss() } catch (_: Exception) {}
        }
    }

    // ===== 统一卡片条与行组件（字阶/间距只引用 Ios.Type / Ios.Grid）=====

    /** 分组灰底圆角卡片条（单一容器，多行用发丝分隔线，不逐行套卡） */
    fun card(): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(BAR_BG)
            cornerRadius = Ios.dpf(act, RADIUS_CARD).toFloat()
        }
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = Ios.dp(act, Ios.Grid.PAD_X)
            rightMargin = Ios.dp(act, Ios.Grid.PAD_X)
            bottomMargin = Ios.dp(act, 8)
        }
    }

    /** 往卡片里追加一行（自动在非首行前插入发丝分隔线） */
    fun addRow(card: LinearLayout, row: View, insetDp: Int = Ios.Grid.PAD_X): View {
        if (card.childCount > 0) card.addView(Ios.hairline(act, insetDp))
        card.addView(row)
        return row
    }

    fun cardText(text: String, size: Float = Ios.Type.BODY, color: Int = TEXT,
                 weight: Int = 0, padV: Int = 16, padH: Int = Ios.Grid.PAD_X): TextView =
        Ios.tv(act, text, size, color, weight).apply {
            setPadding(Ios.dp(act, padH), Ios.dp(act, padV), Ios.dp(act, padH), Ios.dp(act, padV))
        }

    /** 卡片条内一行：左侧图标 + 标题 + 右侧开关/值 + 可选箭头 */
    fun row(
        title: String,
        subtitle: String? = null,
        leadingGlyph: String? = null,
        trailing: View? = null,
        chevron: Boolean = false,
        /** 同卡内只要有一行带图标，所有行都传 true 留出等量图标列占位，保证左基线齐平 */
        iconSlot: Boolean = false,
        titleSize: Float = Ios.Type.BODY,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val hasIcon = leadingGlyph != null || iconSlot
        val outer = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = Ios.dp(act, Ios.Grid.ROW_H)
            setPadding(Ios.dp(act, Ios.Grid.PAD_X), Ios.dp(act, 8), Ios.dp(act, Ios.Grid.PAD_X), Ios.dp(act, 8))
            if (onClick != null) {
                isClickable = true
                IosUi.ripple(act)?.let { foreground = it }
                setOnClickListener { onClick() }
            }
        }
        val top = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        if (hasIcon) {
            val slot = FrameLayout(act).apply {
                layoutParams = LinearLayout.LayoutParams(Ios.dp(act, Ios.Grid.ICON_W), Ios.dp(act, Ios.Grid.ICON_W))
                    .apply { rightMargin = Ios.dp(act, Ios.Grid.ICON_GAP) }
            }
            if (leadingGlyph != null) slot.addView(ImageView(act).apply {
                setImageDrawable(GlyphDrawable(leadingGlyph, Ios.LABEL, Ios.dp(act, 22).toFloat()))
                layoutParams = FrameLayout.LayoutParams(Ios.dp(act, Ios.Grid.ICON_W), Ios.dp(act, Ios.Grid.ICON_W))
            })
            top.addView(slot)
        }
        top.addView(Ios.tv(act, title, titleSize, TEXT, if (titleSize >= Ios.Type.TITLE) 2 else 0),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing != null) top.addView(trailing)
        if (chevron) top.addView(ImageView(act).apply {
            setImageDrawable(GlyphDrawable("chevronRight", Ios.TERTIARY, Ios.dp(act, 15).toFloat()))
            layoutParams = LinearLayout.LayoutParams(Ios.dp(act, 15), Ios.dp(act, 15))
                .apply { leftMargin = Ios.dp(act, 6) }
        })
        outer.addView(top)
        if (subtitle != null) {
            outer.addView(Ios.tv(act, subtitle, Ios.Type.SUB, SUB).apply {
                setPadding(if (hasIcon) Ios.dp(act, Ios.Grid.ICON_W + Ios.Grid.ICON_GAP) else 0,
                    Ios.dp(act, 4), 0, 0)
            })
        }
        return outer
    }

    /** Clean UI 主题开关（开启态走主题色，跟随深浅色） */
    fun cleanSwitch(checked: Boolean): IosSwitch = IosSwitch(act).apply { setChecked(checked) }

    /** 圆角胶囊标签（弹幕源切换，视觉 40dp、热区 48dp） */
    fun pill(text: String, on: Boolean, onClick: () -> Unit): View {
        val hit = FrameLayout(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ios.dp(act, TOUCH))
                .apply { rightMargin = Ios.dp(act, 8) }
            isClickable = true
            foreground = IosUi.ripple(act)
            setOnClickListener { onClick() }
        }
        hit.addView(Ios.tv(act, text, Ios.Type.SUB, if (on) SELECTED_TEXT else SUB, if (on) 2 else 0).apply {
            gravity = Gravity.CENTER
            setPadding(Ios.dp(act, 16), 0, Ios.dp(act, 16), 0)
            background = GradientDrawable().apply {
                setColor(if (on) SELECTED_BG else BAR_BG)
                cornerRadius = Ios.dpf(act, 20).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ios.dp(act, 40))
        })
        return hit
    }

    /** Clean UI 分段控件（选中态深底浅字、浅底深字，热区 48dp） */
    fun segmented(items: List<String>, widthDp: Int): Segmented = Segmented(act, items, widthDp)

    class Segmented(c: Context, items: List<String>, widthDp: Int) : LinearLayout(c) {
        private val tvs = mutableListOf<TextView>()
        var onSelect: ((Int) -> Unit)? = null
        var selectedIndex = 0
            private set

        init {
            orientation = HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Ios.FILL)
                cornerRadius = Ios.dpf(c, RADIUS_CTRL).toFloat()
            }
            setPadding(Ios.dp(c, 2), Ios.dp(c, 2), Ios.dp(c, 2), Ios.dp(c, 2))
            layoutParams = LinearLayout.LayoutParams(Ios.dp(c, widthDp), Ios.dp(c, TOUCH))
            items.forEach { label ->
                val tv = Ios.tv(c, label, Ios.Type.SUB, Ios.SUBTITLE).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    isClickable = true
                    setOnClickListener { select(tvs.indexOf(this)) }
                }
                tvs.add(tv); addView(tv)
            }
            select(0, fire = false)
        }

        fun select(idx: Int, fire: Boolean = true) {
            if (idx !in tvs.indices) return
            selectedIndex = idx
            tvs.forEachIndexed { i, tv ->
                tv.background = if (i == idx) GradientDrawable().apply {
                    setColor(AppUi.PRIMARY)
                    cornerRadius = Ios.dpf(context, 6).toFloat()
                } else null
                tv.setTextColor(if (i == idx) AppUi.ON_PRIMARY else Ios.SUBTITLE)
                tv.typeface = if (i == idx) Ios.tv(context, "", Ios.Type.SUB, weight = 2).typeface
                              else Ios.tv(context, "", Ios.Type.SUB).typeface
            }
            if (fire) onSelect?.invoke(idx)
        }
    }

    /** Clean UI 滑块（已填充轨道与圆点走主题色，跟随深浅色） */
    fun cleanSeekBar(): SeekBar {
        val barH = Ios.dp(act, 4)
        val thumbH = Ios.dp(act, 20)
        val inset = ((thumbH - barH) / 2).coerceAtLeast(0)
        val track = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
            cornerRadius = Ios.dpf(act, 2).toFloat(); setColor(Ios.SEP); setSize(0, barH)
        }, 0, inset, 0, inset)
        val prog = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
            cornerRadius = Ios.dpf(act, 2).toFloat(); setColor(AppUi.PRIMARY); setSize(0, barH)
        }, 0, inset, 0, inset)
        val clip = android.graphics.drawable.ClipDrawable(prog, Gravity.START,
            android.graphics.drawable.ClipDrawable.HORIZONTAL)
        val layers = android.graphics.drawable.LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background); setId(1, android.R.id.progress)
        }
        val thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setSize(thumbH, thumbH)
            setColor(AppUi.PRIMARY)
        }
        return SeekBar(act).apply {
            progressDrawable = layers; this.thumb = thumb
            splitTrack = false; setPadding(0, 0, 0, 0); background = null
            minimumHeight = Ios.dp(act, TOUCH)
        }
    }
}
