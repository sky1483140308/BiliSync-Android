package top.bilisync.clean

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar

/** 播放页（深色）专用小部件：白色线性图标、渐变遮罩、白色进度条 */
object PlayerUi {
    fun icon(c: Context, kind: String, color: Int = Color.WHITE, sizeDp: Int = 22): Drawable =
        PlayerIcon(kind, color, IosUi.px(c, sizeDp))

    fun iconButton(c: Context, kind: String, boxDp: Int = 44, iconDp: Int = 22, color: Int = Color.WHITE): PlayerIconView =
        PlayerIconView(c, kind, color, iconDp, boxDp)

    /** CapyPlayer 风格：白色实心圆 + 深色线性图标 */
    fun circleButton(
        c: Context, kind: String, iconDp: Int = 20, boxDp: Int = 42,
        iconColor: Int = 0xFF1C1C1E.toInt(), bgColor: Int = Color.WHITE
    ): PlayerIconView = PlayerIconView(c, kind, iconColor, iconDp, boxDp, bgColor)

    /** 与 circleButton 配套的圆形白底（给 TextView 类按钮用，如画质 / 倍速 / 字幕） */
    fun circleBg(c: Context, bg: Int = Color.WHITE, sizeDp: Int = 42): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bg)
            setSize(IosUi.dp(c, sizeDp), IosUi.dp(c, sizeDp))
        }

    fun gradient(top: Int, bottom: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom))

    fun speedText(s: Float): String =
        if (s == s.toInt().toFloat()) String.format("%.1f", s) else s.toString()

    /** 白色细轨道进度条（黑底播放页用） */
    fun seekBar(c: Context): SeekBar {
        val barH = IosUi.dp(c, 3)
        val thumbH = IosUi.dp(c, 14)
        val inset = ((thumbH - barH) / 2).coerceAtLeast(0)
        // 轨道图层做成和圆点一样高（14dp）、真正画线的部分用 inset 垂直居中，
        // 这样 SeekBar 计算对齐时圆点中心正好落在 3dp 的轨道线上，不再掉在下面
        val track = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
            cornerRadius = IosUi.px(c, 2)
            setColor(0x59FFFFFF)
            setSize(0, barH)
        }, 0, inset, 0, inset)
        val progInset = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
            cornerRadius = IosUi.px(c, 2)
            setColor(Color.WHITE)
            setSize(0, barH)
        }, 0, inset, 0, inset)
        val clip = ClipDrawable(progInset, Gravity.START, ClipDrawable.HORIZONTAL)
        val layers = LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
        val thumb = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(thumbH, thumbH)
            setColor(Color.WHITE)
        }
        return SeekBar(c).apply {
            progressDrawable = layers
            this.thumb = thumb
            max = 1000
            splitTrack = false
            minimumHeight = thumbH
        }
    }
}

