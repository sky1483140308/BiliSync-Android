package top.bilisync.clean

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/**
 * 位置驱动的弹幕渲染层：每一帧都按「当前播放进度（毫秒）」直接算出每条弹幕的位置，
 * 因此暂停 / 拖动 / 倍速 / 房间同步 / 自动续播都能天然对齐，不需要维护独立的动画时钟。
 *
 * 流畅性要点：
 *  - 由播放器的 Choreographer 帧回调驱动 setPosition（≈60/120fps），不再靠 300ms 计时器跳步
 *  - onDraw 零分配：二分定位可见区间 + 预测量文字宽度
 *  - 单帧最多画 MAX_ITEMS 条，密集弹幕不再拖垮帧率
 *
 * 版面：
 *  - 顶部安全区 topInset（避开状态栏/刘海/顶栏），覆盖范围 coverage（20% / 50% / 全屏）
 *  - 底部字幕避让 bottomReserve
 *  - 顶部固定 / 滚动 / 底部固定 各占独立轨道；同一轨道按「真正不重叠」调度，排不下就丢弃（不叠字）
 *  - 字体大小 fontScale 可调
 */
class DanmakuView(c: Context) : View(c) {
    private class Row(val timeMs: Long, val mode: Int, val color: Int, val text: String) {
        var width: Float = 0f
        var lane: Int = 0
        var skip: Boolean = false
    }

    private val rows = ArrayList<Row>()
    private var rawItems: List<BiliDanmaku.Item> = emptyList()
    /** 匹配弹幕时间偏移（毫秒）：影视版与 B站正片片头差，仅对匹配弹幕生效 */
    var timeOffsetMs: Long = 0L
    private var positionMs = 0L
    private var laidOutW = -1
    private var laidOutH = -1
    private var laidOutCoverage = -1f
    private var laidOutReserve = -1f

    private val baseTextSize = 14f * resources.displayMetrics.scaledDensity
    private var fontScale = 1f
    private var textSizePx = baseTextSize
    private var rowHeight = textSizePx * 1.32f
    private var scrollLanes = 6
    private var topLanes = 1
    private var bottomLanes = 1
    private var coverage = 1f
    /** 不透明度 0.3~1.0（沿用原填充 100% / 描边 70% 的相对关系） */
    private var opacity = 1f
    /** 滚动时长（毫秒）：越大越慢、同屏越多（原常量 8000） */
    private var scrollMs = 8000L
    /** 描边宽度系数（字高比例，0 = 不描边；原常量 0.10） */
    private var strokeFactor = 0.10f
    /** 按类型隐藏：滚动 / 顶部(5) / 底部(4) */
    private var hideScroll = false
    private var hideTop = false
    private var hideBottom = false

    /** 顶部安全区（px）：弹幕从这里往下开始画，不再顶着屏幕顶端/刘海 */
    private var topInset = 0f

