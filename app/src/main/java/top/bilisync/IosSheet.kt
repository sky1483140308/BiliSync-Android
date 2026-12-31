package top.bilisync.clean

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 原生 iOS 风格次级页面（Page Sheet / Grouped List / Alert / Action Sheet）。
 * 设计原则：系统分组灰底 + 纯白圆角卡片 + 发丝分隔线 + 系统蓝强调色，克制、留白充足。
 * 所有次级页面（登录 / 邀请 / 加入 / 设置 / 画质 / 弹幕 / 换源…）统一走这里，
 * 不再混用 Material Dialog 与深色组件。
 */
object Ios {
    // 双主题 token（明暗由 AppUi.applyTheme 调度）
    var BG = 0xFFF2F2F7.toInt()
    var CARD = 0xFFFFFFFF.toInt()
    var LABEL = 0xFF000000.toInt()
    var SECONDARY = 0xFF6E6E73.toInt()   // 浅色次要文字（压深到白底 ≥4.6:1；暗色见 applyDark）
    var TERTIARY = 0xFF8E8E93.toInt()    // 浅色占位/箭头（图形 3:1 达标）
    var SEP = 0xFFD9D9DE.toInt()
    var BLUE = 0xFF007AFF.toInt()
    var GREEN = 0xFF34C759.toInt()
    var RED = 0xFFFF3B30.toInt()
    var FILL = 0xFFE9E9EE.toInt()
    var SUBTITLE = 0xFF6D6D72.toInt()

    /** 深色模式（Clean 规范暗色映射） */
    fun applyDark() {
        BG = 0xFF0E0E10.toInt(); CARD = 0xFF17171A.toInt(); LABEL = 0xFFF2F2F5.toInt()
        SECONDARY = 0xFFADADB5.toInt(); TERTIARY = 0xFF8A8A93.toInt(); SEP = 0x22FFFFFF
        BLUE = 0xFFB9B9C0.toInt(); GREEN = 0xFF34C759.toInt(); RED = 0xFFFF453A.toInt()
        FILL = 0xFF1B1B1E.toInt(); SUBTITLE = 0xFFADADB5.toInt()
    }