/** 纯 Canvas 绘制的播放器矢量图标（白色线性 / 填充混用，任何分辨率清晰） */
class PlayerIcon(private val kind: String, private val iconColor: Int, private val iconSize: Float) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = iconSize * 0.085f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = iconColor
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = iconColor
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val path = Path()
    private val rect = RectF()

    override fun getIntrinsicWidth(): Int = iconSize.toInt()
    override fun getIntrinsicHeight(): Int = iconSize.toInt()

    override fun draw(c: Canvas) {
        val x = bounds.left.toFloat()
        val y = bounds.top.toFloat()
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        fun px(u: Float) = x + w * u
        fun py(u: Float) = y + h * u
        when (kind) {
            "back" -> {
                path.reset()
                path.moveTo(px(0.62f), py(0.20f))
                path.lineTo(px(0.34f), py(0.50f))
                path.lineTo(px(0.62f), py(0.80f))
                c.drawPath(path, stroke)
            }
            "close" -> {
                c.drawLine(px(0.24f), py(0.24f), px(0.76f), py(0.76f), stroke)
                c.drawLine(px(0.76f), py(0.24f), px(0.24f), py(0.76f), stroke)
            }
            "play" -> {
                path.reset()
                path.moveTo(px(0.32f), py(0.20f))
                path.lineTo(px(0.32f), py(0.80f))
                path.lineTo(px(0.80f), py(0.50f))
                path.close()
                c.drawPath(path, fill)
            }
            "pause" -> {
                val r = w * 0.035f
                rect.set(px(0.28f), py(0.22f), px(0.42f), py(0.78f))
                c.drawRoundRect(rect, r, r, fill)
                rect.set(px(0.58f), py(0.22f), px(0.72f), py(0.78f))
                c.drawRoundRect(rect, r, r, fill)
            }
            "back10" -> {
                arcArrow(c, px(0.5f), py(0.5f), w * 0.34f, -60f, -270f)
                drawCenteredText(c, "10", px(0.5f), py(0.5f), w * 0.30f)
            }
            "fwd10" -> {
                arcArrow(c, px(0.5f), py(0.5f), w * 0.34f, 240f, 270f)
                drawCenteredText(c, "10", px(0.5f), py(0.5f), w * 0.30f)
            }
            "prev" -> {
                rect.set(px(0.22f), py(0.24f), px(0.30f), py(0.76f))
                c.drawRect(rect, fill)
                path.reset()
                path.moveTo(px(0.76f), py(0.22f))
                path.lineTo(px(0.76f), py(0.78f))
                path.lineTo(px(0.38f), py(0.50f))
                path.close()
                c.drawPath(path, fill)
            }
            "next" -> {
                rect.set(px(0.70f), py(0.24f), px(0.78f), py(0.76f))
                c.drawRect(rect, fill)
                path.reset()
                path.moveTo(px(0.24f), py(0.22f))
                path.lineTo(px(0.24f), py(0.78f))
                path.lineTo(px(0.62f), py(0.50f))
                path.close()
                c.drawPath(path, fill)
            }
            "danmaku" -> {
                rect.set(px(0.12f), py(0.16f), px(0.88f), py(0.68f))
                c.drawRoundRect(rect, w * 0.16f, w * 0.16f, stroke)
                path.reset()
                path.moveTo(px(0.30f), py(0.68f))
                path.lineTo(px(0.24f), py(0.86f))
                path.lineTo(px(0.48f), py(0.68f))
                path.close()
                c.drawPath(path, stroke)
                c.drawLine(px(0.30f), py(0.34f), px(0.70f), py(0.34f), stroke)
                c.drawLine(px(0.30f), py(0.49f), px(0.56f), py(0.49f), stroke)
            }
            "comment" -> {
                // 评论按钮：空心气泡 + 三个点
                rect.set(px(0.12f), py(0.16f), px(0.88f), py(0.68f))
                c.drawRoundRect(rect, w * 0.18f, w * 0.18f, stroke)
                path.reset()
                path.moveTo(px(0.30f), py(0.68f))
                path.lineTo(px(0.24f), py(0.86f))
                path.lineTo(px(0.48f), py(0.68f))
                path.close()
                c.drawPath(path, stroke)
                c.drawCircle(px(0.36f), py(0.42f), w * 0.045f, fill)
                c.drawCircle(px(0.50f), py(0.42f), w * 0.045f, fill)
                c.drawCircle(px(0.64f), py(0.42f), w * 0.045f, fill)
            }
            "swap" -> {
                // 更换视频：上下两条反向折返箭头（ↄ⇆）
                path.reset()
                path.moveTo(px(0.14f), py(0.36f)); path.lineTo(px(0.84f), py(0.36f))
                path.moveTo(px(0.66f), py(0.19f)); path.lineTo(px(0.85f), py(0.36f)); path.lineTo(px(0.66f), py(0.53f))
                path.moveTo(px(0.86f), py(0.64f)); path.lineTo(px(0.16f), py(0.64f))
                path.moveTo(px(0.34f), py(0.47f)); path.lineTo(px(0.15f), py(0.64f)); path.lineTo(px(0.34f), py(0.81f))
                c.drawPath(path, stroke)
            }
            "lock" -> {
                rect.set(px(0.24f), py(0.46f), px(0.76f), py(0.84f))
                c.drawRoundRect(rect, w * 0.07f, w * 0.07f, stroke)
                rect.set(px(0.33f), py(0.22f), px(0.67f), py(0.56f))
                c.drawArc(rect, 180f, 180f, false, stroke)
                c.drawLine(px(0.33f), py(0.42f), px(0.33f), py(0.46f), stroke)
                c.drawLine(px(0.67f), py(0.42f), px(0.67f), py(0.46f), stroke)
            }
            "gear" -> {
                c.drawCircle(px(0.5f), py(0.5f), w * 0.19f, stroke)
                for (i in 0 until 8) {
                    val a = Math.toRadians((i * 45).toDouble())
                    val ca = Math.cos(a).toFloat()
                    val sa = Math.sin(a).toFloat()
                    c.drawLine(
                        px(0.5f) + ca * w * 0.28f, py(0.5f) + sa * w * 0.28f,
                        px(0.5f) + ca * w * 0.40f, py(0.5f) + sa * w * 0.40f,
                        stroke
                    )
                }
            }
            "users" -> {
                // 房间观众：一大一小两个头像剪影
                c.drawCircle(px(0.36f), py(0.34f), w * 0.135f, fill)
                rect.set(px(0.12f), py(0.56f), px(0.60f), py(0.94f))
                c.drawRoundRect(rect, w * 0.22f, w * 0.22f, fill)
                c.drawCircle(px(0.68f), py(0.40f), w * 0.105f, fill)
                rect.set(px(0.52f), py(0.60f), px(0.90f), py(0.92f))
                c.drawRoundRect(rect, w * 0.18f, w * 0.18f, fill)
            }
            "pip" -> {
                rect.set(px(0.10f), py(0.16f), px(0.90f), py(0.84f))
                c.drawRoundRect(rect, w * 0.14f, w * 0.14f, stroke)
                rect.set(px(0.52f), py(0.50f), px(0.80f), py(0.72f))
                c.drawRoundRect(rect, w * 0.07f, w * 0.07f, fill)
            }
            "fullscreen" -> {
                path.reset()
                path.moveTo(px(0.16f), py(0.36f)); path.lineTo(px(0.16f), py(0.16f)); path.lineTo(px(0.36f), py(0.16f))
                path.moveTo(px(0.64f), py(0.16f)); path.lineTo(px(0.84f), py(0.16f)); path.lineTo(px(0.84f), py(0.36f))
                path.moveTo(px(0.84f), py(0.64f)); path.lineTo(px(0.84f), py(0.84f)); path.lineTo(px(0.64f), py(0.84f))
                path.moveTo(px(0.36f), py(0.84f)); path.lineTo(px(0.16f), py(0.84f)); path.lineTo(px(0.16f), py(0.64f))
                c.drawPath(path, stroke)
            }
            "exitfullscreen" -> {
                path.reset()
                path.moveTo(px(0.36f), py(0.16f)); path.lineTo(px(0.36f), py(0.36f)); path.lineTo(px(0.16f), py(0.36f))
                path.moveTo(px(0.84f), py(0.36f)); path.lineTo(px(0.64f), py(0.36f)); path.lineTo(px(0.64f), py(0.16f))
                path.moveTo(px(0.64f), py(0.84f)); path.lineTo(px(0.64f), py(0.64f)); path.lineTo(px(0.84f), py(0.64f))
                path.moveTo(px(0.16f), py(0.64f)); path.lineTo(px(0.36f), py(0.64f)); path.lineTo(px(0.36f), py(0.84f))
                c.drawPath(path, stroke)
            }
        }
    }

    /** 圆弧 + 末端箭头（用于 10 秒快退/快进） */
    private fun arcArrow(c: Canvas, cx: Float, cy: Float, r: Float, start: Float, sweep: Float) {
        rect.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(rect, start, sweep, false, stroke)
        val endRad = Math.toRadians((start + sweep).toDouble())
        val ex = cx + r * Math.cos(endRad).toFloat()
        val ey = cy + r * Math.sin(endRad).toFloat()
        val dirRad = if (sweep >= 0) Math.toRadians((start + sweep + 90.0).toDouble())
        else Math.toRadians((start + sweep - 90.0).toDouble())
        val dx = Math.cos(dirRad).toFloat()
        val dy = Math.sin(dirRad).toFloat()
        val s = r * 0.46f
        val nx = -dy
        val ny = dx
        path.reset()
        path.moveTo(ex + dx * s, ey + dy * s)
        path.lineTo(ex + nx * s * 0.7f, ey + ny * s * 0.7f)
        path.lineTo(ex - nx * s * 0.7f, ey - ny * s * 0.7f)
        path.close()
        c.drawPath(path, fill)
    }

    private fun drawCenteredText(c: Canvas, text: String, cx: Float, cy: Float, size: Float) {
        textPaint.textSize = size
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        c.drawText(text, cx, baseline, textPaint)
    }

    override fun setAlpha(a: Int) {
        stroke.alpha = a; fill.alpha = a; textPaint.alpha = a
    }

    override fun setColorFilter(cf: ColorFilter?) {
        stroke.colorFilter = cf; fill.colorFilter = cf; textPaint.colorFilter = cf
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** kind -> Material Symbols Rounded 矢量资源（Google 官方，Apache 2.0） */
fun iconRes(kind: String): Int = when (kind) {
    "back" -> R.drawable.ms_arrow_back
    "close" -> R.drawable.ms_close
    "play" -> R.drawable.ms_play
    "pause" -> R.drawable.ms_pause
    "back10" -> R.drawable.ms_back10
    "fwd10" -> R.drawable.ms_fwd10
    "prev" -> R.drawable.ms_prev
    "next" -> R.drawable.ms_next
    "danmaku" -> R.drawable.ms_subtitles
    "subtitles" -> R.drawable.ms_subtitles
    "comment" -> R.drawable.ms_comment
    "swap" -> R.drawable.ms_swap
    "lock" -> R.drawable.ms_lock
    "unlock" -> R.drawable.ms_lock_open
    "gear" -> R.drawable.ms_settings
    "settings" -> R.drawable.ms_settings
    "users" -> R.drawable.ms_users
    "pip" -> R.drawable.ms_pip
    "fullscreen" -> R.drawable.ms_fullscreen
    "exitfullscreen" -> R.drawable.ms_fullscreen_exit
    "speed" -> R.drawable.ms_speed
    "sync" -> R.drawable.ms_sync
    "bolt" -> R.drawable.ms_bolt
    else -> R.drawable.ms_play
}

/**
 * 播放页图标按钮：加载 Material Symbols Rounded 矢量资源并着色，
 * 支持运行时切换图标与颜色（播放/暂停、锁/解锁），可选白色实心圆背景。
 */
class PlayerIconView(
    c: Context,
    kind: String,
    color: Int = Color.WHITE,
    iconDp: Int = 22,
    boxDp: Int = 44,
    private val bgColor: Int = 0
) : android.view.View(c) {
    private var curKind = kind
    private var curColor = color
    private var curIconDp = iconDp
    private val curBoxDp = boxDp
    private var cached: Drawable? = null
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        if (bgColor != 0) this.color = bgColor
    }

    init {
        isClickable = true
        setWillNotDraw(false)
        IosUi.ripple(c)?.let { foreground = it }
        layoutParams = LinearLayout.LayoutParams(IosUi.dp(c, boxDp), IosUi.dp(c, boxDp))
        refreshDrawable()
    }

    private fun refreshDrawable() {
        cached = context.getDrawable(iconRes(curKind))?.mutate()?.apply {
            setColorFilter(curColor, android.graphics.PorterDuff.Mode.SRC_IN)
        }
    }

    fun updateIcon(kind: String, color: Int = curColor) {
        curKind = kind
        curColor = color
        refreshDrawable()
        invalidate()
    }

    fun updateColor(color: Int) {
        if (curColor == color) return
        curColor = color
        refreshDrawable()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        if (bgColor != 0) {
            val r = minOf(width, height) / 2f - IosUi.px(context, 3)
            canvas.drawCircle(cx, cy, r, bgPaint)
        }
        val size = IosUi.px(context, curIconDp)
        val d = cached ?: return
        d.setBounds(
            (cx - size / 2f).toInt(), (cy - size / 2f).toInt(),
            (cx + size / 2f).toInt(), (cy + size / 2f).toInt()
        )
        d.draw(canvas)
    }
}
