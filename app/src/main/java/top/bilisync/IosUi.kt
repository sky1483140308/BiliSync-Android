package top.bilisync.clean

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * iOS 原生风格（Inset Grouped / Human Interface Guidelines）UI 组件库。
 * 采用系统分组灰底 + 白色圆角卡片 + 0.5px 内缩分隔线 + 系统蓝强调色 + SF 风格线性图标。
 */
object IosUi {
    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
    fun px(c: Context, v: Int) = dp(c, v).toFloat()

    // 双主题 token：默认暗色（Clean 规范），applyLight/applyDark 由 AppUi.applyTheme 调度
    var BG = 0xFF0E0E10.toInt()
    var CARD = 0xFF17171A.toInt()
    var LABEL = 0xFFF2F2F5.toInt()
    var SECONDARY = 0xFFADADB5.toInt()
    var TERTIARY = 0xFF8A8A93.toInt()
    var SEPARATOR = 0x22FFFFFF
    var BLUE = 0xFFB9B9C0.toInt()              // 链接/强调（暗）
    var GREEN = 0xFF34C759.toInt()
    var RED = 0xFFFF453A.toInt()
    var ORANGE = 0xFFFF9500.toInt()
    var PINK = 0xFF828282.toInt()              // 强调色统一 #828282
    var FILL = 0xFF1B1B1E.toInt()              // 输入框填充
    var TINT_BG = 0xFF2E2E34.toInt()           // tinted 按钮（暗）

    /** 浅色模式：恢复 iOS 原生浅色组 */
    fun applyLight() {
        BG = 0xFFF2F2F7.toInt(); CARD = 0xFFFFFFFF.toInt(); LABEL = 0xFF000000.toInt()
        SECONDARY = 0xFF8E8E93.toInt(); TERTIARY = 0xFFC7C7CC.toInt(); SEPARATOR = 0xFFC6C6C8.toInt()
        BLUE = 0xFF007AFF.toInt(); GREEN = 0xFF34C759.toInt(); RED = 0xFFFF3B30.toInt()
        ORANGE = 0xFFFF9500.toInt(); PINK = 0xFF828282.toInt(); FILL = 0xFFEFEFF4.toInt()
        TINT_BG = 0xFFE5F1FF.toInt()
    }

