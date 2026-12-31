package top.bilisync.clean

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/**
 * 夸克影视弹幕匹配：统一封装「弹弹play / 御坂自建源」与「B站登录搜索」两类源，
 * 对外提供一致的「搜索作品 → 选分集 → 拉弹幕」三段式接口，以及自动匹配 + 择优。
 *
 * 所有源最终映射到 [BiliDanmaku.Item] 交给 [DanmakuView] 渲染，渲染层零改动。
 * 所有方法均为阻塞网络调用，调用方需在 Dispatchers.IO 中执行。
 *
 * 自建源地址填到 `/api/v1/<Token>` 这一层，例如：
 *  http://192.168.5.10:7768/api/v1/lMypvXY1UVSHrbGH8yJh
 */
object DanmakuMatch {
    /** 统一弹幕源 */
    data class Source(val id: String, val name: String, val url: String = "") {
        val isBili: Boolean get() = id == "bili"
        /** 内置兜底源：爱奇艺 / 腾讯视频 / 人人，仅在第一级（B站+自建）无结果时启用 */
        val isBuiltin: Boolean get() = id == "iqiyi" || id == "tencent" || id == "renren"
    }

    /** 统一作品结果 */
    data class SearchHit(
        val sourceId: String,
        val sourceName: String,
        val animeId: String,
        val title: String,
        val subtitle: String,
        /** custom / bili_video / bili_season / iqiyi / tencent / renren */
        val kind: String
    )

    /** 统一分集结果：episodeId 对自建源是 episodeId，对 B站是 cid，对内置源是 tvid/vid/sid */
    data class EpisodeHit(
        val episodeId: String,
        val title: String,
        val index: Int = 0
    )

    /** 自动匹配结果 */
    data class AutoResult(
        val items: List<BiliDanmaku.Item>,
        val state: LocalStore.DanmakuMatchState,
        val sourceName: String,
        /** 片名相似度，用于二级择优（相似度优先，接近时比条数） */
        val sim: Double = 0.0,
        /** 来自用户上次手动选定的缓存（不再做「集数不匹配」提醒，尊重用户选择） */
        val fromCache: Boolean = false
    )

    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    /** 内置兜底源单独短超时，避免某个域名不通时拖垮整体 */
    private val fastClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private const val BILI_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    private const val CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    /** 内置兜底源（第一级 B站+自建均无结果时才用） */
    private val BUILTIN_SOURCES = listOf(
        Source("iqiyi", "爱奇艺"),
        Source("tencent", "腾讯视频"),
        Source("renren", "人人")
    )