    /** 浅色模式（iOS 原生浅色组） */
    fun applyLight() {
        BG = 0xFFF2F2F7.toInt(); CARD = 0xFFFFFFFF.toInt(); LABEL = 0xFF000000.toInt()
        SECONDARY = 0xFF6E6E73.toInt(); TERTIARY = 0xFF8E8E93.toInt(); SEP = 0xFFD9D9DE.toInt()
        BLUE = 0xFF007AFF.toInt(); GREEN = 0xFF34C759.toInt(); RED = 0xFFFF3B30.toInt()
        FILL = 0xFFE9E9EE.toInt(); SUBTITLE = 0xFF6D6D72.toInt()
    }
    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density + 0.5f).toInt()

    /** 临界阻尼弹簧曲线（对应 SwiftUI spring(response:0.35, dampingFraction:1.0)，无回弹） */
    val SPRING: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    /** 浮层/抽屉弹簧（对应 dampingFraction 0.85，尾端轻微回弹） */
    val SPRING_SOFT: Interpolator = PathInterpolator(0.34f, 1.08f, 0.64f, 1f)
    fun dpf(c: Context, v: Float): Int = (v * c.resources.displayMetrics.density + 0.5f).toInt()
    fun dpf(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density + 0.5f).toInt()

    // ===== 强制字阶（App 设计硬性规范：只许引用语义名，禁止散填裸 sp）=====
    // 依据 Apple HIG Dynamic Type / Material 3 Type scale，裁到 4 级 + 关键值，间隔拉开
    object Type {
        const val TITLE = 20f      // 浮层大标题，Bold
        const val BODY = 16f       // 行主标题、开关行
        const val SUB = 14f        // 副标题、右侧值、按钮
        const val CAPTION = 12f    // 分组标题、脚注、pill
        const val VALUE = 26f      // 口令/关键值，Bold + letterSpacing
    }
    // ===== 8dp 网格（间距/行高/图标列统一，保证左基线齐平）=====
    object Grid {
        const val ROW_H = 52       // 行最小高（≥44pt 点击区）
        const val PAD_X = 16       // 卡片左右内边距
        const val ICON_W = 24      // 固定图标列宽（无图标行也留占位）
        const val ICON_GAP = 12    // 图标与文字间距
        const val SECTION_GAP = 16 // 分组间距
        const val CARD_R = 20      // 卡片圆角
    }

    private val regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val boldTf: Typeface = Typeface.create("sans-serif", Typeface.BOLD)

    /** weight: 0 常规 / 1 中等 / 2 加粗 */
    fun tv(c: Context, text: String, sp: Float, color: Int = LABEL, weight: Int = 0): TextView =
        TextView(c).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(color)
            includeFontPadding = false
            typeface = when (weight) {
                1 -> medium
                2 -> boldTf
                else -> regular
            }
            setLineSpacing(dpf(c, 2f).toFloat(), 1.12f)
        }

    fun hairline(c: Context, insetLeftDp: Int = 0): View = View(c).apply {
        setBackgroundColor(SEP)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dpf(c, 0.5f))
        ).apply { leftMargin = dp(c, insetLeftDp) }
    }

    /** 纯白圆角分组卡片：无描边、无阴影（iOS 15+ inset grouped） */
    fun card(c: Context): LinearLayout = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(CARD)
            cornerRadius = dpf(c, 20).toFloat()
        }
        clipToOutline = true
        setPadding(0, 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = dp(c, 16)
            rightMargin = dp(c, 16)
        }
    }

    /** 卡片内的一行：标题 + 可选副标题 / 右侧值 / 箭头 / 自定义尾部控件 */
    fun row(
        c: Context,
        title: String,
        value: String? = null,
        subtitle: String? = null,
        chevron: Boolean = false,
        destructive: Boolean = false,
        trailing: View? = null,
        titleColor: Int? = null,
        titleSize: Float = Type.BODY,
        subtitleSize: Float = Type.SUB,
        valueSize: Float = Type.SUB,
        leading: View? = null,
        /** 同卡内只要有一行带图标，所有行都传 true 留出等量图标列占位，保证左基线齐平 */
        iconSlot: Boolean = false,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val hasIcon = leading != null || iconSlot
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(c, Grid.ROW_H)
            // 8dp 网格：左右统一 16，垂直 8，行高由 ROW_H 兜底
            setPadding(dp(c, Grid.PAD_X), dp(c, 8), dp(c, Grid.PAD_X), dp(c, 8))
            if (onClick != null) {
                isClickable = true
                IosUi.ripple(c)?.let { foreground = it }
                setOnClickListener { onClick() }
            }
        }
        // 固定图标列：有图标则放图标，否则留等宽空白占位，所有行文字左边缘严格对齐
        if (hasIcon) {
            val slot = FrameLayout(c).apply {
                layoutParams = LinearLayout.LayoutParams(dp(c, Grid.ICON_W), dp(c, Grid.ICON_W)).apply {
                    rightMargin = dp(c, Grid.ICON_GAP)
                }
            }
            row.addView(slot)
            if (leading != null) {
                slot.addView(leading.apply {
                    layoutParams = FrameLayout.LayoutParams(dp(c, Grid.ICON_W), dp(c, Grid.ICON_W))
                })
            }
        }
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(tv(c, title, titleSize, titleColor ?: if (destructive) RED else LABEL))
        if (subtitle != null) col.addView(tv(c, subtitle, subtitleSize, SUBTITLE).apply {
            setPadding(0, dp(c, 4), 0, 0)
        })
        row.addView(col)
        if (value != null) row.addView(tv(c, value, valueSize, SECONDARY).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(c, 8), 0, 0, 0)
        })
        if (trailing != null) row.addView(trailing)
        if (chevron) row.addView(ImageView(c).apply {
            setImageDrawable(GlyphDrawable("chevronRight", TERTIARY, dp(c, 15).toFloat()))
            layoutParams = LinearLayout.LayoutParams(dp(c, 15), dp(c, 15)).apply { leftMargin = dp(c, 6) }
        })
        return row
    }

    /**
     * 开关行：标题与开关同一行，副标题独占下方整行（不被开关挤成窄列换行）。
     * 左基线与其他 Ios.row 对齐（iconSlot 传 true 时留图标列占位）。
     */
    fun switchRow(
        c: Context,
        title: String,
        subtitle: String? = null,
        sw: IosSwitch,
        iconSlot: Boolean = false,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val hasIcon = iconSlot
        val outer = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(c, Grid.ROW_H)
            setPadding(dp(c, Grid.PAD_X), dp(c, 8), dp(c, Grid.PAD_X), dp(c, 8))
            if (onClick != null) {
                isClickable = true
                IosUi.ripple(c)?.let { foreground = it }
                setOnClickListener { onClick() }
            }
        }
        val top = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        if (hasIcon) top.addView(View(c).apply {
            layoutParams = LinearLayout.LayoutParams(dp(c, Grid.ICON_W), dp(c, Grid.ICON_W)).apply {
                rightMargin = dp(c, Grid.ICON_GAP)
            }
        })
        top.addView(tv(c, title, Type.BODY, LABEL), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(sw)
        outer.addView(top)
        if (subtitle != null) {
            val subRow = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(c, 4) }
            }
            if (hasIcon) subRow.addView(View(c).apply {
                layoutParams = LinearLayout.LayoutParams(dp(c, Grid.ICON_W), dp(c, Grid.ICON_W)).apply {
                    rightMargin = dp(c, Grid.ICON_GAP)
                }
            })
            subRow.addView(tv(c, subtitle, Type.SUB, SUBTITLE).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            outer.addView(subRow)
        }
        return outer
    }

    /** 往卡片里追加一行（自动在非首行前插入发丝分隔线） */
    fun addRow(card: LinearLayout, row: View, insetDp: Int = 16): View {
        if (card.childCount > 0) card.addView(hairline(card.context, insetDp))
        card.addView(row)
        return row
    }

    /** 无边框输入框（放在白色卡片里，iOS 表单风格） */
    fun field(c: Context, hint: String, value: String = "", singleLine: Boolean = true, maxLen: Int = 0): EditText =
        EditText(c).apply {
            this.hint = hint
            setHintTextColor(Ios.TERTIARY)
            setTextColor(LABEL)
            setText(value)
            textSize = Type.BODY
            includeFontPadding = false
            isSingleLine = singleLine
            background = null
            if (maxLen > 0) filters = arrayOf(InputFilter.LengthFilter(maxLen))
            setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 12))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = if (singleLine) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_FLAG_NO_ENTER_ACTION
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

    /** 整宽填充主按钮（系统蓝，50dp 高，12dp 圆角） */
    fun fillButton(c: Context, text: String, color: Int = BLUE, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY)
            setTextColor(Color.WHITE)
            typeface = medium
            includeFontPadding = false
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dpf(c, 12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(c, Grid.ROW_H)
            ).apply {
                leftMargin = dp(c, 16)
                rightMargin = dp(c, 16)
            }
            isClickable = true
            IosUi.ripple(c)?.let { foreground = it }
            setOnClickListener { onClick() }
        }

    /** 卡片内居中文字按钮（用于「从剪贴板粘贴」「恢复默认」等轻操作） */
    fun cardTextButton(c: Context, text: String, color: Int = BLUE, onClick: () -> Unit): TextView =
        TextView(c).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Type.BODY)
            setTextColor(color)
            includeFontPadding = false
            minimumHeight = dp(c, Grid.ROW_H)
            gravity = Gravity.CENTER
            isClickable = true
            IosUi.ripple(c)?.let { foreground = it }
            setOnClickListener { onClick() }
        }
}