    /** 底部字幕避让：弹幕区底部再让出 bottomReserve 比例的高度（0 = 不避让） */
    private var bottomReserve = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = 0xB3000000.toInt()
    }

    init {
        isClickable = false
        isFocusable = false
        textSizePx = baseTextSize
        rowHeight = textSizePx * 1.32f
    }

    val itemCount: Int get() = rows.size
    val coverageFraction: Float get() = coverage
    val bottomReserveFraction: Float get() = bottomReserve
    val fontScaleValue: Float get() = fontScale

    /** 设置弹幕覆盖范围（屏幕高度比例，0.2~1.0，从顶部安全区算起） */
    fun setCoverage(fraction: Float) {
        val f = fraction.coerceIn(0.2f, 1f)
        if (Math.abs(f - coverage) < 0.005f) return
        coverage = f
        laidOutCoverage = -1f
        invalidate()
    }

    /** 底部字幕避让：弹幕区域底部再让出 fraction 比例的高度（0 = 不避让，常用 0.28） */
    fun setBottomReserve(fraction: Float) {
        val f = fraction.coerceIn(0f, 0.45f)
        if (Math.abs(f - bottomReserve) < 0.005f) return
        bottomReserve = f
        laidOutReserve = -1f
        invalidate()
    }

    /** 顶部安全区（px）：避免弹幕顶着屏幕顶端 / 状态栏 / 刘海 */
    fun setTopInset(px: Float) {
        val v = if (px < 0f) 0f else px
        if (Math.abs(v - topInset) < 0.5f) return
        topInset = v
        laidOutW = -1
        invalidate()
    }

    /** 弹幕字体缩放（0.65 小 ~ 1.6 特大） */
    fun setFontScale(scale: Float) {
        val s = scale.coerceIn(0.65f, 2.0f)
        if (Math.abs(s - fontScale) < 0.01f) return
        fontScale = s
        textSizePx = baseTextSize * s
        rowHeight = textSizePx * 1.32f
        laidOutW = -1
        invalidate()
    }

    /** 弹幕不透明度（0.3 ~ 1.0） */
    fun setOpacity(v: Float) {
        val o = v.coerceIn(0.3f, 1f)
        if (Math.abs(o - opacity) < 0.005f) return
        opacity = o
        invalidate()
    }

    /** 滚动时长（毫秒，3~15s）：越大越慢、同屏越多 */
    fun setScrollMs(ms: Long) {
        val v = ms.coerceIn(3000L, 15000L)
        if (v == scrollMs) return
        scrollMs = v
        laidOutW = -1
        invalidate()
    }

    /** 描边宽度系数（字高比例，0 = 不描边） */
    fun setStrokeFactor(f: Float) {
        val v = f.coerceIn(0f, 0.30f)
        if (Math.abs(v - strokeFactor) < 0.002f) return
        strokeFactor = v
        laidOutW = -1
        invalidate()
    }

    /** 按类型隐藏弹幕（改隐藏类型会重新排轨道：被隐藏的不占车道） */
    fun setHideTypes(scroll: Boolean, top: Boolean, bottom: Boolean) {
        if (scroll == hideScroll && top == hideTop && bottom == hideBottom) return
        hideScroll = scroll; hideTop = top; hideBottom = bottom
        reprocess()
    }

    /** 弹幕实际可用的高度：取「覆盖范围」与「去掉底部字幕区」两者的较小值，再扣掉顶部安全区 */
    private fun usableArea(h: Float): Float {
        val byCoverage = h * coverage
        val byReserve = h * (1f - bottomReserve)
        val bottom = if (byCoverage < byReserve) byCoverage else byReserve
        val a = bottom - topInset
        return if (a < rowHeight) rowHeight else a
    }

    fun setItems(items: List<BiliDanmaku.Item>) {
        rawItems = items
        reprocess()
    }

    /** 屏蔽词/繁简转换设置变更后，用缓存的原始弹幕重新应用，无需重新拉弹幕 */
    fun reprocess() {
        val processed = BiliDanmaku.postProcess(
            rawItems,
            LocalStore.danmakuBlockWords(context),
            LocalStore.danmakuConvertMode(context)
        )
        rows.clear()
        for (it in processed) {
            if (it.text.isEmpty()) continue
            if (it.mode == 5 && hideTop) continue
            if (it.mode == 4 && hideBottom) continue
            if (it.mode != 4 && it.mode != 5 && hideScroll) continue
            val t = (it.timeMs + timeOffsetMs).coerceAtLeast(0L)
            rows.add(Row(t, it.mode, it.color, it.text))
        }
        rows.sortBy { it.timeMs }
        laidOutW = -1
        invalidate()
    }

    fun rawItemsSnapshot(): List<BiliDanmaku.Item> = rawItems

    fun clearItems() {
        rows.clear()
        invalidate()
    }

    fun setPosition(ms: Long) {
        if (ms == positionMs) return
        positionMs = ms
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        laidOutW = -1
    }

    private fun ensureLayout() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (laidOutW == w && laidOutH == h && laidOutCoverage == coverage && laidOutReserve == bottomReserve) return
        laidOutW = w
        laidOutH = h
        laidOutCoverage = coverage
        laidOutReserve = bottomReserve

        fillPaint.textSize = textSizePx
        strokePaint.textSize = textSizePx
        strokePaint.strokeWidth = textSizePx * strokeFactor
        rowHeight = textSizePx * 1.32f

        val area = usableArea(h.toFloat())
        val total = (area / rowHeight).toInt().coerceIn(1, 18)
        // 顶部固定 / 滚动 / 底部固定 各自独立轨道，互不重叠
        if (total >= 4) {
            topLanes = (total * 0.20f).toInt().coerceIn(1, 3)
            bottomLanes = (total * 0.20f).toInt().coerceIn(1, 3)
        } else {
            topLanes = 1
            bottomLanes = if (total >= 3) 1 else 0
        }
        scrollLanes = (total - topLanes - bottomLanes).coerceAtLeast(1)

        val topFree = LongArray(topLanes) { Long.MIN_VALUE / 4 }
        val botFree = LongArray(bottomLanes) { Long.MIN_VALUE / 4 }
        val scrollFree = LongArray(scrollLanes) { Long.MIN_VALUE / 4 }

        for (r in rows) {
            r.width = fillPaint.measureText(r.text)
            r.skip = false
            val t = r.timeMs
            when (r.mode) {
                5 -> {
                    val i = pickLane(topFree, t)
                    if (i < 0) {
                        r.skip = true
                    } else {
                        r.lane = i
                        topFree[i] = t + FIXED_MS + GAP_MS
                    }
                }
                4 -> {
                    val i = if (bottomLanes == 0) -1 else pickLane(botFree, t)
                    if (i < 0) {
                        r.skip = true
                    } else {
                        r.lane = i
                        botFree[i] = t + FIXED_MS + GAP_MS
                    }
                }
                else -> {
                    // 滚动弹幕：等上一条同轨弹幕「完全进入画面」后才能从另一侧出发；
                    // 同速运动下这就保证了同轨永不叠字；没有空轨就直接丢弃这条，而不是硬塞。
                    val i = pickLane(scrollFree, t)
                    if (i < 0) {
                        r.skip = true
                    } else {
                        r.lane = i
                        val rw = r.width
                        val enterMs = (scrollMs * rw / (w + rw)).toLong()
                        scrollFree[i] = t + enterMs + GAP_MS
                    }
                }
            }
        }
    }

    /** 找到空闲轨道；全忙返回 -1（对应弹幕直接不显示，避免互相遮挡） */
    private fun pickLane(last: LongArray, t: Long): Int {
        for (i in last.indices) if (last[i] <= t) return i
        return -1
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rows.isEmpty()) return
        ensureLayout()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pos = positionMs
        val area = usableArea(h)
        val scrollTop = topInset + rowHeight * topLanes
        val bottomTop = topInset + area
        val lo = lowerBound(pos - scrollMs)
        val hi = upperBound(pos)
        var drawn = 0
        for (i in lo until hi) {
            if (drawn >= MAX_ITEMS) break
            val r = rows[i]
            if (r.skip) continue
            val age = pos - r.timeMs
            if (age < 0) continue
            when (r.mode) {
                5 -> {
                    if (age > FIXED_MS) continue
                    val x = (w - r.width) * 0.5f
                    drawItem(canvas, r, x, topInset + rowHeight * r.lane)
                    drawn++
                }
                4 -> {
                    if (age > FIXED_MS || bottomLanes == 0) continue
                    val x = (w - r.width) * 0.5f
                    drawItem(canvas, r, x, bottomTop - rowHeight * (r.lane + 1))
                    drawn++
                }
                else -> {
                    if (age > scrollMs) continue
                    // 逆向滚动（6）统一按普通滚动处理，避免同一轨道两个方向相撞叠字
                    val frac = age.toFloat() / scrollMs
                    val x = w - frac * (w + r.width)
                    drawItem(canvas, r, x, scrollTop + rowHeight * r.lane)
                    drawn++
                }
            }
        }
    }

    private fun drawItem(canvas: Canvas, r: Row, x: Float, top: Float) {
        val baseline = top + textSizePx * 0.94f
        val a = (255f * opacity).toInt().coerceIn(0, 255)
        fillPaint.color = r.color
        fillPaint.alpha = a
        if (strokeFactor > 0.001f) {
            strokePaint.alpha = (a * 0.7f).toInt().coerceIn(0, 255)
            canvas.drawText(r.text, x, baseline, strokePaint)
        }
        canvas.drawText(r.text, x, baseline, fillPaint)
    }

    private fun lowerBound(timeMs: Long): Int {
        var lo = 0
        var hi = rows.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (rows[mid].timeMs < timeMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBound(timeMs: Long): Int {
        var lo = 0
        var hi = rows.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (rows[mid].timeMs <= timeMs) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        private const val FIXED_MS = 4000L
        private const val GAP_MS = 120L
        private const val MAX_ITEMS = 48
    }
}