    private fun get(url: String, cookie: String = "", referer: String = ""): JsonObject? = try {
        val req = Request.Builder().url(url)
            .header("User-Agent", BILI_UA)
            .apply {
                if (cookie.isNotEmpty()) header("Cookie", cookie)
                if (referer.isNotEmpty()) header("Referer", referer)
            }
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: return null
            if (!body.trimStart().startsWith("{")) return null
            gson.fromJson(body, JsonObject::class.java)
        }
    } catch (_: Exception) {
        null
    }

    private fun post(url: String, body: String): JsonObject? = try {
        val req = Request.Builder().url(url)
            .header("User-Agent", "BiliSync/1.0")
            .post(body.toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: return null
            if (!text.trimStart().startsWith("{")) return null
            gson.fromJson(text, JsonObject::class.java)
        }
    } catch (_: Exception) {
        null
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ---------- B站请求：buvid 指纹 + WBI 签名 + 风控重试 ----------

    /** WBI 混淆表（B 站前端固定常量） */
    private val WBI_TABLE = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52
    )

    /** 搜索接口遇到这些业务码说明是风控/限流，值得退避重试 */
    private val BILI_RISK_CODES = setOf(-412, -352, -509, -799, -504)

    @Volatile private var biliBuvid: String = ""
    @Volatile private var wbiMixin: String = ""
    @Volatile private var wbiKeyAt: Long = 0L

    private fun wbiEnc(s: String): String = URLEncoder.encode(s, "UTF-8")
        .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    /** 获取并缓存 buvid3/buvid4 指纹（匿名搜索也带上，显著降低 412 风控概率） */
    @Synchronized
    private fun ensureBiliBuvid(forceRefresh: Boolean = false): String {
        if (!forceRefresh && biliBuvid.isNotEmpty()) return biliBuvid
        try {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/frontend/finger/spi")
                .header("User-Agent", BILI_UA)
                .header("Referer", "https://www.bilibili.com/")
                .header("Origin", "https://www.bilibili.com")
                .header("Accept", "application/json, text/plain, */*")
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (text.trimStart().startsWith("{")) {
                    val d = parseJson(text)?.getAsJsonObject("data") ?: return@use
                    val b3 = str(d, "b_3")
                    val b4 = str(d, "b_4")
                    if (b3.isNotEmpty()) {
                        biliBuvid = if (b4.isNotEmpty()) "buvid3=$b3; buvid4=$b4" else "buvid3=$b3"
                    }
                }
            }
        } catch (_: Exception) {
        }
        return biliBuvid
    }

    /** 登录 cookie 补齐 buvid 指纹 */
    private fun withBuvid(cookie: String): String {
        if (cookie.contains("buvid3=")) return cookie
        val bv = ensureBiliBuvid()
        if (bv.isEmpty()) return cookie
        return if (cookie.isEmpty()) bv else "$cookie; $bv"
    }

    /** 取 WBI 混淆密钥（nav 的 wbi_img 派生，缓存 6 小时；拿不到时返回空串，退化为不带签名） */
    @Synchronized
    private fun wbiMixinKey(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh && wbiMixin.isNotEmpty() && now - wbiKeyAt < 6 * 3600_000L) return wbiMixin
        try {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/web-interface/nav")
                .header("User-Agent", BILI_UA)
                .header("Referer", "https://www.bilibili.com/")
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!text.trimStart().startsWith("{")) return@use
                val img = parseJson(text)?.getAsJsonObject("data")
                    ?.getAsJsonObject("wbi_img") ?: return@use
                val iu = str(img, "img_url").substringAfterLast('/').substringBeforeLast('.')
                val su = str(img, "sub_url").substringAfterLast('/').substringBeforeLast('.')
                val raw = iu + su
                if (raw.length >= 64) {
                    wbiMixin = buildString {
                        for (i in 0 until 32) append(raw[WBI_TABLE[i]])
                    }
                    wbiKeyAt = now
                }
            }
        } catch (_: Exception) {
        }
        return wbiMixin
    }

    /** 拼 WBI 签名 query（wts + 按键排序 + 过滤 !'()* + md5(query+mixinKey)） */
    private fun wbiQuery(params: List<Pair<String, String>>): String {
        val mixin = wbiMixinKey()
        val ps = params.map { (k, v) ->
            k to v.filter { it != '!' && it != '\'' && it != '(' && it != ')' && it != '*' }
        }.toMutableList()
        if (mixin.isNotEmpty()) ps.add("wts" to (System.currentTimeMillis() / 1000).toString())
        val q = ps.sortedBy { it.first }.joinToString("&") { "${wbiEnc(it.first)}=${wbiEnc(it.second)}" }
        if (mixin.isEmpty()) return q
        return "$q&w_rid=${md5(q + mixin)}"
    }

    /**
     * B 站搜索单类型请求：走带 WBI 签名的 wbi/search/type（旧 search/type 现在匿名基本必回 412），
     * 自动补 buvid 指纹；遇到 412 / -412 / -352 / -509 / -799 等风控限流时退避重试，
     * 第二次重试刷新 buvid，第三次刷新 WBI 密钥。
     * 返回 null 表示「请求失败（风控/网络）」，返回空列表表示「搜索成功但没有结果」。
     */
    private fun searchBiliType(c: Context, type: String, keyword: String): List<JsonObject>? {
        val cookie = withBuvid(BiliLogin.getCookie(c))
        for (attempt in 1..3) {
            if (attempt > 1) {
                try { Thread.sleep(350L * attempt) } catch (_: InterruptedException) { }
                if (attempt == 2) ensureBiliBuvid(true) else wbiMixinKey(true)
            }
            val q = wbiQuery(listOf("search_type" to type, "page" to "1", "keyword" to keyword))
            val root = try {
                val req = Request.Builder()
                    .url("https://api.bilibili.com/x/web-interface/wbi/search/type?$q")
                    .header("User-Agent", BILI_UA)
                    .header("Referer", "https://search.bilibili.com/")
                    .header("Origin", "https://www.bilibili.com")
                    .header("Accept", "application/json, text/plain, */*")
                    .apply { if (cookie.isNotEmpty()) header("Cookie", cookie) }
                    .build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (text.trimStart().startsWith("{")) parseJson(text) else null
                }
            } catch (_: Exception) {
                null
            }
            if (root != null) {
                val code = root.get("code")?.takeIf { it.isJsonPrimitive }?.asInt ?: -1
                if (code == 0) {
                    val arr = root.getAsJsonObject("data")?.getAsJsonArray("result")
                        ?: return emptyList()
                    val out = ArrayList<JsonObject>(arr.size())
                    for (el in arr) if (el.isJsonObject) out.add(el.asJsonObject)
                    return out
                }
                // 非风控类业务码（如无版权）说明请求本身是通的，只是没结果，不重试
                if (code !in BILI_RISK_CODES) return emptyList()
            }
        }
        return null
    }

    /** 通用原始请求（内置源用 fastClient + 自定义 header/POST/Referer），返回字符串 */
    private fun rawText(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        fast: Boolean = true
    ): String? = try {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            if (method == "POST" && body != null) post(body.toRequestBody(jsonMedia))
        }.build()
        (if (fast) fastClient else client).newCall(req).execute().use { resp ->
            resp.body?.string()
        }
    } catch (_: Exception) {
        null
    }

    /** 通用原始请求，返回字节（爱奇艺弹幕是 zlib 压缩的 XML） */
    private fun rawBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? = try {
        val req = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        fastClient.newCall(req).execute().use { resp -> resp.body?.bytes() }
    } catch (_: Exception) {
        null
    }

    /** zlib 解压（爱奇艺 .z 弹幕分片） */
    private fun inflate(data: ByteArray): String = try {
        val inf = Inflater()
        inf.setInput(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        inf.end()
        String(out.toByteArray(), Charsets.UTF_8)
    } catch (_: Exception) {
        String(data, Charsets.UTF_8)
    }

    private fun md5(s: String): String {
        val b = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return b.joinToString("") { "%02x".format(it) }
    }

    /** 已启用的弹幕源列表（内置 B站登录搜索 + 自建源 + 内置兜底源），用于搜索页的源标签 */
    fun enabledSources(c: Context): List<Source> {
        val out = ArrayList<Source>()
        if (LocalStore.biliSearchDanmaku(c)) out.add(Source("bili", "B站搜索"))
        LocalStore.danmakuSources(c).filter { it.enabled }.forEach {
            out.add(Source(it.id, it.name, it.url.trim().trimEnd('/')))
        }
        out.addAll(BUILTIN_SOURCES)
        return out
    }

    // ==================== 统一三段式接口 ====================

    /** 搜索作品 */
    fun search(c: Context, source: Source, keyword: String): List<SearchHit> = when {
        source.isBili -> searchBili(c, keyword)
        source.isBuiltin -> searchBuiltin(source, keyword)
        else -> searchCustom(source, keyword)
    }

    /** 按作品查分集 */
    fun episodes(c: Context, source: Source, hit: SearchHit): List<EpisodeHit> = when {
        source.isBili -> episodesBili(c, hit)
        source.isBuiltin -> episodesBuiltin(source, hit)
        else -> episodesCustom(source, hit)
    }

    /** 拉某集弹幕 */
    fun comments(c: Context, source: Source, hit: SearchHit, ep: EpisodeHit): List<BiliDanmaku.Item> = when {
        source.isBili -> try {
            BiliDanmaku.fetch(ep.episodeId.toLongOrNull() ?: 0L, BiliLogin.getCookie(c))
        } catch (_: Exception) { emptyList() }
        source.isBuiltin -> commentsBuiltin(source, ep)
        else -> fetchCustomComments(source, ep.episodeId)
    }

    // ==================== 自建源（弹弹play / 御坂） ====================

    private fun searchCustom(source: Source, keyword: String): List<SearchHit> {
        val root = get("${source.url}/search/anime?keyword=${enc(keyword)}") ?: return emptyList()
        val arr = root.getAsJsonArray("animes") ?: return emptyList()
        val out = ArrayList<SearchHit>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.get("animeId")?.asString ?: continue
            val title = o.get("animeTitle")?.asString ?: continue
            val type = o.get("typeDescription")?.asString.orEmpty()
            val year = o.get("year")?.asInt ?: 0
            val epCount = o.get("episodeCount")?.asInt ?: 0
            val bits = ArrayList<String>()
            bits.add(source.name)
            if (type.isNotEmpty()) bits.add(type)
            if (epCount > 0) bits.add("$epCount 集")
            if (year > 0) bits.add("$year")
            out.add(SearchHit(source.id, source.name, id, title, bits.joinToString(" · "), "custom"))
        }
        return out
    }

    private fun episodesCustom(source: Source, hit: SearchHit): List<EpisodeHit> {
        val root = get("${source.url}/search/episodes?anime=${enc(hit.title)}")
            ?: return emptyList()
        val arr = root.getAsJsonArray("animes") ?: return emptyList()
        var best: JsonObject? = null
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            if (o.get("animeTitle")?.asString == hit.title) { best = o; break }
            if (best == null && o.has("episodes")) best = o
        }
        val eps = best?.getAsJsonArray("episodes") ?: return emptyList()
        val out = ArrayList<EpisodeHit>()
        for (el in eps) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.get("episodeId")?.asString ?: continue
            val idx = o.get("episodeIndex")?.asInt ?: (out.size + 1)
            val title = o.get("episodeTitle")?.asString ?: "第${idx}集"
            out.add(EpisodeHit(id, title, idx))
        }
        return out
    }

    private fun fetchCustomComments(source: Source, episodeId: String): List<BiliDanmaku.Item> {
        val root = get("${source.url}/comment/$episodeId?format=json") ?: return emptyList()
        val arr = root.getAsJsonArray("comments") ?: return emptyList()
        val out = ArrayList<BiliDanmaku.Item>(arr.size())
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val p = o.get("p")?.asString ?: continue
            val m = o.get("m")?.asString ?: continue
            val parts = p.split(',')
            val timeSec = parts.getOrNull(0)?.toDoubleOrNull() ?: continue
            val mode = parts.getOrNull(1)?.toIntOrNull() ?: 1
            val rgb = parts.getOrNull(2)?.toIntOrNull() ?: 0xFFFFFF
            if (m.isBlank()) continue
            out.add(BiliDanmaku.Item(
                (timeSec * 1000.0).toLong(),
                mode,
                0xFF000000.toInt() or (rgb and 0xFFFFFF),
                25,
                m.trim()
            ))
        }
        out.sortBy { it.timeMs }
        return out
    }

    /** 文件智能匹配：POST /match（fileName + fileSize），返回候选 episodeId */
    fun matchByFile(source: Source, fileName: String, fileSize: Long = 0L): List<Long> {
        val body = """{"fileName":"${jsonEscape(fileName)}","fileSize":$fileSize}"""
        val root = post("${source.url}/match", body) ?: return emptyList()
        if (root.get("isMatched")?.asBoolean != true) return emptyList()
        val arr = root.getAsJsonArray("matches") ?: return emptyList()
        val out = ArrayList<Long>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val ep = o.get("episodeId")?.asLong
                ?: o.getAsJsonObject("episode")?.get("episodeId")?.asLong
            if (ep != null) out.add(ep)
        }
        return out
    }

    private fun jsonEscape(s: String): String = buildString {
        for (ch in s) when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }

    // ==================== B站登录搜索（朋友端零配置兜底） ====================

    private fun searchBili(c: Context, keyword: String): List<SearchHit> {
        val hits = ArrayList<SearchHit>()
        // 1) 投稿视频
        searchBiliType(c, "video", keyword)?.let { arr ->
            for (o in arr) {
                val bv = str(o, "bvid")
                val cid = str(o, "cid")
                if (bv.isEmpty() || cid.isEmpty()) continue
                val title = stripEm(str(o, "title"))
                val author = str(o, "author")
                val dm = o.get("video_review")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val sub = buildString {
                    append("B站搜索 · UP投稿")
                    if (author.isNotEmpty()) append(" · $author")
                    if (dm > 0) append(" · $dm 弹幕")
                }
                hits.add(SearchHit("bili", "B站搜索", cid, title, sub, "bili_video"))
                if (hits.size >= 12) break
            }
        }
        // 2) 番剧 / 电影（media_bangumi / media_ft）
        for (st in listOf("media_bangumi", "media_ft")) {
            val arr = searchBiliType(c, st, keyword) ?: continue
            for (o in arr) {
                val sid = str(o, "season_id")
                if (sid.isEmpty()) continue
                val title = stripEm(str(o, "title"))
                val sub = "B站搜索 · ${if (st == "media_ft") "影视" else "番剧"}"
                hits.add(SearchHit("bili", "B站搜索", sid, title, sub, "bili_season"))
                if (hits.size >= 20) break
            }
        }
        return hits
    }

    private fun episodesBili(c: Context, hit: SearchHit): List<EpisodeHit> =
        if (hit.kind == "bili_video") {
            listOf(EpisodeHit(hit.animeId, "正片", 1))
        } else {
            val root = get(
                "https://api.bilibili.com/pgc/view/web/season?season_id=${hit.animeId}",
                withBuvid(BiliLogin.getCookie(c)), "https://www.bilibili.com/"
            ) ?: return emptyList()
            val arr = root.getAsJsonObject("result")?.getAsJsonArray("episodes") ?: return emptyList()
            val out = ArrayList<EpisodeHit>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val cid = o.get("cid")?.asString ?: continue
                val title = o.get("title")?.asString ?: "第${out.size + 1}集"
                out.add(EpisodeHit(cid, title, out.size + 1))
            }
            out
        }

    private fun stripEm(s: String): String = s.replace(Regex("<[^>]+>"), "").trim()

    // ==================== 内置兜底源：爱奇艺 / 腾讯视频 / 人人 ====================

    private fun searchBuiltin(source: Source, keyword: String): List<SearchHit> = when (source.id) {
        "iqiyi" -> searchIqiyi(keyword)
        "tencent" -> searchTencent(keyword)
        "renren" -> searchRenren(keyword)
        else -> emptyList()
    }

    private fun episodesBuiltin(source: Source, hit: SearchHit): List<EpisodeHit> = when (source.id) {
        "iqiyi" -> episodesIqiyi(hit)
        "tencent" -> episodesTencent(hit)
        "renren" -> episodesRenren(hit)
        else -> emptyList()
    }

    private fun commentsBuiltin(source: Source, ep: EpisodeHit): List<BiliDanmaku.Item> = when (source.id) {
        "iqiyi" -> commentsIqiyi(ep.episodeId)
        "tencent" -> commentsTencent(ep.episodeId)
        "renren" -> commentsRenren(ep.episodeId)
        else -> emptyList()
    }

    private fun parseJson(text: String?): JsonObject? = try {
        if (text.isNullOrBlank()) null
        else {
            val el = JsonParser.parseString(text)
            if (el.isJsonObject) el.asJsonObject else null
        }
    } catch (_: Exception) {
        null
    }

    private fun parseArr(text: String?): JsonArray? = try {
        if (text.isNullOrBlank()) null
        else {
            val el = JsonParser.parseString(text)
            if (el.isJsonArray) el.asJsonArray else null
        }
    } catch (_: Exception) {
        null
    }

    private fun str(o: JsonObject, key: String): String =
        o.get(key)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun parseP(p: String, text: String): BiliDanmaku.Item? {
        val parts = p.split(',')
        val timeSec = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
        val mode = parts.getOrNull(1)?.toIntOrNull() ?: 1
        val rgb = parts.getOrNull(2)?.toIntOrNull() ?: 0xFFFFFF
        if (text.isBlank()) return null
        return BiliDanmaku.Item(
            (timeSec * 1000.0).toLong(),
            mode,
            0xFF000000.toInt() or (rgb and 0xFFFFFF),
            parts.getOrNull(3)?.toIntOrNull() ?: 25,
            text.trim()
        )
    }

    // ---------- 爱奇艺 ----------

    private fun searchIqiyi(keyword: String): List<SearchHit> {
        val root = parseJson(rawText(
            "https://search.video.iqiyi.com/o?if=html5&key=${enc(keyword)}&pageNum=1&pageSize=10",
            headers = mapOf("User-Agent" to CHROME_UA)
        )) ?: return emptyList()
        val docs = root.getAsJsonObject("data")?.getAsJsonArray("docinfos") ?: return emptyList()
        val out = ArrayList<SearchHit>()
        for (el in docs) {
            if (!el.isJsonObject) continue
            val doc = el.asJsonObject.getAsJsonObject("albumDocInfo") ?: continue
            val id = str(doc, "albumId")
            val title = str(doc, "albumTitle")
            if (id.isEmpty() || title.isEmpty()) continue
            out.add(SearchHit("iqiyi", "爱奇艺", id, title, "爱奇艺 · 影视", "iqiyi"))
        }
        return out
    }

    private fun episodesIqiyi(hit: SearchHit): List<EpisodeHit> {
        val root = parseJson(rawText(
            "https://pcw-api.iqiyi.com/albums/album/avlistinfo?aid=${enc(hit.animeId)}&page=1&size=100",
            headers = mapOf("User-Agent" to CHROME_UA)
        )) ?: return emptyList()
        val eps = root.getAsJsonObject("data")?.getAsJsonArray("epsodelist") ?: return emptyList()
        val out = ArrayList<EpisodeHit>()
        for (el in eps) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val tvid = str(o, "tvId")
            if (tvid.isEmpty()) continue
            val idx = out.size + 1
            val title = str(o, "title").ifEmpty { "第${idx}集" }
            out.add(EpisodeHit(tvid, title, idx))
        }
        return out
    }

    private fun commentsIqiyi(tvid: String): List<BiliDanmaku.Item> {
        if (tvid.length < 4) return emptyList()
        val a = tvid.substring(tvid.length - 4, tvid.length - 2)
        val b = tvid.substring(tvid.length - 2)
        val headers = mapOf("User-Agent" to CHROME_UA, "Referer" to "https://www.iqiyi.com/")
        val out = ArrayList<BiliDanmaku.Item>()
        // 每个 _300_{page}.z 约 5 分钟，最多拉 45 片（约 3.75 小时），空片即停
        for (page in 1..45) {
            val bytes = rawBytes("https://cmts.iqiyi.com/bullet/$a/$b/${tvid}_300_$page.z", headers)
                ?: break
            val xml = inflate(bytes)
            if (!xml.contains("<bulletInfo>")) break
            out.addAll(parseIqiyiXml(xml))
        }
        out.sortBy { it.timeMs }
        return out
    }

    private fun parseIqiyiXml(xml: String): List<BiliDanmaku.Item> {
        val out = ArrayList<BiliDanmaku.Item>()
        val block = Regex("<bulletInfo>([\\s\\S]*?)</bulletInfo>")
        val tag = fun (s: String, name: String): String {
            val m = Regex("<$name>([\\s\\S]*?)</$name>").find(s) ?: return ""
            return m.groupValues[1].trim()
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
        }
        for (m in block.findAll(xml)) {
            val s = m.groupValues[1]
            val content = tag(s, "content")
            val showTime = tag(s, "showTime").toDoubleOrNull() ?: continue
            val colorHex = tag(s, "color")
            val rgb = colorHex.toIntOrNull(16) ?: 0xFFFFFF
            if (content.isBlank()) continue
            out.add(BiliDanmaku.Item(
                (showTime * 1000.0).toLong(),
                1,
                0xFF000000.toInt() or (rgb and 0xFFFFFF),
                25,
                content
            ))
        }
        return out
    }

    // ---------- 腾讯视频 ----------

    private fun tencentHeaders() = mapOf(
        "User-Agent" to CHROME_UA,
        "Content-Type" to "application/json",
        "Origin" to "https://v.qq.com",
        "Referer" to "https://v.qq.com/"
    )

    private fun searchTencent(keyword: String): List<SearchHit> {
        val body = """{"version":"25071701","clientType":1,"filterValue":"","uuid":"0379274D-05A0-4EB6-A89C-878C9A460426","query":"${jsonEscape(keyword)}","retry":0,"pagenum":0,"isPrefetch":true,"pagesize":30,"queryFrom":0,"searchDatakey":"","transInfo":"","isneedQc":true,"preQid":"","adClientInfo":"","extraInfo":{"multi_terminal_pc":"1","themeType":"1","sugRelatedIds":"{}","appVersion":""}}"""
        val root = parseJson(rawText(
            "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2",
            method = "POST", body = body, headers = tencentHeaders()
        )) ?: return emptyList()
        val data = root.getAsJsonObject("data") ?: return emptyList()
        var items = data.getAsJsonObject("normalList")?.getAsJsonArray("itemList")
        val boxes = data.getAsJsonArray("areaBoxList")
        if (boxes != null) for (box in boxes) {
            if (box.isJsonObject && str(box.asJsonObject, "boxId") == "MainNeed") {
                items = box.asJsonObject.getAsJsonArray("itemList")
                break
            }
        }
        if (items == null) return emptyList()
        val out = ArrayList<SearchHit>()
        for (el in items) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val vi = o.getAsJsonObject("videoInfo") ?: continue
            val doc = o.getAsJsonObject("doc") ?: continue
            val cid = str(doc, "id")
            val title = stripEm(str(vi, "title"))
            if (cid.isEmpty() || title.isEmpty()) continue
            // 只收腾讯自有版权（playSites 含 qq 或 episodeSites 非空），过滤外站聚合/预告
            val sites = vi.getAsJsonArray("playSites")
            val hasQq = sites?.any { it.isJsonObject && str(it.asJsonObject, "enName") == "qq" } == true
            val eps = vi.getAsJsonArray("episodeSites")
            if (!hasQq && (eps == null || eps.size() == 0)) continue
            val typeName = str(vi, "typeName").ifEmpty { "腾讯视频" }
            val year = str(vi, "year")
            val sub = buildString {
                append("腾讯视频 · $typeName")
                if (year.isNotEmpty() && year != "0") append(" · $year")
            }
            out.add(SearchHit("tencent", "腾讯视频", cid, title, sub, "tencent"))
        }
        return out
    }

    private fun episodesTencent(hit: SearchHit): List<EpisodeHit> {
        val body = """{"has_cache":1,"pageParams":{"cid":"${jsonEscape(hit.animeId)}","lid":"0","vid":"","req_from":"web_mobile","page_type":"detail_operation","page_id":"vsite_episode_list","id_type":"1","page_size":"100","page_context":""}}"""
        val root = parseJson(rawText(
            "https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vversion_name=8.2.96&vversion_platform=2",
            method = "POST", body = body, headers = tencentHeaders()
        )) ?: return emptyList()
        val mld = root.getAsJsonObject("data")?.getAsJsonArray("module_list_datas") ?: return emptyList()
        val first = mld.firstOrNull()?.asJsonObject?.getAsJsonArray("module_datas")?.firstOrNull() ?: return emptyList()
        val datas = first.asJsonObject.getAsJsonObject("item_data_lists")?.getAsJsonArray("item_datas") ?: return emptyList()
        val out = ArrayList<EpisodeHit>()
        val seen = HashSet<String>()
        for (el in datas) {
            if (!el.isJsonObject) continue
            val p = el.asJsonObject.getAsJsonObject("item_params") ?: continue
            val vid = str(p, "vid")
            if (vid.isEmpty() || !seen.add(vid)) continue
            if (str(p, "is_trailer") == "1") continue
            val idx = out.size + 1
            val title = str(p, "play_title").ifEmpty { "第${idx}集" }
            out.add(EpisodeHit(vid, title, idx))
        }
        return out
    }

    private fun commentsTencent(vid: String): List<BiliDanmaku.Item> {
        val h = mapOf("User-Agent" to CHROME_UA, "Origin" to "https://v.qq.com", "Referer" to "https://v.qq.com/")
        val base = parseJson(rawText("https://dm.video.qq.com/barrage/base/$vid", headers = h)) ?: return emptyList()
        val idx = base.getAsJsonObject("segment_index") ?: return emptyList()
        val names = ArrayList<String>()
        for (el in idx.entrySet()) {
            if (el.value.isJsonObject) {
                val n = str(el.value.asJsonObject, "segment_name")
                if (n.isNotEmpty()) names.add(n)
            }
        }
        if (names.isEmpty()) return emptyList()
        val out = ArrayList<BiliDanmaku.Item>()
        // 每个分片 30 秒，最多拉 120 片（约 60 分钟），并发 4 路
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = names.take(120).map { seg ->
                pool.submit(Callable {
                    val root = parseJson(rawText("https://dm.video.qq.com/barrage/segment/$vid/$seg", headers = h))
                        ?: return@Callable emptyList<BiliDanmaku.Item>()
                    val list = root.getAsJsonArray("barrage_list") ?: return@Callable emptyList<BiliDanmaku.Item>()
                    val items = ArrayList<BiliDanmaku.Item>()
                    for (el in list) {
                        if (!el.isJsonObject) continue
                        val o = el.asJsonObject
                        val text = str(o, "content")
                        val timeSec = str(o, "time_offset").toDoubleOrNull()?.div(1000.0) ?: continue
                        if (text.isBlank()) continue
                        val style = parseJson(str(o, "content_style"))
                        val colorHex = style?.let {
                            val c = str(it, "color")
                            if (c.isNotEmpty()) c else it.getAsJsonArray("gradient_colors")?.firstOrNull()?.asString.orEmpty()
                        }
                        val rgb = colorHex?.removePrefix("#")?.toIntOrNull(16) ?: 0xFFFFFF
                        items.add(BiliDanmaku.Item((timeSec * 1000.0).toLong(), 1,
                            0xFF000000.toInt() or (rgb and 0xFFFFFF), 25, text.trim()))
                    }
                    items
                })
            }
            for (f in futures) out.addAll(f.get(8, TimeUnit.SECONDS))
        } catch (_: Exception) {
            // 部分分片失败不影响已取到的弹幕
        } finally {
            pool.shutdownNow()
        }
        out.sortBy { it.timeMs }
        return out
    }

    // ---------- 人人 ----------

    private const val RR_SALT = "cf65GPholnICgyw1xbrpA79XVkizOdMq"

    private fun rrHeaders(path: String, params: Map<String, String>, ts: Long): Map<String, String> {
        val kv = params.toSortedMap().entries.joinToString("") { "${it.key}${it.value}" }
        val sign = md5("$path" + "t$ts" + kv + RR_SALT)
        return mapOf(
            "User-Agent" to "okhttp/3.12.13",
            "clientVersion" to "1.2.2",
            "p" to "Android",
            "deviceid" to "tWEtIN7JG2DTDkBBigvj6A%3D%3D",
            "token" to "",
            "aliid" to "aYN4D0XfSREDAJaw3UAjG33K",
            "umid" to "",
            "clienttype" to "android_qwtv_RRSP",
            "pkt" to "rrmj",
            "t" to ts.toString(),
            "sign" to sign,
            "isAgree" to "1",
            "et" to "2"
        )
    }

    private fun searchRenren(keyword: String): List<SearchHit> {
        val params = mapOf("searchWord" to keyword, "num" to "30", "searchNext" to "", "well" to "match")
        val ts = System.currentTimeMillis()
        val path = "/qwtv/search"
        val q = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val root = parseJson(rawText("https://api.gorafie.com$path?$q", headers = rrHeaders(path, params, ts)))
            ?: return emptyList()
        val arr = root.getAsJsonArray("data") ?: return emptyList()
        val out = ArrayList<SearchHit>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = str(o, "id")
            val title = str(o, "title")
            if (id.isEmpty() || title.isEmpty()) continue
            val classify = str(o, "classify").ifEmpty { "人人" }
            val year = str(o, "year")
            val sub = buildString {
                append("人人 · $classify")
                if (year.isNotEmpty()) append(" · $year")
            }
            out.add(SearchHit("renren", "人人", id, title, sub, "renren"))
        }
        return out
    }

    private fun episodesRenren(hit: SearchHit): List<EpisodeHit> {
        val params = mapOf("isAgeLimit" to "false", "seriesId" to hit.animeId, "episodeId" to "",
            "clarity" to "HD", "caption" to "0", "hevcOpen" to "1")
        val ts = System.currentTimeMillis()
        val path = "/qwtv/drama/details"
        val q = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val root = parseJson(rawText("https://api.gorafie.com$path?$q", headers = rrHeaders(path, params, ts)))
            ?: return emptyList()
        val eps = root.getAsJsonObject("data")?.getAsJsonArray("episodeList") ?: return emptyList()
        val out = ArrayList<EpisodeHit>()
        for (el in eps) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val sid = str(o, "sid")
            if (sid.isEmpty()) continue
            val idx = out.size + 1
            val title = str(o, "title").ifEmpty { "第${str(o, "episodeNo").ifEmpty { idx.toString() }}集" }
            out.add(EpisodeHit(sid, title, idx))
        }
        return out
    }

    private fun commentsRenren(sid: String): List<BiliDanmaku.Item> {
        val ts = System.currentTimeMillis()
        val path = "/v1/produce/danmu/EPISODE/$sid"
        val h = rrHeaders(path, emptyMap(), ts).toMutableMap()
        // 弹幕正文 sign 只含 path + t + salt，不含参数
        h["sign"] = md5("$path" + "t$ts" + RR_SALT)
        val arr = parseArr(rawText("https://static-dm.qwdjapp.com$path", headers = h)) ?: return emptyList()
        val out = ArrayList<BiliDanmaku.Item>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val text = str(o, "d")
            val p = str(o, "p")
            if (p.isEmpty()) continue
            // 人人 p: "8.000,1,25,16777215,..." → 转成弹幕通用 p "time,mode,color,size"
            val parts = p.split(',')
            val normP = listOfNotNull(
                parts.getOrNull(0), "1", parts.getOrNull(3) ?: "16777215", parts.getOrNull(2) ?: "25"
            ).joinToString(",")
            parseP(normP, text)?.let { out.add(it) }
        }
        out.sortBy { it.timeMs }
        return out
    }

    // ==================== 自动匹配 + 择优 ====================

    /**
     * 自动匹配当前夸克片源的弹幕（两级择优）：
     *  - 缓存命中：直接按缓存的 sourceId + episodeId 拉弹幕，零搜索。
     *  - 第一级（B站 + 自建源）：各自按片名/集号匹配并校验；B站 ≥ 自建源 → B站，否则取条数最多。
     *  - 第二级（爱奇艺/腾讯/人人）：仅当第一级完全无结果时并发兜底；片名相似度优先
     *    （相似度差 ≥ 0.1 选更像的），接近时才比条数。
     */
    fun autoMatch(
        c: Context,
        title: String,
        pagePart: String,
        pageIndex: Int,
        durationSec: Int
    ): AutoResult? {
        val keyTitle = title.ifBlank { pagePart }
        val keyword = cleanKeyword(if (keyTitle.length >= 2) keyTitle else pagePart)
        if (keyword.length < 2) return null
        val epNo = extractEpisodeNo(pagePart) ?: extractEpisodeNo(keyTitle) ?: pageIndex
        val sources = enabledSources(c)
        if (sources.isEmpty()) return null

        // 1) 命中缓存的手动/上次匹配 → 直接按缓存的 episodeId 拉弹幕，零搜索
        LocalStore.danmakuMatchState(c, title, pageIndex, pagePart)?.let { cached ->
            val src = sources.firstOrNull { it.id == cached.sourceId } ?: return null
            val kind = when {
                src.isBili -> "bili_video"
                src.isBuiltin -> src.id
                else -> "custom"
            }
            val hit = SearchHit(src.id, src.name, cached.animeId, cached.animeTitle, "", kind)
            val items = applyOffset(
                comments(c, src, hit, EpisodeHit(cached.episodeId, cached.episodeTitle)),
                cached.offsetSec
            )
            if (items.isNotEmpty()) return AutoResult(items, cached, "${src.name} · ${cached.episodeTitle}", fromCache = true)
        }

        // 2) 第一级：B站 + 自建源，择优
        val tier1 = sources.filter { !it.isBuiltin }
        val t1 = ArrayList<AutoResult>()
        for (src in tier1) {
            matchOne(c, src, keyword, epNo, durationSec)?.let { t1.add(it) }
        }
        if (t1.isNotEmpty()) {
            val bili = t1.firstOrNull { it.state.sourceId == "bili" }
            val others = t1.filter { it.state.sourceId != "bili" }
            val bestOther = others.maxByOrNull { it.items.size }
            return when {
                bili == null -> bestOther
                bestOther == null -> bili
                bili.items.size >= bestOther.items.size -> bili
                else -> bestOther
            }
        }

        // 3) 第二级：内置兜底源并发跑，相似度优先、接近时比条数
        val tier2 = sources.filter { it.isBuiltin }
        if (tier2.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(tier2.size.coerceAtMost(3))
        try {
            val futures = tier2.map { src ->
                pool.submit(Callable { matchOne(c, src, keyword, epNo, durationSec) })
            }
            val t2 = ArrayList<AutoResult>()
            for (f in futures) {
                try { f.get(12, TimeUnit.SECONDS)?.let { t2.add(it) } } catch (_: Exception) { }
            }
            if (t2.isEmpty()) return null
            return t2.maxWith(Comparator { a, b ->
                when {
                    a.sim - b.sim >= 0.1 -> -1   // a 明显更像 → a 胜
                    b.sim - a.sim >= 0.1 -> 1    // b 明显更像 → b 胜
                    else -> a.items.size.compareTo(b.items.size) // 接近时比条数
                }
            })
        } finally {
            pool.shutdownNow()
        }
    }

    /** 单个源走完整三段式 + 相似度/集号/时长校验 */
    private fun matchOne(
        c: Context,
        src: Source,
        keyword: String,
        epNo: Int,
        durationSec: Int
    ): AutoResult? {
        val hits = search(c, src, keyword)
        if (hits.isEmpty()) return null
        val bestHit = hits.maxByOrNull { similarity(keyword, it.title) } ?: return null
        val sim = similarity(keyword, bestHit.title)
        if (sim < 0.32) return null // 校验：片名都不像，直接淘汰
        val eps = episodes(c, src, bestHit)
        if (eps.isEmpty()) return null
        // 集号对齐：优先按提取到的集号，其次按 index，最后回退第一集（仅单集时）
        val ep = eps.firstOrNull { it.index == epNo }
            ?: eps.firstOrNull { extractEpisodeNo(it.title) == epNo }
            ?: if (eps.size == 1) eps[0] else null
            ?: return null
        val items = comments(c, src, bestHit, ep)
        if (items.isEmpty()) return null
        // 时长校验：若弹幕时间明显超出本集时长太多，判为配错
        if (durationSec > 60) {
            val maxDmSec = items.maxOfOrNull { it.timeMs } ?: 0L
            if (maxDmSec > durationSec * 1000L * 1.5 + 120_000L) return null
        }
        val st = LocalStore.DanmakuMatchState(
            sourceId = src.id, animeId = bestHit.animeId, animeTitle = bestHit.title,
            episodeId = ep.episodeId, episodeTitle = ep.title, offsetSec = 0
        )
        return AutoResult(items, st, "${src.name} · ${ep.title}", sim)
    }

    // ==================== 工具 ====================

    private val noiseTokens = listOf(
        "1080p", "720p", "2160p", "4k", "WEB-DL", "WEBRip", "BluRay", "BDRip", "H.264", "H.265",
        "x264", "x265", "HEVC", "AVC", "AAC", "FLAC", "DTS", "10bit", "8bit", "HDR", "DV",
        "CHS", "CHT", "GB", "BIG5", "国配", "中字", "双语", "无水印", "高清", "超清", "全集"
    )

    /** 清洗文件名，提取用于搜索的片名（不含扩展名、分辨率、字幕组、集号） */
    fun cleanKeyword(raw: String): String {
        var s = raw.substringAfterLast('/').substringAfterLast('\\')
        s = s.replace(Regex("\\.[A-Za-z0-9]{2,4}$"), "")
        s = s.replace(Regex("\\[[^\\]]*\\]"), " ")
        s = s.replace(Regex("(?i)[Ss]\\d{1,2}[Ee]\\d{1,3}"), " ")
        s = s.replace(Regex("第\\s*\\d+\\s*[集话回期]"), " ")
        s = s.replace(Regex("(?i)\\bEP?\\s*\\d{1,3}\\b"), " ")
        s = s.replace(Regex("(?i)[._\\-\\s]\\d{1,3}[._\\-\\s]*(?=\\.[A-Za-z0-9]{2,4}|$)"), " ")
        for (t in noiseTokens) s = s.replace(Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(t)}(?![A-Za-z0-9])"), " ")
        return s.replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim()
    }

    /** 提取集号（1-based） */
    fun extractEpisodeNo(raw: String): Int? {
        val s = raw.substringAfterLast('/').substringAfterLast('\\')
        Regex("(?i)[Ss]\\d{1,2}[Ee](\\d{1,3})").find(s)?.let { return it.groupValues[1].toIntOrNull() }
        Regex("第\\s*(\\d+)\\s*[集话回期]").find(s)?.let { return it.groupValues[1].toIntOrNull() }
        Regex("(?i)\\bEP?\\s*(\\d{1,3})\\b").find(s)?.let { return it.groupValues[1].toIntOrNull() }
        Regex("[._\\-\\s](\\d{2,3})[._\\-\\s]*(?:\\.[A-Za-z0-9]{2,4}|$)").find(s)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        return null
    }

    /** 自动匹配到的弹幕集数与当前视频可能不是同一集时的提示文案（保守：只在双方都能可靠解析出集号
     *  且明确不相等时才提示；「第1话 / 01 / 第一集」这类写法差异不会误报） */
    fun episodeMismatch(pageIndex: Int, pagePart: String, title: String, episodeTitle: String): String? {
        val want = extractEpisodeNo(pagePart) ?: extractEpisodeNo(title) ?: pageIndex
        val got = extractEpisodeNo(episodeTitle) ?: return null
        if (got != want) return "匹配到的弹幕是「${episodeTitle}」，可能不是当前这一集，可在弹幕面板手动选集"
        return null
    }

    /** 时间偏移（秒）应用到弹幕 */
    fun applyOffset(items: List<BiliDanmaku.Item>, offsetSec: Int): List<BiliDanmaku.Item> {
        if (offsetSec == 0) return items
        val delta = offsetSec * 1000L
        return items.map { it.copy(timeMs = (it.timeMs + delta).coerceAtLeast(0L)) }
    }

    /** 标题相似度（0~1） */
    fun similarity(a: String, b: String): Double {
        val na = norm(a); val nb = norm(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        if (na.contains(nb) || nb.contains(na)) return 0.85
        val ga = bigrams(na); val gb = bigrams(nb)
        if (ga.isEmpty() || gb.isEmpty()) return 0.0
        return 2.0 * ga.count { it in gb } / (ga.size + gb.size)
    }

    private fun norm(s: String): String = s.lowercase()
        .replace(Regex("[\\s，。·・\\-_()（）\\[\\]【】《》]+"), "")
        .replace(Regex("(第\\d+集|全集|正片|预告|花絮)"), "")

    private fun bigrams(s: String): Set<String> {
        if (s.length < 2) return setOf(s)
        val out = HashSet<String>()
        for (i in 0 until s.length - 1) out.add(s.substring(i, i + 2))
        return out
    }
}
