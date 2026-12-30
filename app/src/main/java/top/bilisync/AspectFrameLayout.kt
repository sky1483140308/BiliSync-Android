package top.bilisync.clean

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 按视频宽高比居中放置子视图的容器：子视图（TextureView / 弹幕层 / 控件层）都按内容区精确测量，
 * 剩余部分留黑边。避免 TextureView 被拉伸变形。
 */
class AspectFrameLayout @JvmOverloads constructor(
    c: Context,
    attrs: AttributeSet? = null
) : FrameLayout(c, attrs) {

    var aspectRatio: Float = 16f / 9f
        set(v) {
            if (v > 0f && kotlin.math.abs(field - v) > 0.001f) {
                field = v
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val (cw, ch) = fit(w, h)
        val cwSpec = MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY)
        val chSpec = MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(cwSpec, chSpec)
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val (cw, ch) = fit(w, h)
        val cl = (w - cw) / 2
        val ct = (h - ch) / 2
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.layout(cl, ct, cl + cw, ct + ch)
        }
    }

    private fun fit(w: Int, h: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return Pair(0, 0)
        val ar = if (aspectRatio > 0.1f) aspectRatio else 16f / 9f
        return if (w.toFloat() / h > ar) Pair((h * ar).toInt(), h)
        else Pair(w, (w / ar).toInt())
    }
}
