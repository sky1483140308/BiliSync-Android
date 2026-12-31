package top.bilisync.clean

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * SyncWe 深色设计系统（首页 / 片源 / 开房弹层共用）。
 * token 与 UI SPEC 保持一致：
 * page_bg #15141A | surface #23222B | surface2 #2A292F | surface3 #34333B
 * primary #BDC2FA | on-primary #1B1B22 | accent #8E8FD6 | active #CFD2FB
 */
/**
 * Clean 统一设计系统（独立版《放映厅》）。
 * Token 见《BiliSync 简洁风统一设计规范 v1.0》：
 * 暗：bg #0E0E10 | surface #17171A/#1B1B1E/#2A2A2F | text #F2F2F5/#ADADB5/#8A8A93 | primary #F2F2F5 | accent #828282(仅选中染色)
 * 明：bg #F4F4F7 | surface #FFFFFF/#F9F9FB/#EAEAEF | text #1D1D1F/#5E5E64/#85858C | primary #1D1D1F
 * 双主题：applyTheme(context) 按 UI_MODE_NIGHT_MASK 运行时切换，Activity onCreate 调用。
 */
object AppUi {
    var BG = 0xFF0E0E10.toInt(); private set
    var SHEET_BG = 0xFF17171A.toInt(); private set
    var SURFACE = 0xFF17171A.toInt(); private set
    var SURFACE2 = 0xFF1B1B1E.toInt(); private set
    var SURFACE3 = 0xFF2A2A2F.toInt(); private set
    var PRIMARY = 0xFFF2F2F5.toInt(); private set
    var ON_PRIMARY = 0xFF1D1D1F.toInt(); private set
    var ACCENT = 0xFF828282.toInt(); private set
    var ACTIVE_TEXT = 0xFFF2F2F5.toInt(); private set
    var TEXT1 = 0xFFF2F2F5.toInt(); private set
    var TEXT2 = 0xFFADADB5.toInt(); private set
    var TEXT3 = 0xFF8A8A93.toInt(); private set
    var NAV_BG = 0xF217171A.toInt(); private set
    var DISABLED_TEXT = 0xFF6A6A74.toInt(); private set
    var STATUS_OK = 0xFF34C759.toInt(); private set
    var STATUS_WARN = 0xFFFF9500.toInt(); private set
    var isDark = true; private set

