package top.bilisync.clean

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView

/**
 * 房间用户头像：策略 B（昵称首字母 + 颜色），同时结合房间成员顺序保证同一房间内颜色不重复；
 * 不在成员列表里的用户（比如历史评论里的旧成员）按昵称哈希稳定取色。
 */
object Avatars {
    private val PALETTE = intArrayOf(
        0xFF6A5CFF.toInt(), 0xFFA44DFF.toInt(), 0xFFFF5C8A.toInt(), 0xFF2BB673.toInt(),
        0xFFFF9F43.toInt(), 0xFF3DA5FF.toInt(), 0xFFE85D75.toInt(), 0xFF4CAF50.toInt(),
        0xFF00A6A6.toInt(), 0xFF8D6E63.toInt(), 0xFFEC6A3A.toInt(), 0xFF5C7CFA.toInt()
    )

    fun stripSelfSuffix(s: String): String = s.removeSuffix("（我）")

    fun colorFor(name: String, order: List<String> = emptyList()): Int {
        val idx = order.indexOf(name)
        if (idx >= 0) return PALETTE[idx % PALETTE.size]
        return PALETTE[(name.hashCode() and 0x7fffffff) % PALETTE.size]
    }

    fun initial(name: String): String = name.trim().take(1).ifEmpty { "房" }

    /** 圆形文字头像 */
    fun circle(ctx: Context, name: String, sizeDp: Int, order: List<String> = emptyList()): TextView {
        val size = IosUi.dp(ctx, sizeDp)
        return TextView(ctx).apply {
            text = initial(name)
            textSize = (sizeDp * 0.42f).coerceAtLeast(10f)
            typeface = IosUi.semibold()
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorFor(name, order))
            }
            layoutParams = android.view.ViewGroup.LayoutParams(size, size)
        }
    }
}