    /** 深色模式 */
    fun applyDark() {
        BG = 0xFF0E0E10.toInt(); CARD = 0xFF17171A.toInt(); LABEL = 0xFFF2F2F5.toInt()
        SECONDARY = 0xFFADADB5.toInt(); TERTIARY = 0xFF8A8A93.toInt(); SEPARATOR = 0x22FFFFFF
        BLUE = 0xFFB9B9C0.toInt(); GREEN = 0xFF34C759.toInt(); RED = 0xFFFF453A.toInt()
        ORANGE = 0xFFFF9500.toInt(); PINK = 0xFF828282.toInt(); FILL = 0xFF1B1B1E.toInt()
        TINT_BG = 0xFF2E2E34.toInt()
    }
    fun ripple(c: Context): Drawable? {
        val tv = TypedValue()
        return if (c.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true))
            c.getDrawable(tv.resourceId) else null
    }

    fun bold(): Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    fun semibold(): Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    /** 白色圆角分组卡片 */
    fun card(c: Context, pad: Int = 0): LinearLayout {
        return LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(CARD)
                cornerRadius = px(c, 12)
                setStroke(dp(c, 1), Color.argb(18, 0, 0, 0))
            }
            elevation = px(c, 1)
            setPadding(dp(c, pad), dp(c, pad), dp(c, pad), dp(c, pad))
        }
    }

    /** 分组标题（大写小字，iOS 风格） */
    fun sectionHeader(c: Context, text: String): TextView = TextView(c).apply {
        this.text = text.uppercase()
        textSize = 12f
        setTextColor(SECONDARY)
        typeface = semibold()
        setPadding(dp(c, 16), dp(c, 18), dp(c, 16), dp(c, 7))
    }

    /** 分组脚注 */
    fun sectionFooter(c: Context, text: String): TextView = TextView(c).apply {
        this.text = text
        textSize = 12f
        setTextColor(SECONDARY)
        setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 4))
    }

    /** 表格行：左侧图标 + 标题 + 右侧描述/控件，底部 0.5px 内缩分隔线 */
    fun row(
        c: Context,
        icon: Drawable? = null,
        iconTint: Int = BLUE,
        title: String? = null,
        subtitle: String? = null,
        trailing: View? = null,
        chevron: Boolean = false,
        divider: Boolean = true,
        clickable: Boolean = false
    ): LinearLayout {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(c, 46)
            setPadding(dp(c, 14), dp(c, 10), dp(c, 12), dp(c, 10))
            if (clickable) {
                isClickable = true
                ripple(c)?.let { foreground = it }
            }
        }
        if (icon != null) {
            row.addView(ImageView(c).apply {
                setImageDrawable(icon)
                setColorFilter(iconTint)
                layoutParams = LinearLayout.LayoutParams(dp(c, 22), dp(c, 22)).apply {
                    rightMargin = dp(c, 12)
                }
            })
        }
        if (title != null) {
            row.addView(LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(c).apply {
                    this.text = title
                    textSize = 15f
                    setTextColor(LABEL)
                })
                if (subtitle != null) addView(TextView(c).apply {
                    this.text = subtitle
                    textSize = 12f
                    setTextColor(SECONDARY)
                    setPadding(0, dp(c, 2), 0, 0)
                })
            })
        } else {
            row.addView(View(c).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
        }
        if (trailing != null) {
            row.addView(trailing)
        }
        if (chevron) {
            row.addView(TextView(c).apply {
                text = "›"
                textSize = 24f
                setTextColor(TERTIARY)
                setPadding(dp(c, 6), 0, 0, 0)
            })
        }
        if (divider) {
            row.addView(View(c).apply {
                background = GradientDrawable().apply { setColor(SEPARATOR) }
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(c, 1)).apply {
                    leftMargin = dp(c, 14)
                }
            })
        }
        return row
    }

    /** iOS 输入框行（无边框，浅灰底） */
    fun textField(c: Context, hint: String, iconKind: String? = null): EditText {
        return EditText(c).apply {
            this.hint = hint
            setHintTextColor(TERTIARY)
            setTextColor(LABEL)
            textSize = 15f
            isSingleLine = true
            background = GradientDrawable().apply {
                setColor(FILL)
                cornerRadius = px(c, 10)
            }
            setPadding(dp(c, 12), dp(c, 11), dp(c, 12), dp(c, 11))
            if (iconKind != null) {
                compoundDrawablePadding = dp(c, 10)
                setCompoundDrawablesWithIntrinsicBounds(icon(c, iconKind, SECONDARY, 18), null, null, null)
            }
        }
    }

    /** iOS 填充按钮（圆角 12，系统蓝 / 品牌粉） */
    fun button(c: Context, text: String, style: ButtonStyle = ButtonStyle.PRIMARY): TextView {
        return TextView(c).apply {
            this.text = text
            gravity = Gravity.CENTER
            textSize = 16f
            typeface = semibold()
            setPadding(dp(c, 14), dp(c, 13), dp(c, 14), dp(c, 13))
            background = GradientDrawable().apply {
                cornerRadius = px(c, 12)
                when (style) {
                    ButtonStyle.PRIMARY -> setColor(BLUE)
                    ButtonStyle.PINK -> setColor(PINK)
                    ButtonStyle.TINTED -> setColor(TINT_BG)
                    ButtonStyle.PLAIN -> {
                        setColor(CARD)
                        setStroke(dp(c, 1), SEPARATOR)
                    }
                }
            }
            setTextColor(when (style) {
                ButtonStyle.PRIMARY, ButtonStyle.PINK -> Color.WHITE
                ButtonStyle.TINTED -> BLUE
                ButtonStyle.PLAIN -> BLUE
            })
            ripple(c)?.let { foreground = it }
            isClickable = true
        }
    }

    enum class ButtonStyle { PRIMARY, PINK, TINTED, PLAIN }

    /** iOS UISegmentedControl */
    class SegmentedControl(c: Context, items: List<Pair<Int, String>>) : LinearLayout(c) {
        private val segments = mutableListOf<TextView>()
        var selectedIndex = 0
            private set
        var onSelect: ((Int, Int) -> Unit)? = null

        init {
            orientation = HORIZONTAL
            background = GradientDrawable().apply {
                setColor(FILL)
                cornerRadius = px(c, 9)
            }
            setPadding(dp(c, 2), dp(c, 2), dp(c, 2), dp(c, 2))
            items.forEachIndexed { idx, (_, label) ->
                val tv = TextView(c).apply {
                    this.text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(c, 4), dp(c, 8), dp(c, 4), dp(c, 8))
                    layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
                    isClickable = true
                    setOnClickListener { select(idx) }
                }
                segments.add(tv)
                addView(tv)
            }
            select(0)
        }

        fun select(idx: Int) {
            selectedIndex = idx
            segments.forEachIndexed { i, tv ->
                tv.background = if (i == idx) GradientDrawable().apply {
                    setColor(CARD)
                    cornerRadius = px(context, 7)
                    setStroke(dp(context, 1), Color.argb(20, 0, 0, 0))
                } else null
                tv.setTextColor(if (i == idx) LABEL else SECONDARY)
                tv.typeface = if (i == idx) semibold() else Typeface.DEFAULT
                tv.elevation = if (i == idx) px(context, 2) else 0f
            }
            onSelect?.invoke(idx, idx)
        }
    }

    /** iOS 风格系统进度条：4dp 轨道垂直居中，22dp 圆点严格包住轨道中心线 */
    fun seekBar(c: Context): SeekBar {
        val barH = dp(c, 4)
        val thumbH = dp(c, 22)
        val inset = ((thumbH - barH) / 2).coerceAtLeast(0)
        // 轨道图层做成与圆点等高，真正画线的 4dp 用 InsetDrawable 上下等距居中；
        // 这样 AbsSeekBar 把圆点中心对齐到 progressDrawable 中心时，圆点正好包住轨道线，不再偏上
        val track = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
            cornerRadius = px(c, 2)
            setColor(SEPARATOR)
            setSize(0, barH)
        }, 0, inset, 0, inset)
        val progInset = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
            cornerRadius = px(c, 2)
            setColor(BLUE)
            setSize(0, barH)
        }, 0, inset, 0, inset)
        val clip = android.graphics.drawable.ClipDrawable(progInset, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)
        val layers = android.graphics.drawable.LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        val thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(thumbH, thumbH)
            setColor(Color.WHITE)
            setStroke(dp(c, 1), Color.argb(40, 0, 0, 0))
        }
        return SeekBar(c).apply {
            progressDrawable = layers
            this.thumb = thumb
            max = 1000
            splitTrack = false
            // 上下内边距归零、背景透明、固定最小高度为圆点直径，确保圆点落在轨道中心线上
            setPadding(0, 0, 0, 0)
            background = null
            minimumHeight = thumbH
        }
    }

    /** SF Symbols 风格线性矢量图标 */
    class SfIcon(private val kind: String, color: Int, private val size: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = size * 0.075f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            setColor(color)
        }
        private val path = Path()
        override fun getIntrinsicWidth() = size.toInt()
        override fun getIntrinsicHeight() = size.toInt()
        override fun draw(canvas: Canvas) {
            val x = bounds.left.toFloat(); val y = bounds.top.toFloat()
            val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
            path.reset()
            when (kind) {
                "link" -> {
                    path.moveTo(x + w*0.42f, y + h*0.58f)
                    path.lineTo(x + w*0.33f, y + h*0.67f)
                    path.quadTo(x + w*0.18f, y + h*0.82f, x + w*0.28f, y + h*0.86f)
                    path.quadTo(x + w*0.38f, y + h*0.90f, x + w*0.52f, y + h*0.76f)
                    path.lineTo(x + w*0.62f, y + h*0.66f)
                    canvas.drawPath(path, paint)
                    path.reset()
                    path.moveTo(x + w*0.58f, y + h*0.42f)
                    path.lineTo(x + w*0.67f, y + h*0.33f)
                    path.quadTo(x + w*0.82f, y + h*0.18f, x + w*0.72f, y + h*0.14f)
                    path.quadTo(x + w*0.62f, y + h*0.10f, x + w*0.48f, y + h*0.24f)
                    path.lineTo(x + w*0.38f, y + h*0.34f)
                    canvas.drawPath(path, paint)
                }
                "person" -> {
                    canvas.drawCircle(x + w*0.5f, y + h*0.32f, w*0.17f, paint)
                    path.moveTo(x + w*0.18f, y + h*0.86f)
                    path.quadTo(x + w*0.5f, y + h*0.56f, x + w*0.82f, y + h*0.86f)
                    canvas.drawPath(path, paint)
                }
                "room" -> {
                    path.moveTo(x + w*0.14f, y + h*0.46f)
                    path.lineTo(x + w*0.5f, y + h*0.16f)
                    path.lineTo(x + w*0.86f, y + h*0.46f)
                    path.lineTo(x + w*0.86f, y + h*0.86f)
                    path.lineTo(x + w*0.14f, y + h*0.86f)
                    path.close()
                    canvas.drawPath(path, paint)
                    canvas.drawRect(x + w*0.42f, y + h*0.62f, x + w*0.58f, y + h*0.86f, paint)
                }
                "users" -> {
                    canvas.drawCircle(x + w*0.36f, y + h*0.34f, w*0.14f, paint)
                    path.moveTo(x + w*0.12f, y + h*0.84f)
                    path.quadTo(x + w*0.36f, y + h*0.55f, x + w*0.60f, y + h*0.84f)
                    canvas.drawPath(path, paint)
                    path.reset()
                    path.moveTo(x + w*0.60f, y + h*0.20f)
                    path.quadTo(x + w*0.84f, y + h*0.22f, x + w*0.84f, y + h*0.42f)
                    canvas.drawPath(path, paint)
                    path.moveTo(x + w*0.66f, y + h*0.58f)
                    path.quadTo(x + w*0.90f, y + h*0.62f, x + w*0.92f, y + h*0.84f)
                    canvas.drawPath(path, paint)
                }
                "share" -> {
                    canvas.drawCircle(x + w*0.72f, y + h*0.24f, w*0.12f, paint)
                    canvas.drawCircle(x + w*0.28f, y + h*0.50f, w*0.12f, paint)
                    canvas.drawCircle(x + w*0.72f, y + h*0.76f, w*0.12f, paint)
                    path.moveTo(x + w*0.38f, y + h*0.44f); path.lineTo(x + w*0.62f, y + h*0.30f)
                    path.moveTo(x + w*0.38f, y + h*0.56f); path.lineTo(x + w*0.62f, y + h*0.70f)
                    canvas.drawPath(path, paint)
                }
                "chat" -> {
                    canvas.drawRoundRect(
                        RectF(x + w*0.12f, y + h*0.16f, x + w*0.88f, y + h*0.72f),
                        w*0.18f, w*0.18f, paint)
                    path.moveTo(x + w*0.30f, y + h*0.72f)
                    path.lineTo(x + w*0.22f, y + h*0.88f)
                    path.lineTo(x + w*0.44f, y + h*0.72f)
                    canvas.drawPath(path, paint)
                }
                "fullscreen" -> {
                    path.moveTo(x + w*0.14f, y + h*0.36f); path.lineTo(x + w*0.14f, y + h*0.14f); path.lineTo(x + w*0.36f, y + h*0.14f)
                    path.moveTo(x + w*0.64f, y + h*0.14f); path.lineTo(x + w*0.86f, y + h*0.14f); path.lineTo(x + w*0.86f, y + h*0.36f)
                    path.moveTo(x + w*0.86f, y + h*0.64f); path.lineTo(x + w*0.86f, y + h*0.86f); path.lineTo(x + w*0.64f, y + h*0.86f)
                    path.moveTo(x + w*0.36f, y + h*0.86f); path.lineTo(x + w*0.14f, y + h*0.86f); path.lineTo(x + w*0.14f, y + h*0.64f)
                    canvas.drawPath(path, paint)
                }
                "slider" -> {
                    canvas.drawLine(x + w*0.12f, y + h*0.30f, x + w*0.88f, y + h*0.30f, paint)
                    canvas.drawLine(x + w*0.12f, y + h*0.70f, x + w*0.88f, y + h*0.70f, paint)
                    canvas.drawCircle(x + w*0.62f, y + h*0.30f, w*0.10f, paint)
                    canvas.drawCircle(x + w*0.38f, y + h*0.70f, w*0.10f, paint)
                }
                "qr" -> {
                    canvas.drawRect(RectF(x+w*0.15f,y+h*0.15f,x+w*0.42f,y+h*0.42f), paint)
                    canvas.drawRect(RectF(x+w*0.58f,y+h*0.15f,x+w*0.85f,y+h*0.42f), paint)
                    canvas.drawRect(RectF(x+w*0.15f,y+h*0.58f,x+w*0.42f,y+h*0.85f), paint)
                    canvas.drawLine(x+w*0.58f,y+h*0.58f,x+w*0.70f,y+h*0.58f,paint)
                    canvas.drawLine(x+w*0.58f,y+h*0.70f,x+w*0.70f,y+h*0.70f,paint)
                    canvas.drawLine(x+w*0.78f,y+h*0.58f,x+w*0.85f,y+h*0.58f,paint)
                    canvas.drawLine(x+w*0.78f,y+h*0.85f,x+w*0.85f,y+h*0.85f,paint)
                    canvas.drawLine(x+w*0.58f,y+h*0.85f,x+w*0.70f,y+h*0.85f,paint)
                }
            }
        }
        override fun setAlpha(a: Int) { paint.alpha = a }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun icon(c: Context, kind: String, color: Int = SECONDARY, sizeDp: Int = 20): Drawable =
        SfIcon(kind, color, px(c, sizeDp))

    /** iOS 风格弹窗容器 */
    fun alert(c: Context, title: String, message: String? = null): AlertDialog.Builder =
        AlertDialog.Builder(c, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setMessage(message)
}

// 简化 MATCH_PARENT 引用
private val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