    /** 按系统深浅色模式切换整套 token（含 IosUi），并配置窗口/状态栏 */
    fun applyTheme(activity: android.app.Activity) {
        // 手动偏好优先：0 跟随系统 / 1 深色 / 2 浅色
        val mode = try { LocalStore.themeMode(activity) } catch (_: Exception) { 0 }
        val systemNight = (activity.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val night = when (mode) { 1 -> true; 2 -> false; else -> systemNight }
        isDark = night
        if (night) {
            BG = 0xFF0E0E10.toInt(); SHEET_BG = 0xFF17171A.toInt()
            SURFACE = 0xFF17171A.toInt(); SURFACE2 = 0xFF1B1B1E.toInt(); SURFACE3 = 0xFF2A2A2F.toInt()
            PRIMARY = 0xFFF2F2F5.toInt(); ON_PRIMARY = 0xFF1D1D1F.toInt()
            ACCENT = 0xFFB6BAC8.toInt(); ACTIVE_TEXT = 0xFFF2F2F5.toInt()
            TEXT1 = 0xFFF2F2F5.toInt(); TEXT2 = 0xFFADADB5.toInt(); TEXT3 = 0xFF8A8A93.toInt()
            NAV_BG = 0xF217171A.toInt(); DISABLED_TEXT = 0xFF6A6A74.toInt()
            IosUi.applyDark()
            Ios.applyDark()
        } else {
            BG = 0xFFF4F4F7.toInt(); SHEET_BG = 0xFFFFFFFF.toInt()
            SURFACE = 0xFFFFFFFF.toInt(); SURFACE2 = 0xFFF9F9FB.toInt(); SURFACE3 = 0xFFEAEAEF.toInt()
            PRIMARY = 0xFF1D1D1F.toInt(); ON_PRIMARY = 0xFFFFFFFF.toInt()
            ACCENT = 0xFF828282.toInt(); ACTIVE_TEXT = 0xFF1D1D1F.toInt()
            TEXT1 = 0xFF1D1D1F.toInt(); TEXT2 = 0xFF5E5E64.toInt(); TEXT3 = 0xFF85858C.toInt()
            NAV_BG = 0xF2FFFFFF.toInt(); DISABLED_TEXT = 0xFFA0A0AA.toInt()
            IosUi.applyLight()
            Ios.applyLight()
        }
        STATUS_OK = 0xFF34C759.toInt(); STATUS_WARN = 0xFFFF9500.toInt()
        // 窗口底色与状态栏（深色=亮图标浅底反，浅色=暗图标）
        val win = activity.window
        win.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(BG))
        win.statusBarColor = BG
        win.navigationBarColor = BG
        val decor = win.decorView
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            var flags = decor.systemUiVisibility
            flags = if (night) flags and android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                    else flags or android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            decor.systemUiVisibility = flags
        }
    }

    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density + 0.5f).toInt()
    fun px(c: Context, v: Int): Float = dp(c, v).toFloat()
    fun dpF(c: Context, v: Float): Float = v * c.resources.displayMetrics.density

    fun bold(): Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    fun semibold(): Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    fun regular(): Typeface = Typeface.DEFAULT
    fun blackItalic(): Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)

    fun rounded(c: Context, color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = px(c, radiusDp)
            if (strokeDp > 0) setStroke(dp(c, strokeDp), strokeColor)
        }

    fun topRounded(c: Context, color: Int, topRadiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            val r = px(c, topRadiusDp)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

    fun bottomRounded(c: Context, color: Int, bottomRadiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            val r = px(c, bottomRadiusDp)
            cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
        }

    /** 给 View / ImageView 加圆角裁剪（配合 clipToOutline 使用） */
    fun applyRoundClip(v: View, radiusDp: Int) {
        val r = px(v.context, radiusDp)
        v.clipToOutline = true
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
    }

    /** 仅顶部圆角的裁剪轮廓（底部圆角延伸到屏幕外） */
    fun applyTopRoundClip(v: View, radiusDp: Int) {
        val r = px(v.context, radiusDp)
        v.clipToOutline = true
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, -r.toInt(), view.width, view.height + r.toInt(), r)
            }
        }
    }

    /** 给可点击 View 加圆角水波纹前景（用 foreground 实现） */
    fun pressable(v: View, radiusDp: Int, rippleColor: Int = 0x2EFFFFFF) {
        val mask = GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = px(v.context, radiusDp)
        }
        v.foreground = RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask)
    }

    /** 无界水波纹（图标按钮用） */
    fun rippleBorderless(): Drawable = RippleDrawable(ColorStateList.valueOf(0x26FFFFFF), null, null)

    fun tv(
        c: Context,
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        italic: Boolean = false
    ): TextView = TextView(c).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = when {
            bold && italic -> blackItalic()
            bold -> bold()
            italic -> Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            else -> regular()
        }
        includeFontPadding = false
        setLineSpacing(0f, 1.15f)
    }

    fun icon(c: Context, kind: String, tint: Int, sizeDp: Int): GlyphDrawable =
        GlyphDrawable(kind, tint, px(c, sizeDp))

    fun iconView(c: Context, kind: String, tint: Int, sizeDp: Int): ImageView =
        ImageView(c).apply {
            setImageDrawable(GlyphDrawable(kind, tint, px(c, sizeDp)))
            layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
        }
}

