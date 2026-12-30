package top.bilisync.clean

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/** 开房弹层底部的占位/预览播放器（16:9 黑底 + 标签 + 禁用态播放键 + 底部控件层） */
class PreviewPlayerView(
    c: Context,
    private val enabled: Boolean,
    private val durationText: String
) : View(c) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = dp(20f)
        clip.reset()
        clip.addRoundRect(RectF(0f, 0f, w, h), r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)

        // 底色
        fill.shader = null
        fill.color = 0xFF0E0E12.toInt()
        canvas.drawRect(0f, 0f, w, h, fill)
        // 中央轻微高光
        fill.shader = android.graphics.RadialGradient(
            w / 2f, h / 2f, h * 0.9f,
            intArrayOf(0x14BDC2FA, 0x00000000), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null

        val a = if (enabled) 1f else 0.45f

        // 左上角标签
        val tag = "B站解析 / 预览"
        text.textSize = dp(11f)
        text.typeface = AppUi.regular()
        text.textAlign = Paint.Align.LEFT
        text.color = 0xFFCFD2FB.toInt()
        val tw = text.measureText(tag)
        val tagPad = dp(10f)
        val tagH = dp(24f)
        fill.color = 0x73000000
        canvas.drawRoundRect(RectF(dp(12f), dp(12f), dp(12f) + tw + tagPad * 2, dp(12f) + tagH), tagH / 2f, tagH / 2f, fill)
        val tagBase = dp(12f) + tagH / 2f - (text.descent() + text.ascent()) / 2f
        text.alpha = (255 * a).toInt()
        canvas.drawText(tag, dp(12f) + tagPad, tagBase, text)
        text.alpha = 255

        // 中央播放键
        val cx = w / 2f
        val cy = h / 2f
        fill.color = if (enabled) 0x33FFFFFF else 0x1AFFFFFF
        canvas.drawCircle(cx, cy, dp(28f), fill)
        val tri = Path().apply {
            moveTo(cx - dp(6f), cy - dp(10f))
            lineTo(cx - dp(6f), cy + dp(10f))
            lineTo(cx + dp(11f), cy)
            close()
        }
        fill.color = if (enabled) 0xFFFFFFFF.toInt() else 0x73FFFFFF
        canvas.drawPath(tri, fill)

        // 底部渐变遮罩
        val scrimH = dp(56f)
        fill.shader = LinearGradient(0f, h - scrimH, 0f, h, 0x00000000, 0xA6000000.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, h - scrimH, w, h, fill)
        fill.shader = null

        // 进度条
        val padX = dp(12f)
        val progressY = h - dp(30f)
        fill.color = 0x38FFFFFF
        canvas.drawRoundRect(RectF(padX, progressY - dp(1.5f), w - padX, progressY + dp(1.5f)), dp(1.5f), dp(1.5f), fill)
        fill.color = 0xFFBDC2FA.toInt()
        canvas.drawCircle(padX, progressY, dp(5f), fill)

        // 底部信息行：00:00 ... 02:15 音量 1080P 全屏
        val rowCy = h - dp(13f)
        val base = rowCy - (text.descent() + text.ascent()) / 2f

        text.textAlign = Paint.Align.LEFT
        text.textSize = dp(11f)
        text.color = 0xB3FFFFFF.toInt()
        text.alpha = (255 * a).toInt()
        canvas.drawText("00:00", padX, base, text)

        val icSize = dp(18f)
        // 全屏
        drawGlyph(canvas, "fullscreen", 0xFFB3FFFFFF.toInt(), (w - padX - icSize), rowCy - icSize / 2f, icSize, a)
        // 1080P 胶囊
        val chipW = dp(38f)
        val chipH = dp(18f)
        val chipR = w - padX - icSize - dp(10f)
        val chipL = chipR - chipW
        fill.color = 0x26FFFFFF
        canvas.drawRoundRect(RectF(chipL, rowCy - chipH / 2f, chipR, rowCy + chipH / 2f), chipH / 2f, chipH / 2f, fill)
        text.textAlign = Paint.Align.CENTER
        text.textSize = dp(10f)
        text.color = 0xD9FFFFFF.toInt()
        canvas.drawText("1080P", chipL + chipW / 2f, base, text)
        // 音量
        val volR = chipL - dp(10f)
        drawGlyph(canvas, "volume", 0xFFB3FFFFFF.toInt(), volR - icSize, rowCy - icSize / 2f, icSize, a)
        // 总时长
        text.textAlign = Paint.Align.RIGHT
        text.textSize = dp(11f)
        text.color = 0xB3FFFFFF.toInt()
        canvas.drawText(durationText, volR - icSize - dp(10f), base, text)
        text.alpha = 255

        canvas.restore()
    }

    private fun drawGlyph(canvas: Canvas, kind: String, color: Int, left: Float, top: Float, size: Float, alpha: Float) {
        val d = GlyphDrawable(kind, color, size)
        d.setBounds(left.toInt(), top.toInt(), (left + size).toInt(), (top + size).toInt())
        d.alpha = (255 * alpha).toInt()
        d.draw(canvas)
    }
}
