package top.bilisync.clean

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View

/**
 * Hero 卡右侧插画：Clean 深色卡片 + 用户定制双猫贴图（透明 PNG），
 * 底部垫粉色柔光晕呼应猫咪围兜的暖粉色调。128x148 坐标系。
 */
class HeroIllustration(c: Context) : View(c) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bmp: Bitmap? = try {
        // 暗色模式用提亮版（深灰毛色在 #17171A 上才可见），浅色用原版
        BitmapFactory.decodeResource(
            resources,
            if (AppUi.isDark) R.drawable.hero_cats_dark else R.drawable.hero_cats
        )
    } catch (_: Exception) {
        null
    }

    override fun onDraw(canvas: Canvas) {
        // 粉色柔光晕：暗色卡片上托出猫咪，暖粉呼应围兜
        fill.shader = RadialGradient(
            width * 0.72f, height * 0.52f, width * 0.62f,
            intArrayOf(0x2EFB9DB5, 0x16FB9DB5, 0x00FB9DB5),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(width * 0.72f, height * 0.52f, width * 0.62f, fill)
        fill.shader = null

        bmp?.let {
            val w = width.toFloat()
            val h = (w * it.height / it.width).coerceAtMost(height.toFloat())
            val left = width - w
            val top = height - h
            canvas.drawBitmap(it, null, RectF(left, top, width.toFloat(), height.toFloat()), null)
        }
    }
}