/** HeroCard 背景：深色渐变 + 右上角柔和光斑 + 极细高光描边 */
class HeroCardDrawable(private val radius: Float) : Drawable() {
    private val base = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = 0x14FFFFFF
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val rf = RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        base.shader = LinearGradient(
            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
            intArrayOf(if (AppUi.isDark) 0xFF1B1B1E.toInt() else 0xFFFFFFFF.toInt(), if (AppUi.isDark) 0xFF17171A.toInt() else 0xFFF9F9FB.toInt()),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rf, radius, radius, base)
        val cx = b.right - b.width() * 0.16f
        val cy = b.top + b.height() * 0.06f
        glow.shader = RadialGradient(
            cx, cy, b.height() * 0.95f,
            intArrayOf(0x4A828282, 0x14828282, 0x00828282),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rf, radius, radius, glow)
        canvas.drawRoundRect(rf, radius, radius, edge)
    }

    override fun setAlpha(alpha: Int) {
        base.alpha = alpha
        glow.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 线性矢量图标（Canvas 绘制，可着色） */
class GlyphDrawable(
    private val kind: String,
    color: Int,
    private val sizePx: Float
) : Drawable() {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = sizePx * 0.085f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }
    private val dash = Paint(stroke).apply {
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(sizePx * 0.09f, sizePx * 0.09f), 0f)
    }
    private val p = Path()
    private val rf = RectF()

    override fun getIntrinsicWidth(): Int = sizePx.toInt()
    override fun getIntrinsicHeight(): Int = sizePx.toInt()

    override fun draw(canvas: Canvas) {
        val x = bounds.left.toFloat()
        val y = bounds.top.toFloat()
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        fun X(f: Float) = x + w * f
        fun Y(f: Float) = y + h * f
        p.reset()
        when (kind) {
            "calendar" -> {
                rf.set(X(0.14f), Y(0.24f), X(0.86f), Y(0.88f))
                canvas.drawRoundRect(rf, w * 0.14f, w * 0.14f, stroke)
                canvas.drawLine(X(0.14f), Y(0.42f), X(0.86f), Y(0.42f), stroke)
                canvas.drawLine(X(0.34f), Y(0.11f), X(0.34f), Y(0.31f), stroke)
                canvas.drawLine(X(0.66f), Y(0.11f), X(0.66f), Y(0.31f), stroke)
                canvas.drawPoint(X(0.34f), Y(0.60f), stroke)
                canvas.drawPoint(X(0.5f), Y(0.60f), stroke)
                canvas.drawPoint(X(0.66f), Y(0.60f), stroke)
                canvas.drawPoint(X(0.34f), Y(0.74f), stroke)
                canvas.drawPoint(X(0.5f), Y(0.74f), stroke)
            }
            "scan" -> {
                p.moveTo(X(0.12f), Y(0.34f)); p.lineTo(X(0.12f), Y(0.12f)); p.lineTo(X(0.34f), Y(0.12f))
                p.moveTo(X(0.66f), Y(0.12f)); p.lineTo(X(0.88f), Y(0.12f)); p.lineTo(X(0.88f), Y(0.34f))
                p.moveTo(X(0.88f), Y(0.66f)); p.lineTo(X(0.88f), Y(0.88f)); p.lineTo(X(0.66f), Y(0.88f))
                p.moveTo(X(0.34f), Y(0.88f)); p.lineTo(X(0.12f), Y(0.88f)); p.lineTo(X(0.12f), Y(0.66f))
                canvas.drawPath(p, stroke)
                canvas.drawLine(X(0.18f), Y(0.5f), X(0.82f), Y(0.5f), stroke)
            }
            "message" -> {
                rf.set(X(0.14f), Y(0.18f), X(0.86f), Y(0.72f))
                canvas.drawRoundRect(rf, w * 0.2f, w * 0.2f, stroke)
                p.moveTo(X(0.30f), Y(0.72f)); p.lineTo(X(0.24f), Y(0.88f)); p.lineTo(X(0.47f), Y(0.72f))
                canvas.drawPath(p, stroke)
                canvas.drawLine(X(0.32f), Y(0.38f), X(0.68f), Y(0.38f), stroke)
                canvas.drawLine(X(0.32f), Y(0.54f), X(0.56f), Y(0.54f), stroke)
            }
            "cast" -> {
                rf.set(X(0.34f), Y(0.18f), X(0.88f), Y(0.68f))
                canvas.drawRoundRect(rf, w * 0.1f, w * 0.1f, stroke)
                val cx = X(0.10f); val cy = Y(0.90f)
                for (r in floatArrayOf(0.12f, 0.24f, 0.36f)) {
                    rf.set(cx - w * r, cy - w * r, cx + w * r, cy + w * r)
                    canvas.drawArc(rf, -90f, 90f, false, stroke)
                }
                canvas.drawPoint(cx, cy, stroke)
            }
            "compass" -> {
                canvas.drawCircle(X(0.5f), Y(0.5f), w * 0.36f, stroke)
                p.moveTo(X(0.68f), Y(0.32f)); p.lineTo(X(0.58f), Y(0.58f))
                p.lineTo(X(0.32f), Y(0.68f)); p.lineTo(X(0.42f), Y(0.42f)); p.close()
                canvas.drawPath(p, stroke)
            }
            "hash" -> {
                canvas.drawLine(X(0.40f), Y(0.16f), X(0.34f), Y(0.84f), stroke)
                canvas.drawLine(X(0.62f), Y(0.16f), X(0.56f), Y(0.84f), stroke)
                canvas.drawLine(X(0.16f), Y(0.38f), X(0.84f), Y(0.38f), stroke)
                canvas.drawLine(X(0.14f), Y(0.64f), X(0.82f), Y(0.64f), stroke)
            }
            "ticket" -> {
                rf.set(X(0.10f), Y(0.26f), X(0.90f), Y(0.74f))
                canvas.drawRoundRect(rf, w * 0.1f, w * 0.1f, stroke)
                canvas.drawLine(X(0.5f), Y(0.28f), X(0.5f), Y(0.72f), dash)
                canvas.drawCircle(X(0.5f), Y(0.26f), w * 0.06f, fill)
                canvas.drawCircle(X(0.5f), Y(0.74f), w * 0.06f, fill)
            }
            "search" -> {
                canvas.drawCircle(X(0.44f), Y(0.44f), w * 0.26f, stroke)
                canvas.drawLine(X(0.63f), Y(0.63f), X(0.84f), Y(0.84f), stroke)
            }
            "plus" -> {
                canvas.drawLine(X(0.5f), Y(0.18f), X(0.5f), Y(0.82f), stroke)
                canvas.drawLine(X(0.18f), Y(0.5f), X(0.82f), Y(0.5f), stroke)
            }
            "chevronRight" -> {
                p.moveTo(X(0.40f), Y(0.26f)); p.lineTo(X(0.64f), Y(0.5f)); p.lineTo(X(0.40f), Y(0.74f))
                canvas.drawPath(p, stroke)
            }
            "chevronDown" -> {
                p.moveTo(X(0.28f), Y(0.40f)); p.lineTo(X(0.5f), Y(0.62f)); p.lineTo(X(0.72f), Y(0.40f))
                canvas.drawPath(p, stroke)
            }
            "link" -> {
                p.moveTo(X(0.42f), Y(0.58f)); p.lineTo(X(0.34f), Y(0.66f))
                p.quadTo(X(0.18f), Y(0.82f), X(0.30f), Y(0.86f))
                p.quadTo(X(0.40f), Y(0.90f), X(0.52f), Y(0.76f))
                p.lineTo(X(0.62f), Y(0.66f))
                canvas.drawPath(p, stroke)
                p.reset()
                p.moveTo(X(0.58f), Y(0.42f)); p.lineTo(X(0.66f), Y(0.34f))
                p.quadTo(X(0.82f), Y(0.18f), X(0.70f), Y(0.14f))
                p.quadTo(X(0.60f), Y(0.10f), X(0.48f), Y(0.24f))
                p.lineTo(X(0.38f), Y(0.34f))
                canvas.drawPath(p, stroke)
            }
            "play" -> {
                p.moveTo(X(0.36f), Y(0.24f)); p.lineTo(X(0.36f), Y(0.76f)); p.lineTo(X(0.78f), Y(0.5f)); p.close()
                canvas.drawPath(p, fill)
            }
            "volume" -> {
                p.moveTo(X(0.14f), Y(0.38f)); p.lineTo(X(0.32f), Y(0.38f)); p.lineTo(X(0.50f), Y(0.22f))
                p.lineTo(X(0.50f), Y(0.78f)); p.lineTo(X(0.32f), Y(0.62f)); p.lineTo(X(0.14f), Y(0.62f)); p.close()
                canvas.drawPath(p, stroke)
                rf.set(X(0.46f), Y(0.30f), X(0.86f), Y(0.70f))
                canvas.drawArc(rf, -50f, 100f, false, stroke)
                rf.set(X(0.52f), Y(0.16f), X(1.0f), Y(0.84f))
                canvas.drawArc(rf, -50f, 100f, false, stroke)
            }
            "fullscreen" -> {
                p.moveTo(X(0.14f), Y(0.36f)); p.lineTo(X(0.14f), Y(0.14f)); p.lineTo(X(0.36f), Y(0.14f))
                p.moveTo(X(0.64f), Y(0.14f)); p.lineTo(X(0.86f), Y(0.14f)); p.lineTo(X(0.86f), Y(0.36f))
                p.moveTo(X(0.86f), Y(0.64f)); p.lineTo(X(0.86f), Y(0.86f)); p.lineTo(X(0.64f), Y(0.86f))
                p.moveTo(X(0.36f), Y(0.86f)); p.lineTo(X(0.14f), Y(0.86f)); p.lineTo(X(0.14f), Y(0.64f))
                canvas.drawPath(p, stroke)
            }
            "close" -> {
                canvas.drawLine(X(0.24f), Y(0.24f), X(0.76f), Y(0.76f), stroke)
                canvas.drawLine(X(0.76f), Y(0.24f), X(0.24f), Y(0.76f), stroke)
            }
            "grid" -> {
                rf.set(X(0.14f), Y(0.14f), X(0.44f), Y(0.44f)); canvas.drawRoundRect(rf, w * 0.07f, w * 0.07f, stroke)
                rf.set(X(0.56f), Y(0.14f), X(0.86f), Y(0.44f)); canvas.drawRoundRect(rf, w * 0.07f, w * 0.07f, stroke)
                rf.set(X(0.14f), Y(0.56f), X(0.44f), Y(0.86f)); canvas.drawRoundRect(rf, w * 0.07f, w * 0.07f, stroke)
                rf.set(X(0.56f), Y(0.56f), X(0.86f), Y(0.86f)); canvas.drawRoundRect(rf, w * 0.07f, w * 0.07f, stroke)
            }
            "film" -> {
                rf.set(X(0.10f), Y(0.22f), X(0.90f), Y(0.78f))
                canvas.drawRoundRect(rf, w * 0.1f, w * 0.1f, stroke)
                p.moveTo(X(0.42f), Y(0.36f)); p.lineTo(X(0.42f), Y(0.64f)); p.lineTo(X(0.66f), Y(0.5f)); p.close()
                canvas.drawPath(p, fill)
            }
            "person" -> {
                canvas.drawCircle(X(0.5f), Y(0.32f), w * 0.16f, stroke)
                p.moveTo(X(0.2f), Y(0.84f)); p.quadTo(X(0.5f), Y(0.55f), X(0.8f), Y(0.84f))
                canvas.drawPath(p, stroke)
            }
            "cloud" -> {
                p.moveTo(X(0.26f), Y(0.72f))
                p.quadTo(X(0.12f), Y(0.72f), X(0.12f), Y(0.58f))
                p.quadTo(X(0.12f), Y(0.44f), X(0.28f), Y(0.44f))
                p.quadTo(X(0.32f), Y(0.24f), X(0.52f), Y(0.24f))
                p.quadTo(X(0.70f), Y(0.24f), X(0.74f), Y(0.42f))
                p.quadTo(X(0.88f), Y(0.42f), X(0.88f), Y(0.57f))
                p.quadTo(X(0.88f), Y(0.72f), X(0.74f), Y(0.72f))
                p.close()
                canvas.drawPath(p, stroke)
            }
            "settings" -> {
                // 齿轮：外圈 8 齿 + 中心圆孔
                val cx = X(0.5f); val cy = Y(0.5f)
                val rOuter = w * 0.40f; val rInner = w * 0.28f
                for (i in 0 until 8) {
                    val a = Math.PI * i / 4.0
                    val ax = cx + Math.cos(a).toFloat() * rInner
                    val ay = cy + Math.sin(a).toFloat() * rInner
                    val bx = cx + Math.cos(a).toFloat() * rOuter
                    val by = cy + Math.sin(a).toFloat() * rOuter
                    canvas.drawLine(ax, ay, bx, by, stroke)
                }
                canvas.drawCircle(cx, cy, rInner, stroke)
                canvas.drawCircle(cx, cy, w * 0.14f, stroke)
            }
            "back" -> {
                p.moveTo(X(0.76f), Y(0.5f)); p.lineTo(X(0.24f), Y(0.5f))
                p.moveTo(X(0.48f), Y(0.24f)); p.lineTo(X(0.22f), Y(0.5f)); p.lineTo(X(0.48f), Y(0.76f))
                canvas.drawPath(p, stroke)
            }
            "danmaku" -> {
                rf.set(X(0.10f), Y(0.18f), X(0.90f), Y(0.74f))
                canvas.drawRoundRect(rf, w * 0.14f, w * 0.14f, stroke)
                canvas.drawLine(X(0.26f), Y(0.38f), X(0.62f), Y(0.38f), stroke)
                canvas.drawLine(X(0.26f), Y(0.55f), X(0.74f), Y(0.55f), stroke)
                p.moveTo(X(0.40f), Y(0.74f)); p.lineTo(X(0.30f), Y(0.88f)); p.lineTo(X(0.54f), Y(0.74f))
                canvas.drawPath(p, stroke)
            }
            else -> {
                canvas.drawCircle(X(0.5f), Y(0.5f), w * 0.3f, stroke)
            }
        }
    }

    override fun setAlpha(a: Int) {
        stroke.alpha = a
        fill.alpha = a
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        stroke.colorFilter = colorFilter
        fill.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 深色分段控件（画质选择用） */
class SegmentedControl(c: Context, private val items: List<Pair<Int, String>>, textSize: Float = 12f) : LinearLayout(c) {
    private val labels = mutableListOf<TextView>()
    var selectedIndex = 0
        private set
    var onSelect: ((Int, Int) -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = AppUi.rounded(c, AppUi.SURFACE2, 12)
        setPadding(AppUi.dp(c, 3), AppUi.dp(c, 3), AppUi.dp(c, 3), AppUi.dp(c, 3))
        items.forEachIndexed { idx, (_, label) ->
            val tv = AppUi.tv(c, label, textSize, AppUi.TEXT2).apply {
                gravity = Gravity.CENTER
                setPadding(0, AppUi.dp(c, 6), 0, AppUi.dp(c, 6))
                layoutParams = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                isClickable = true
                maxLines = 1
                setOnClickListener { if (idx != selectedIndex) select(idx, true) }
            }
            labels.add(tv)
            addView(tv)
        }
        applyState()
    }

    fun select(index: Int, notify: Boolean = false) {
        selectedIndex = index
        applyState()
        if (notify) onSelect?.invoke(index, items[index].first)
    }

    private fun applyState() {
        labels.forEachIndexed { i, tv ->
            val on = i == selectedIndex
            tv.background = if (on) AppUi.rounded(context, AppUi.PRIMARY, 9) else null
            tv.setTextColor(if (on) AppUi.ON_PRIMARY else AppUi.TEXT2)
            tv.typeface = if (on) AppUi.semibold() else AppUi.regular()
        }
    }
}

/** 底部悬浮胶囊导航：房间 / 片源 */
class BottomNav(c: Context) : LinearLayout(c) {
    private class Tab(val pill: FrameLayout, val icon: ImageView, val label: TextView, val kind: String)
    private val tabs = mutableListOf<Tab>()
    private var current = 0
    var onTabSelected: ((Int) -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = AppUi.rounded(c, AppUi.NAV_BG, 34, 0x14FFFFFF, 1)
        elevation = AppUi.dp(c, 12).toFloat()
        setPadding(AppUi.dp(c, 10), 0, AppUi.dp(c, 10), 0)
        addItem("cast", "房间")
        addItem("compass", "片源")
        applyState()
    }

    private fun addItem(kind: String, labelText: String) {
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
            isClickable = true
            foreground = AppUi.rippleBorderless()   // 点按即反馈（此前两块导航点击完全无波纹）
        }
        val pill = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(AppUi.dp(context, 40), AppUi.dp(context, 28))
        }
        val icon = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(AppUi.dp(context, 24), AppUi.dp(context, 24), Gravity.CENTER)
        }
        pill.addView(icon)
        val label = TextView(context).apply {
            text = labelText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = AppUi.dp(context, 4)
            }
        }
        col.addView(pill)
        col.addView(label)
        val idx = tabs.size
        col.setOnClickListener { select(idx) }
        tabs.add(Tab(pill, icon, label, kind))
        addView(col)
    }

    fun select(index: Int, notify: Boolean = true) {
        val old = current
        current = index
        applyState()
        if (old != index) animateSelected(index)
        if (notify) onTabSelected?.invoke(index)
    }

    /** 选中胶囊轻弹入场（Apple 按压/选中反馈：0.86 → 1，轻回弹弹簧） */
    private fun animateSelected(index: Int) {
        val pill = tabs.getOrNull(index)?.pill ?: return
        pill.animate().cancel()
        pill.scaleX = 0.86f
        pill.scaleY = 0.86f
        pill.alpha = 0.45f
        pill.animate().scaleX(1f).scaleY(1f).alpha(1f)
            .setDuration(260).setInterpolator(Ios.SPRING_SOFT).start()
    }

    private fun applyState() {
        tabs.forEachIndexed { i, t ->
            val on = i == current
            t.pill.background = if (on) AppUi.rounded(context, 0x2E828282, 14) else null
            t.icon.setImageDrawable(GlyphDrawable(t.kind, if (on) AppUi.ACTIVE_TEXT else AppUi.DISABLED_TEXT, AppUi.px(context, 24)))
            t.label.setTextColor(if (on) AppUi.ACTIVE_TEXT else AppUi.DISABLED_TEXT)
            t.label.typeface = if (on) AppUi.semibold() else AppUi.regular()
        }
    }
}

