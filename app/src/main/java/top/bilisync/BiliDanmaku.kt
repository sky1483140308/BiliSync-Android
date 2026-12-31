package top.bilisync.clean

import android.icu.text.Transliterator
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/**
 * B 站弹幕拉取与解析。
 *
 * 主接口：x/v2/dm/web/seg.so?type=1&oid=<cid>&segment_index=N（protobuf，每段约 6 分钟，
 * 空段返回 304/空包即结束）。这是 B 站网页播放器当前在用的接口，稳定；
 * 旧的 XML 接口 x/v1/dm/list.so 现在经常被风控返回 HTTP 412，只作为兜底。
 *
 * protobuf 结构（精简）：
 * DmSegMobileReply { repeated DanmakuElem elem = 1; }
 * DanmakuElem { int64 id=1; int32 progress=2(ms); int32 mode=3; int32 fontsize=4;
 *               uint32 color=5; string midHash=6; string content=7; ... }
 * 模式：1/2/3 滚动，4 底部固定，5 顶部固定，6 逆向滚动，7 高级，8 代码，9 BAS。
 */
object BiliDanmaku {
    data class Item(val timeMs: Long, val mode: Int, val color: Int, val fontSize: Int, val text: String)

    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val dRegex = Regex("<d p=\"([^\"]+)\">([^<]*)</d>")
    private val hexEntity = Regex("&#x([0-9a-fA-F]+);")
    private val decEntity = Regex("&#(\\d+);")