// ==================== iOS 开关 ====================

class IosSwitch(c: Context) : View(c) {
    private val d = resources.displayMetrics.density
    private val trackW = 51f * d
    private val trackH = 31f * d
    private val knobR = 13.5f * d
    private val pad = 2f * d
    private var anim = 0f
    var checked = false
        private set
    var onChanged: ((Boolean) -> Unit)? = null
    /** 可选：开启态轨道颜色（右侧悬浮框用绿色），默认走主题 AppUi.ACCENT */
    var onColor: Int? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rect = RectF()

    init {
        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        knobPaint.setShadowLayer(2f * d, 0f, 1f * d, 0x33000000)
        isClickable = true
        setOnClickListener { toggle() }
    }

    fun setChecked(v: Boolean, notify: Boolean = false) {
        if (checked == v) { anim = if (v) 1f else 0f; invalidate(); return }
        checked = v
        animateTo()
        if (notify) onChanged?.invoke(checked)
    }

    fun toggle() {
        checked = !checked
        animateTo()
        onChanged?.invoke(checked)
    }

    private fun animateTo() {
        animate().cancel()
        val target = if (checked) 1f else 0f
        android.animation.ValueAnimator.ofFloat(anim, target).apply {
            duration = 220
            interpolator = Ios.SPRING_SOFT
            addUpdateListener { anim = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(trackW.toInt(), widthMeasureSpec),
            resolveSize(trackH.toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = trackW; val h = trackH
        val top = (height - h) / 2f
        rect.set(0f, top, w, top + h)
        val off = if (AppUi.isDark) Color.rgb(42, 42, 47) else Color.rgb(229, 229, 234)
        val on = onColor ?: AppUi.ACCENT
        trackPaint.color = Color.rgb(
            (Color.red(off) + (Color.red(on) - Color.red(off)) * anim).toInt(),
            (Color.green(off) + (Color.green(on) - Color.green(off)) * anim).toInt(),
            (Color.blue(off) + (Color.blue(on) - Color.blue(off)) * anim).toInt()
        )
        canvas.drawRoundRect(rect, h / 2f, h / 2f, trackPaint)
        val cx = pad + knobR + anim * (w - pad * 2 - knobR * 2)
        canvas.drawCircle(cx, top + h / 2f, knobR, knobPaint)
    }
}

// ==================== iOS Page Sheet 页面容器 ====================

class IosSheet private constructor(private val act: Activity) {
    private val dialog = Dialog(act, android.R.style.Theme_Translucent_NoTitleBar)
    private val sheet: LinearLayout
    private val scrim: View
    private val navTitle: TextView
    val body: LinearLayout
    private var closing = false
    private var bottomInset = 0
    var dismissOnBackdrop = true
    var onDismiss: (() -> Unit)? = null
    /** >0 时在平板(sw600dp)上限制最大宽度并水平居中，不拉伸至全屏宽；手机不受影响 */
    var maxWidthDp: Int = 0
    /** 浮层最大高度占屏高比例（默认 0.62，短内容页可设 0.5 左右做到半屏） */
    var maxHeightRatio: Float = 0.62f

    init {
        val c = act
        val root = FrameLayout(c)
        scrim = View(c).apply { setBackgroundColor(0x66000000) }
        root.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        scrim.setOnClickListener { if (dismissOnBackdrop) dismiss() }

        // Clean 底部浮层卡片：不全屏、左右/底 14dp 边距、30dp 圆角、投影（规范 §4）
        sheet = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(AppUi.SHEET_BG); cornerRadius = Ios.dpf(c, 30).toFloat() }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val r = Ios.dpf(c, 30).toFloat()
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            elevation = Ios.dp(c, 16).toFloat()
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM
                leftMargin = Ios.dp(c, 14); rightMargin = Ios.dp(c, 14); bottomMargin = Ios.dp(c, 14)
            }
        }
        root.addView(sheet)

        // 把手
        sheet.addView(View(c).apply {
            layoutParams = LinearLayout.LayoutParams(Ios.dp(c, 40), Ios.dp(c, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = Ios.dp(c, 10)
            }
            background = GradientDrawable().apply { setColor(0x3CFFFFFF); cornerRadius = Ios.dpf(c, 2).toFloat() }
        })

        // 顶部导航条：左关闭按钮 + 居中标题（滚动后淡入）
        val nav = FrameLayout(c).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(c, 40)
            )
        }
        val close = TextView(c).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ios.Type.CAPTION)
            setTextColor(0xFF6D6D72.toInt())
            typeface = Ios.tv(c, "", Ios.Type.CAPTION, weight = 1).typeface
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Ios.FILL)
            }
            layoutParams = FrameLayout.LayoutParams(Ios.dp(c, 30), Ios.dp(c, 30), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                leftMargin = Ios.dp(c, 12)
            }
            isClickable = true
            setOnClickListener { dismiss() }
        }
        nav.addView(close)
        navTitle = Ios.tv(c, "", Ios.Type.BODY, Ios.LABEL, 2).apply {
            gravity = Gravity.CENTER
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        }
        nav.addView(navTitle)
        sheet.addView(nav)

        val scroll = ScrollView(c).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        body = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, Ios.dp(c, 24))
        }
        scroll.addView(body, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        scroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val a = (scrollY / (Ios.dp(c, 28).toFloat().coerceAtLeast(1f))).coerceIn(0f, 1f)
            navTitle.alpha = a
        }
        sheet.addView(scroll)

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

    /** 仅设置滚动时顶部淡入的导航标题（配合自定义主标题使用） */
    fun setNavTitle(t: String): IosSheet {
        navTitle.text = t
        return this
    }

    /** 大标题（Type.TITLE Bold），可带一行副标题说明 */
    fun largeTitle(title: String, subtitle: String? = null): IosSheet {
        val c = act
        navTitle.text = title
        body.addView(Ios.tv(c, title, Ios.Type.TITLE, Ios.LABEL, 2).apply {
            setPadding(Ios.dp(c, Ios.Grid.PAD_X), Ios.dp(c, 8), Ios.dp(c, Ios.Grid.PAD_X), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        if (subtitle != null) {
            body.addView(Ios.tv(c, subtitle, Ios.Type.SUB, Ios.SUBTITLE).apply {
                setPadding(Ios.dp(c, Ios.Grid.PAD_X), Ios.dp(c, 8), Ios.dp(c, Ios.Grid.PAD_X), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
        }
        return this
    }

    /** 分组标题 + 白色卡片；返回卡片，用 Ios.addRow 往里加行 */
    fun section(title: String? = null): LinearLayout {
        val c = act
        if (title != null) {
            body.addView(Ios.tv(c, title, Ios.Type.CAPTION, Ios.SUBTITLE).apply {
                setPadding(Ios.dp(c, Ios.Grid.PAD_X), Ios.dp(c, Ios.Grid.SECTION_GAP), Ios.dp(c, Ios.Grid.PAD_X), Ios.dp(c, 8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
        } else {
            body.addView(View(c).apply {
                layoutParams = LinearLayout.LayoutParams(1, Ios.dp(c, Ios.Grid.SECTION_GAP))
            })
        }
        val card = Ios.card(c)
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = Ios.dp(c, Ios.Grid.PAD_X); rightMargin = Ios.dp(c, Ios.Grid.PAD_X) }
        body.addView(card)
        return card
    }

    fun gap(dp: Int = 16): IosSheet {
        body.addView(View(act).apply {
            layoutParams = LinearLayout.LayoutParams(1, Ios.dp(act, dp))
        })
        return this
    }

    fun footer(text: String): IosSheet {
        body.addView(Ios.tv(act, text, Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            setPadding(Ios.dp(act, Ios.Grid.PAD_X), Ios.dp(act, 8), Ios.dp(act, Ios.Grid.PAD_X), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        return this
    }

    fun add(v: View): IosSheet {
        body.addView(v)
        return this
    }

    fun addTop(dp: Int, v: View): IosSheet {
        body.addView(View(act).apply { layoutParams = LinearLayout.LayoutParams(1, Ios.dp(act, dp)) })
        body.addView(v)
        return this
    }

    fun setBottomInset(px: Int) {
        bottomInset = px
    }

    fun show(): IosSheet {
        // 量内容定高：内容矮时包住内容，超过 maxHeightRatio 屏高则限高内部滚动（不全屏）
        val wm = act.resources.displayMetrics
        val maxH = (wm.heightPixels * maxHeightRatio).toInt()
        val isTablet = act.resources.configuration.smallestScreenWidthDp >= 600
        val constrainWidth = maxWidthDp > 0 && isTablet
        val sheetW = if (constrainWidth) {
            minOf(wm.widthPixels - Ios.dp(act, 28), Ios.dp(act, maxWidthDp))
        } else {
            wm.widthPixels - Ios.dp(act, 28)
        }
        val wSpec = View.MeasureSpec.makeMeasureSpec(sheetW, View.MeasureSpec.EXACTLY)
        body.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val contentH = Ios.dp(act, 72) + body.measuredHeight
        val lp = sheet.layoutParams as FrameLayout.LayoutParams
        lp.width = sheetW
        lp.gravity = Gravity.BOTTOM or if (constrainWidth) Gravity.CENTER_HORIZONTAL else 0
        lp.height = contentH.coerceAtMost(maxH)
        sheet.layoutParams = lp
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        sheet.post {
            val h = sheet.height.toFloat() + Ios.dp(act, 40)
            sheet.translationY = h
            scrim.alpha = 0f
            sheet.animate().translationY(0f).setDuration(360)
                .setInterpolator(Ios.SPRING_SOFT).start()
            scrim.animate().alpha(1f).setDuration(260)
                .setInterpolator(Ios.SPRING).start()
        }
        return this
    }

    /** 内容异步变化后按「量内容定高，最多 maxHeightRatio 屏高」重新调整浮层高度（不改变宽度） */
    fun resizeToContent() {
        if (closing || !dialog.isShowing) return
        val wm = act.resources.displayMetrics
        val maxH = (wm.heightPixels * maxHeightRatio).toInt()
        val lp = sheet.layoutParams as FrameLayout.LayoutParams
        if (lp.width <= 0) return
        val wSpec = View.MeasureSpec.makeMeasureSpec(lp.width, View.MeasureSpec.EXACTLY)
        body.measure(wSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        lp.height = (Ios.dp(act, 72) + body.measuredHeight).coerceAtMost(maxH)
        sheet.layoutParams = lp
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun dismiss() {
        if (closing || !dialog.isShowing) return
        closing = true
        val h = sheet.height.toFloat() + Ios.dp(act, 40)
        sheet.animate().translationY(h).setDuration(260)
            .setInterpolator(Ios.SPRING)
            .withEndAction { try { dialog.dismiss() } catch (_: Exception) {} }.start()
        scrim.animate().alpha(0f).setDuration(200).setInterpolator(Ios.SPRING).start()
    }

    fun dismissNow() {
        closing = true
        try { dialog.dismiss() } catch (_: Exception) {}
    }

    companion object {
        fun create(act: Activity): IosSheet = IosSheet(act)
    }
}

// ==================== iOS Alert ====================

object IosAlert {
    /** 双按钮/单按钮原生弹窗；destructive=true 时主按钮为红色 */
    fun show(
        act: Activity,
        title: String,
        message: String? = null,
        positive: String = "好",
        negative: String? = null,
        destructive: Boolean = false,
        onPositive: (() -> Unit)? = null,
        onNegative: (() -> Unit)? = null
    ) {
        val c = act
        val dlg = Dialog(c, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(c).apply { setBackgroundColor(0x4D000000) }
        root.setOnClickListener { dlg.dismiss() }

        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Ios.CARD)
                cornerRadius = Ios.dpf(c, 16).toFloat()
            }
            clipToOutline = true
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(Ios.dp(c, 272), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        val titleTv = Ios.tv(c, title, Ios.Type.BODY, Ios.LABEL, 2).apply {
            gravity = Gravity.CENTER
            setPadding(Ios.dp(c, 16), Ios.dp(c, 16), Ios.dp(c, 16), if (message == null) Ios.dp(c, 16) else Ios.dp(c, 4))
        }
        card.addView(titleTv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        if (message != null) {
            val msgTv = Ios.tv(c, message, Ios.Type.SUB, Ios.SECONDARY).apply {
                gravity = Gravity.CENTER
                setPadding(Ios.dp(c, 16), 0, Ios.dp(c, 16), Ios.dp(c, 16))
                setLineSpacing(Ios.dpf(c, 2f).toFloat(), 1.12f)
            }
            card.addView(msgTv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        card.addView(View(c).apply {
            setBackgroundColor(Ios.SEP)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, Ios.dpf(c, 0.5f)))
        })

        val btnRow = LinearLayout(c).apply {
            orientation = if (negative != null) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(c, 44))
        }
        fun btn(label: String, color: Int, weight: Int, onClick: (() -> Unit)?): TextView =
            Ios.tv(c, label, Ios.Type.BODY, color, weight).apply {
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { dlg.dismiss(); onClick?.invoke() }
            }
        if (negative != null) {
            btnRow.addView(btn(negative, Ios.BLUE, 0, onNegative), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            btnRow.addView(View(c).apply {
                setBackgroundColor(Ios.SEP)
                layoutParams = LinearLayout.LayoutParams(maxOf(1, Ios.dpf(c, 0.5f)), ViewGroup.LayoutParams.MATCH_PARENT)
            })
            btnRow.addView(btn(positive, if (destructive) Ios.RED else Ios.BLUE, 2, onPositive), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            btnRow.addView(btn(positive, if (destructive) Ios.RED else Ios.BLUE, 2, onPositive), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        card.addView(btnRow)
        root.addView(card)

        dlg.setContentView(root)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dlg.show()
        card.scaleX = 1.08f; card.scaleY = 1.08f; card.alpha = 0f
        card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(260)
            .setInterpolator(Ios.SPRING_SOFT).start()
    }
}

// ==================== iOS Action Sheet ====================

object IosActionSheet {
    class Action(val label: String, val destructive: Boolean = false, val onClick: () -> Unit)

    fun show(
        act: Activity,
        title: String? = null,
        message: String? = null,
        actions: List<Action>,
        cancelLabel: String = "取消"
    ) {
        val c = act
        val dlg = Dialog(c, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(c).apply { setBackgroundColor(0x59000000) }
        root.setOnClickListener { dlg.dismiss() }

        val wrap = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
            ).apply {
                leftMargin = Ios.dp(c, 8); rightMargin = Ios.dp(c, 8); bottomMargin = Ios.dp(c, 10)
            }
            isClickable = true
        }

        if (title != null || message != null) {
            val head = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(Ios.dp(c, 16), Ios.dp(c, 16), Ios.dp(c, 16), Ios.dp(c, 16))
                background = GradientDrawable().apply {
                    setColor(Ios.CARD)
                    cornerRadius = Ios.dpf(c, 16).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = Ios.dp(c, 8) }
            }
            if (title != null) head.addView(Ios.tv(c, title, Ios.Type.CAPTION, Ios.SUBTITLE, 1).apply { gravity = Gravity.CENTER })
            if (message != null) head.addView(Ios.tv(c, message, Ios.Type.CAPTION, Ios.SUBTITLE).apply {
                gravity = Gravity.CENTER
                setPadding(0, Ios.dp(c, 4), 0, 0)
            })
            wrap.addView(head)
        }

        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Ios.CARD)
                cornerRadius = Ios.dpf(c, 16).toFloat()
            }
            clipToOutline = true
        }
        actions.forEachIndexed { i, a ->
            if (i > 0) card.addView(View(c).apply {
                setBackgroundColor(Ios.SEP)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, Ios.dpf(c, 0.5f)))
            })
            card.addView(Ios.tv(c, a.label, Ios.Type.TITLE, if (a.destructive) Ios.RED else Ios.BLUE).apply {
                gravity = Gravity.CENTER
                minimumHeight = Ios.dp(c, 56)
                isClickable = true
                IosUi.ripple(c)?.let { foreground = it }
                setOnClickListener { dlg.dismiss(); a.onClick() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(c, 56)))
        }
        wrap.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val cancel = TextView(c).apply {
            text = cancelLabel
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ios.Type.TITLE)
            setTextColor(Ios.BLUE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            background = GradientDrawable().apply {
                setColor(Ios.CARD)
                cornerRadius = Ios.dpf(c, 16).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ios.dp(c, 56)
            ).apply { topMargin = Ios.dp(c, 8) }
            isClickable = true
            IosUi.ripple(c)?.let { foreground = it }
            setOnClickListener { dlg.dismiss() }
        }
        wrap.addView(cancel)
        root.addView(wrap)

        dlg.setContentView(root)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dlg.show()
        wrap.translationY = Ios.dp(c, 60).toFloat()
        wrap.alpha = 0f
        wrap.animate().translationY(0f).alpha(1f).setDuration(300).setInterpolator(Ios.SPRING_SOFT).start()
    }
}

// ==================== iOS 选择列表（带 ✓ 勾选） ====================

object IosPicker {
    fun show(
        act: Activity,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        footer: String? = null,
        onSelect: (Int) -> Unit
    ) {
        val sheet = IosSheet.create(act)
        sheet.largeTitle(title)
        val card = sheet.section()
        options.forEachIndexed { i, label ->
            val row = Ios.row(
                act, label,
                trailing = if (i == selectedIndex) Ios.tv(act, "✓", Ios.Type.BODY, Ios.BLUE, 2) else null,
                onClick = {
                    sheet.dismiss()
                    onSelect(i)
                }
            )
            Ios.addRow(card, row)
        }
        if (footer != null) sheet.footer(footer)
        sheet.show()
    }
}