/** 顶部胶囊三 Tab 导航（放映 / 片源库 / 我的）：Clean 规范 §3，选中 = 灰染色胶囊 */
class TopNav3(context: android.content.Context, private val labels: List<String>) : LinearLayout(context) {
    private val items = mutableListOf<TextView>()
    var onTabSelected: ((Int) -> Unit)? = null
    private var current = 0

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        background = AppUi.rounded(context, AppUi.NAV_BG, 22, 0x14FFFFFF, 1)
        elevation = AppUi.dp(context, 10).toFloat()
        setPadding(AppUi.dp(context, 4), 0, AppUi.dp(context, 4), 0)
        labels.forEachIndexed { idx, text ->
            val tv = AppUi.tv(context, text, 13f, AppUi.TEXT3).apply {
                gravity = Gravity.CENTER
                isClickable = true
                foreground = AppUi.rippleBorderless()   // 点按即反馈
                setPadding(AppUi.dp(context, 18), 0, AppUi.dp(context, 18), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, AppUi.dp(context, 36))
                setOnClickListener { select(idx) }
            }
            items.add(tv)
            addView(tv)
        }
        applyState()
    }

    fun select(index: Int, notify: Boolean = true) {
        val old = current
        current = index
        applyState()
        if (old != index) {
            items.getOrNull(index)?.let { tv ->
                tv.animate().cancel()
                tv.scaleX = 0.90f; tv.scaleY = 0.90f; tv.alpha = 0.5f
                tv.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(240).setInterpolator(Ios.SPRING_SOFT).start()
            }
        }
        if (notify) onTabSelected?.invoke(index)
    }

    private fun applyState() {
        items.forEachIndexed { i, tv ->
            val on = i == current
            tv.background = if (on) AppUi.rounded(context, 0x52B6BAC8, 18) else null
            tv.setTextColor(if (on) AppUi.TEXT1 else AppUi.TEXT3)
            tv.typeface = if (on) AppUi.semibold() else AppUi.regular()
        }
    }
}