    fun fetch(cid: Long, cookie: String = ""): List<Item> {
        val all = ArrayList<Item>()
        // 1) protobuf 分段接口（主）
        try {
            var seg = 1
            var prevRaw: ByteArray? = null
            while (seg <= 40) { // 40 段 ≈ 4 小时，足够覆盖投稿视频
                val req = Request.Builder()
                    .url("https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=$cid&segment_index=$seg")
                    .header("User-Agent", UA)
                    .header("Referer", "https://www.bilibili.com/")
                    .apply { if (cookie.isNotEmpty()) header("Cookie", cookie) }
                    .build()
                var more = true
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    // 没有更多分段时服务端返回 304（或空 body）
                    if (code == 304 || code == 204) {
                        more = false
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        if (seg == 1 && all.isEmpty()) throw BiliParser.ParseException("弹幕接口 HTTP $code")
                        more = false // 已经拿到部分分段就先用着
                        return@use
                    }
                    val raw = resp.body?.bytes() ?: ByteArray(0)
                    if (raw.isEmpty()) {
                        more = false
                        return@use
                    }
                    // 服务端对超出的分段偶尔会重复返回上一段内容：内容相同即视为结束
                    if (prevRaw != null && raw.contentEquals(prevRaw)) {
                        more = false
                        return@use
                    }
                    prevRaw = raw
                    val list = parseSeg(raw)
                    if (list.isEmpty()) {
                        more = false
                        return@use
                    }
                    all.addAll(list)
                }
                if (!more) break
                seg++
            }
        } catch (_: Exception) {
            // 走下面的 XML 兜底
        }
        // 2) 旧 XML 接口兜底
        if (all.isEmpty()) {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/v1/dm/list.so?oid=$cid")
                .header("User-Agent", UA)
                .header("Referer", "https://www.bilibili.com/")
                .apply { if (cookie.isNotEmpty()) header("Cookie", cookie) }
                .build()
            val raw = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw BiliParser.ParseException("弹幕接口 HTTP ${resp.code}")
                resp.body?.bytes() ?: ByteArray(0)
            }
            all.addAll(parse(decodeBody(raw)))
        }
        // 去重（同一时间点 + 同内容只保留一条），再按时间排序
        val dedup = LinkedHashMap<String, Item>(all.size)
        for (it in all) {
            dedup[it.timeMs.toString() + "|" + it.mode + "|" + it.text] = it
        }
        val out = ArrayList(dedup.values)
        out.sortBy { it.timeMs }
        return out
    }

    // ==================== protobuf 极简解码 ====================
    private fun varint(buf: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var p = start
        while (p < buf.size) {
            val b = buf[p++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result to p
            shift += 7
            if (shift > 63) break
        }
        throw IllegalArgumentException("bad varint")
    }

    private fun parseSeg(buf: ByteArray): List<Item> {
        val out = ArrayList<Item>()
        var p = 0
        while (p < buf.size) {
            val (tag, n1) = try { varint(buf, p) } catch (_: Exception) { break }
            p = n1
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7).toInt()
            when (wire) {
                0 -> p = try { varint(buf, p).second } catch (_: Exception) { break }
                1 -> p += 8
                2 -> {
                    val (l, n2) = try { varint(buf, p) } catch (_: Exception) { break }
                    p = n2
                    val len = l.toInt()
                    if (len < 0 || p + len > buf.size) break
                    if (field == 1) parseElem(buf, p, p + len)?.let { out.add(it) }
                    p += len
                }
                5 -> p += 4
                else -> break
            }
            if (p < 0 || p > buf.size) break
        }
        return out
    }

    private fun parseElem(buf: ByteArray, start: Int, end: Int): Item? {
        var progress = -1L
        var mode = 1
        var fontSize = 25
        var color = 0xFFFFFF
        var text = ""
        var p = start
        while (p < end) {
            val (tag, n1) = try { varint(buf, p) } catch (_: Exception) { break }
            p = n1
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7).toInt()
            when (wire) {
                0 -> {
                    val (v, n2) = try { varint(buf, p) } catch (_: Exception) { break }
                    p = n2
                    when (field) {
                        2 -> progress = v
                        3 -> mode = v.toInt()
                        4 -> fontSize = v.toInt()
                        5 -> color = v.toInt() and 0xFFFFFF
                    }
                }
                1 -> p += 8
                2 -> {
                    val (l, n2) = try { varint(buf, p) } catch (_: Exception) { break }
                    p = n2
                    val len = l.toInt()
                    if (len < 0 || p + len > end) break
                    if (field == 7) text = String(buf, p, len, Charsets.UTF_8)
                    p += len
                }
                5 -> p += 4
                else -> break
            }
        }
        if (progress < 0 || text.isEmpty()) return null
        if (mode == 8 || mode == 9) return null // 代码弹幕 / BAS 不渲染
        return Item(progress, mode, 0xFF000000.toInt() or (color and 0xFFFFFF), fontSize, text)
    }

    // ==================== 旧 XML 解析（兜底） ====================
    /** raw deflate 优先，其次 zlib，最后当作未压缩文本 */
    private fun decodeBody(raw: ByteArray): String {
        val plain = try { inflate(raw, true) } catch (_: Exception) { null }
            ?: try { inflate(raw, false) } catch (_: Exception) { null }
        return String(plain ?: raw, Charsets.UTF_8)
    }

    private fun inflate(data: ByteArray, nowrap: Boolean): ByteArray {
        val inf = Inflater(nowrap)
        try {
            inf.setInput(data)
            val out = ByteArrayOutputStream(data.size * 3 + 64)
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n > 0) out.write(buf, 0, n)
                else if (inf.needsInput() || inf.needsDictionary()) break
            }
            val res = out.toByteArray()
            if (res.isEmpty()) throw IllegalStateException("空解压结果")
            return res
        } finally {
            inf.end()
        }
    }

    fun parse(xml: String): List<Item> {
        val list = ArrayList<Item>(1200)
        for (m in dRegex.findAll(xml)) {
            val p = m.groupValues[1].split(',')
            if (p.size < 8) continue
            val timeMs = ((p[0].toDoubleOrNull() ?: continue) * 1000.0).toLong()
            val mode = p[1].toIntOrNull() ?: 1
            val size = p[2].toIntOrNull() ?: 25
            val rgb = p[3].toIntOrNull() ?: 0xFFFFFF
            val color = 0xFF000000.toInt() or (rgb and 0xFFFFFF)
            val text = unescape(m.groupValues[2]).trim()
            if (text.isEmpty()) continue
            if (mode == 8 || mode == 9) continue // 代码弹幕 / BAS 不渲染
            list.add(Item(timeMs, mode, color, size, text))
        }
        list.sortBy { it.timeMs }
        return list
    }

    private fun unescape(s: String): String {
        if (!s.contains('&')) return s
        var r = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")
        if (r.contains("&#")) {
            r = hexEntity.replace(r) { m ->
                m.groupValues[1].toIntOrNull(16)?.let { safeChar(it) } ?: m.value
            }
            r = decEntity.replace(r) { m ->
                m.groupValues[1].toIntOrNull()?.let { safeChar(it) } ?: m.value
            }
        }
        return r
    }

    private fun safeChar(cp: Int): String = try {
        String(Character.toChars(cp))
    } catch (_: Exception) {
        ""
    }

    // ==================== 弹幕后处理：屏蔽词 + 繁简转换 ====================

    /** 按逗号/换行/分号拆分屏蔽关键词，忽略空白与大小写 */
    fun parseBlockWords(raw: String): List<String> = raw
        .split(Regex("[,，、;；\\n\\r]+"))
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }

    private var toSimplified: Transliterator? = null
    private var toTraditional: Transliterator? = null

    private fun makeTrans(vararg ids: String): Transliterator? {
        for (id in ids) {
            try { return Transliterator.getInstance(id) } catch (_: Exception) {}
        }
        return null
    }

    private fun transliterator(mode: Int): Transliterator? {
        if (mode == 1) {
            if (toSimplified == null) toSimplified = makeTrans("Hant-Hans", "Han-Simplified")
            return toSimplified
        }
        if (mode == 2) {
            if (toTraditional == null) toTraditional = makeTrans("Hans-Hant", "Han-Traditional")
            return toTraditional
        }
        return null
    }

    /**
     * 统一后处理：先按屏蔽词过滤，再按 convertMode 做繁简转换。
     * 0 不转换 / 1 转简体 / 2 转繁体；ICU 不可用时静默跳过转换。
     * 在 DanmakuView.setItems 之前调用，覆盖 B站 cid 弹幕与后续匹配弹幕。
     */
    fun postProcess(items: List<Item>, blockWords: String, convertMode: Int): List<Item> {
        val words = parseBlockWords(blockWords)
        val tr = transliterator(convertMode)
        if (words.isEmpty() && tr == null) return items
        val out = ArrayList<Item>(items.size)
        for (it in items) {
            val lower = it.text.lowercase()
            if (words.any { lower.contains(it) }) continue
            val text = if (tr != null) tr.transliterate(it.text) else it.text
            out.add(if (text == it.text) it else it.copy(text = text))
        }
        return out
    }
}
