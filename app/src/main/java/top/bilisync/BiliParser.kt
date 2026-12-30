package top.bilisync.clean

import com.google.gson.Gson
import com.google.gson.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * B 站解析：分享文案 -> BV 号 -> cid/分P -> 播放直链。
 * 未登录：单文件 MP4（platform=html5&fnval=3，免合流，最高 720P）。
 * 登录带 SESSDATA：DASH 音视频分轨（fnval=16），可选 1080P / 1080P+ / 4K，
 * 由 ExoPlayer 用 MergingMediaSource 合并播放。
 */
object BiliParser {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    /** 播放地址连通性探测专用：短超时，逐个候选并发探测，谁先 200/206 就用谁 */
    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val gson = Gson()
    private val bvPattern = Pattern.compile("BV[0-9A-Za-z]{10}")
    private val avPattern = Pattern.compile("av(\\d+)")
    private val shortPattern = Pattern.compile("(?:(?:https?:)?//)?(?:b23\\.tv|bili2233\\.cn)/[0-9A-Za-z]+")
    private val pagePattern = Pattern.compile("[?&]p=(\\d+)")

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val REFERER = "https://www.bilibili.com/"

    /** 设备指纹 cookie（buvid3/buvid4）：缺失时 B 站接口容易直接返回 412 反爬 HTML 页 */
    @Volatile private var buvidCookie: String = ""

    data class Page(val cid: Long, val page: Int, val part: String, val duration: Int)
    /** 视频合集（ugc_season）单集：每集是独立 BV 号，与分P（同一 BV 下多个 cid）不同 */
    data class SeasonEpisode(
        val bvid: String,
        val cid: Long,
        val title: String,
        val part: String,
        val duration: Int,
        val index: Int
    )
    data class SubtitleTrack(val lan: String, val lanDoc: String, val url: String)
    data class SubtitleCue(val from: Double, val to: Double, val content: String)
    data class Result(
        val bvid: String,
        val cid: Long,
        val title: String,
        val pages: List<Page>,
        val playUrl: String,          // 单文件 MP4（非 DASH 时有效）
        val videoUrl: String?,        // DASH 视频轨
        val audioUrl: String?,        // DASH 音频轨
        val isDash: Boolean,
        val quality: Int,
        val acceptQuality: List<Int>,
        val cover: String = "",
        val owner: String = "",
        val durationSec: Int = 0,
        /** 片源类型："bili"=B 站，"quark"=夸克网盘私有文件（同一播放/同步链路复用） */
        val sourceKind: String = "bili",
        /** 夸克文件 fid（sourceKind="quark" 时用于房间片源标识 quark|<fid>） */
        val sourceFid: String = "",
        /** 片源专属请求头：夸克私有文件需要 Cookie + pan.quark.cn Referer + 客户端 UA */
        val httpCookie: String = "",
        val httpReferrer: String = "",
        val httpUserAgent: String = "",
        /** 夸克同目录匹配到的外挂字幕（fid / 原始文件名），为空表示没有 */
        val subFid: String = "",
        val subName: String = "",
        /** 夸克命中档位键（4k/2k/super/high/normal/low/raw）；B 站片源留空 */
        val quarkRes: String = "",
        /** 夸克该文件已就绪的档位键列表（含 raw 兜底），供画质面板与成员端显示 */
        val quarkAvail: List<String> = emptyList(),
        /** B 站视频合集（ugc_season）：合集标题；空表示无合集 */
        val seasonTitle: String = "",
        /** B 站视频合集选集列表；空表示无合集（合集中每集是独立 BV 号） */
        val seasonEpisodes: List<SeasonEpisode> = emptyList(),
        /** 当前 BV 在合集 seasonEpisodes 中的序号（1-based），0 表示不在合集内 */
        val seasonIndex: Int = 0
    ) {
        val displayTitle: String get() = title
        val isQuark: Boolean get() = sourceKind == "quark"
        /** 有选集可展示：多 P 或有合集 */
        val hasEpisodes: Boolean get() = pages.size > 1 || seasonEpisodes.isNotEmpty()
    }

    /** 画质档位 -> qn 值 */
    object Quality {
        const val Q360 = 16
        const val Q480 = 32
        const val Q720 = 64
        const val Q1080 = 80
        const val Q1080P = 112
        const val Q4K = 120
        fun name(q: Int) = when (q) {
            127 -> "8K"; 126 -> "杜比视界"; 120 -> "4K"; 116 -> "1080P60"; 112 -> "1080P+"
            80 -> "1080P"; 64 -> "720P"; 32 -> "480P"; 16 -> "360P"; else -> "q=$q"
        }
        /** 可选项：未登录最高 720P；登录非会员锁定 1080P；大会员解锁 1080P+/4K */
        fun options(loggedIn: Boolean, isVip: Boolean = false): List<Pair<Int, String>> {
            if (!loggedIn) return listOf(Q720 to "720P", Q480 to "480P", Q360 to "360P")
            val with1080 = listOf(Q1080 to "1080P", Q720 to "720P", Q480 to "480P", Q360 to "360P")
            return if (isVip) {
                listOf(Q4K to "4K", Q1080P to "1080P+", Q1080 to "1080P", Q720 to "720P")
            } else with1080
        }
        /** 当前账号允许的最高画质 */
        fun maxQn(loggedIn: Boolean, isVip: Boolean = false) =
            if (!loggedIn) Q720 else if (isVip) Q4K else Q1080
    }

    class ParseException(msg: String) : Exception(msg)

    /** 安全提取 BV 号（用于邀请链接，不抛异常） */
    fun extractBvidOrEmpty(input: String): String = try { extractBvid(input) } catch (_: Exception) { "" }

    /** 从链接里读取分 P 参数 ?p=N，取不到返回 1 */
    fun extractPage(input: String): Int =
        try {
            pagePattern.matcher(input).let { m -> if (m.find()) m.group(1)?.toIntOrNull() ?: 1 else 1 }
        } catch (_: Exception) { 1 }

    /** 从整段分享文案/短链/长链里解析出 BV 号 */
    fun extractBvid(input: String): String {
        val text = input.trim()
        bvPattern.matcher(text).let { if (it.find()) return it.group() }

        val shortMatcher = shortPattern.matcher(text)
        if (shortMatcher.find()) {
            var url = shortMatcher.group() ?: ""
            if (!url.startsWith("http")) url = "https://$url"
            // 1) GET 跟随重定向，从最终地址 / 响应体里找 BV
            try {
                val req = Request.Builder().url(url)
                    .header("User-Agent", UA).header("Referer", REFERER)
                    .get().build()
                client.newCall(req).execute().use { resp ->
                    val finalUrl = resp.request.url.toString()
                    bvPattern.matcher(finalUrl).let { if (it.find()) return it.group() }
                    avPattern.matcher(finalUrl).let { m ->
                        if (m.find()) return avToBv(m.group(1)?.toLongOrNull() ?: 0L)
                    }
                    val body = try { resp.body?.string() ?: "" } catch (_: Exception) { "" }
                    bvPattern.matcher(body).let { if (it.find()) return it.group() }
                }
            } catch (_: Exception) {
            }
            // 2) 兜底：HEAD 看 Location
            try {
                val noRedirect = OkHttpClient.Builder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(12, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .build()
                val req = Request.Builder().url(url).header("User-Agent", UA).head().build()
                noRedirect.newCall(req).execute().use { resp ->
                    val loc = resp.header("Location") ?: ""
                    bvPattern.matcher(loc).let { if (it.find()) return it.group() }
                    avPattern.matcher(loc).let { m -> if (m.find()) return avToBv(m.group(1)?.toLongOrNull() ?: 0L) }
                }
            } catch (_: Exception) {
            }
            throw ParseException("短链解析失败，请粘贴完整 B 站视频链接（含 BV 号）")
        }

        avPattern.matcher(text).let { if (it.find()) return avToBv(it.group(1)?.toLongOrNull() ?: 0L) }
        throw ParseException("没识别出 BV 号，请粘贴 B 站视频链接或分享文案")
    }

    private fun avToBv(aid: Long): String {
        val json = getJson("https://api.bilibili.com/x/web-interface/view?aid=$aid", "")
        return json.getAsJsonObject("data")?.get("bvid")?.asString
            ?: throw ParseException("av 号转换 BV 失败")
    }

    /** 主入口 */
    fun parse(input: String, pageIndex: Int = 1, qn: Int = Quality.Q720, cookie: String = "", maxAllowedQn: Int = Int.MAX_VALUE): Result {
        val effQn = minOf(qn, maxAllowedQn)
        val bvid = extractBvid(input)
        val view = getJson("https://api.bilibili.com/x/web-interface/view?bvid=$bvid", cookie)
        checkCode(view, "获取视频信息")
        val data = view.getAsJsonObject("data")
        val title = data.get("title")?.asString ?: bvid
        val pages = mutableListOf<Page>()
        data.getAsJsonArray("pages")?.forEach { el ->
            val p = el.asJsonObject
            pages.add(
                Page(
                    cid = p.get("cid").asLong,
                    page = p.get("page").asInt,
                    part = p.get("part")?.asString ?: "P${p.get("page").asInt}",
                    duration = p.get("duration")?.asInt ?: 0
                )
            )
        }
        if (pages.isEmpty()) {
            pages.add(Page(data.get("cid").asLong, 1, title, 0))
        }
        val chosen = pages.getOrNull(pageIndex - 1) ?: pages[0]
        val cover = data.get("pic")?.asString ?: ""
        val owner = data.getAsJsonObject("owner")?.get("name")?.asString ?: ""
        val durationSec = chosen.duration
        // 视频合集（ugc_season）：与分P不同，合集每集是独立 BV 号。仅当当前 BV 确实出现在合集里才启用。
        val (seasonTitle, seasonEpisodes, seasonIndex) = parseSeason(data, bvid)
        fun Result.withSeason() = copy(
            seasonTitle = seasonTitle,
            seasonEpisodes = seasonEpisodes,
            seasonIndex = seasonIndex
        )

        // 1080P 及以上只有 DASH 分轨接口（fnval=16）才给：单文件 durl 接口即使登录也最高 720P。
        // 所以请求 1080P 时先走 DASH；失败再退回单文件（至少能看 720P）。
        val loggedIn = cookie.contains("SESSDATA=")
        if (loggedIn && effQn >= Quality.Q1080) {
            try {
                return parseDash(bvid, chosen.cid, title, pages, effQn, cookie, cover, owner, durationSec).withSeason()
            } catch (_: Exception) {
                // DASH 不可用时继续尝试单文件接口
            }
        }
        // 优先单文件 MP4（durl，音视频合一）：mpv 单路播放最稳，避免 DASH 分轨在移动端硬解下不出画面。
        // 登录态用 PC 接口（带 Cookie，最高 1080P）；失败（多段分片/接口受限）再退回 DASH。
        try {
            return parseSingle(bvid, chosen.cid, title, pages, minOf(effQn, Quality.Q1080), cookie, cover, owner, durationSec).withSeason()
        } catch (e: Exception) {
            if (!loggedIn) throw e
        }
        return parseDash(bvid, chosen.cid, title, pages, effQn, cookie, cover, owner, durationSec).withSeason()
    }

    /** 解析 ugc_season 视频合集：返回 (合集标题, 选集列表, 当前 bvid 的 1-based 序号)；无合集/不在合集内返回空 */
    private fun parseSeason(data: JsonObject, currentBvid: String): Triple<String, List<SeasonEpisode>, Int> {
        val season = data.get("ugc_season")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return Triple("", emptyList(), 0)
        val seasonTitle = season.get("title")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val sections = season.get("sections")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return Triple(seasonTitle, emptyList(), 0)
        val episodes = ArrayList<SeasonEpisode>()
        var currentIndex = 0
        for (secEl in sections) {
            val epArr = secEl.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("episodes")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            for (epEl in epArr) {
                if (!epEl.isJsonObject) continue
                val ep = epEl.asJsonObject
                val bv = ep.get("bvid")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                if (bv.isBlank()) continue
                val pageObj = ep.get("page")?.takeIf { it.isJsonObject }?.asJsonObject
                val cid = (pageObj?.get("cid") ?: ep.get("cid"))?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
                val title = ep.get("title")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val part = pageObj?.get("part")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val duration = pageObj?.get("duration")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                val idx = episodes.size + 1
                episodes.add(SeasonEpisode(bv, cid, title, part, duration, idx))
                if (bv == currentBvid) currentIndex = idx
            }
        }
        // 当前视频不在合集内、或合集只有 1 集时，不启用合集选集
        if (currentIndex == 0 || episodes.size <= 1) return Triple("", emptyList(), 0)
        return Triple(seasonTitle, episodes, currentIndex)
    }

    /**
     * 切换分P专用：复用已有 pages 元数据（cid/标题/时长）只请求 playurl，
     * 不再重复请求 view 接口（view 被风控/超时会表现为「有一定概率无法解析分P」）。
     */
    fun parsePage(
        bvid: String, page: Page, pages: List<Page>, title: String,
        qn: Int = Quality.Q720, cookie: String = "", maxAllowedQn: Int = Int.MAX_VALUE,
        cover: String = "", owner: String = ""
    ): Result {
        val effQn = minOf(qn, maxAllowedQn)
        val durationSec = page.duration
        val loggedIn = cookie.contains("SESSDATA=")
        if (loggedIn && effQn >= Quality.Q1080) {
            try {
                return parseDash(bvid, page.cid, title, pages, effQn, cookie, cover, owner, durationSec)
            } catch (_: Exception) {
            }
        }
        try {
            return parseSingle(bvid, page.cid, title, pages, minOf(effQn, Quality.Q1080), cookie, cover, owner, durationSec)
        } catch (e: Exception) {
            if (!loggedIn) throw e
        }
        return parseDash(bvid, page.cid, title, pages, effQn, cookie, cover, owner, durationSec)
    }

    /** 获取字幕轨列表（B 站 CC / AI 字幕），返回 subtitle_url 已补全为 https 绝对地址 */
    fun fetchSubtitles(bvid: String, cid: Long, cookie: String): List<SubtitleTrack> {
        if (bvid.isBlank() || cid <= 0) return emptyList()
        return try {
            val j = getJson("https://api.bilibili.com/x/player/v2?bvid=$bvid&cid=$cid", cookie)
            if (j.get("code")?.asInt != 0) return emptyList()
            val arr = j.getAsJsonObject("data")?.getAsJsonObject("subtitle")?.getAsJsonArray("subtitles")
                ?: return emptyList()
            val out = ArrayList<SubtitleTrack>()
            var seen = HashSet<String>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val lan = o.get("lan")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                val doc = o.get("lan_doc")?.takeIf { it.isJsonPrimitive }?.asString ?: lan
                var u = o.get("subtitle_url")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                if (u.isBlank()) continue
                if (u.startsWith("//")) u = "https:$u"
                if (!u.startsWith("http")) continue
                if (seen.add(lan)) out.add(SubtitleTrack(lan, doc, u))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 拉取某条字幕轨的 JSON 时间轴并解析为 cues */
    fun fetchSubtitleCues(url: String): List<SubtitleCue> {
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", UA).header("Referer", REFERER).get().build()
            val body = client.newCall(req).execute().use { it.body?.string().orEmpty() }
            val obj = com.google.gson.JsonParser.parseString(body).asJsonObject
            val arr = obj.getAsJsonArray("body") ?: return emptyList()
            val out = ArrayList<SubtitleCue>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val o = el.asJsonObject
                val from = o.get("from")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
                val to = o.get("to")?.takeIf { it.isJsonPrimitive }?.asDouble ?: continue
                val content = o.get("content")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                if (content.isBlank() || to <= from) continue
                out.add(SubtitleCue(from, to, content))
            }
            out.sortBy { it.from }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 体验片：用 B 站搜索接口取第一个视频的 BV 号 */
    fun searchFirstVideo(keyword: String): String? {
        val url = "https://api.bilibili.com/x/web-interface/search/type?search_type=video&page=1&keyword=" +
            java.net.URLEncoder.encode(keyword, "UTF-8")
        val req = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
            .header("Referer", "https://search.bilibili.com/")
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: return null
            if (!body.trimStart().startsWith("{")) return null
            val json = gson.fromJson(body, JsonObject::class.java) ?: return null
            if (json.get("code")?.asInt != 0) return null
            val arr = json.getAsJsonObject("data")?.getAsJsonArray("result") ?: return null
            for (el in arr) {
                if (!el.isJsonObject) continue
                val bv = el.asJsonObject.get("bvid")?.asString ?: continue
                if (Regex("^BV[0-9A-Za-z]{10}$").matches(bv)) return bv
            }
        }
        return null
    }

    private fun parseSingle(
        bvid: String, cid: Long, title: String, pages: List<Page>, qn: Int, cookie: String,
        cover: String, owner: String, durationSec: Int
    ): Result {
        // 1) PC 接口：带 Cookie 可拿 1080P，返回音视频合一的 MP4（普通 CDN，非 PCDN）
        val pcQn = qn.coerceIn(Quality.Q360, Quality.Q1080)
        val pcUrl = "https://api.bilibili.com/x/player/playurl" +
            "?bvid=$bvid&cid=$cid&qn=$pcQn&fnval=1&fnver=0&fourk=1&platform=pc&high_quality=1"
        // 2) html5 兜底：未登录也能拿 720P MP4
        val html5Url = "https://api.bilibili.com/x/player/playurl" +
            "?bvid=$bvid&cid=$cid&qn=${minOf(Quality.Q720, qn)}&fnval=3&fnver=0&platform=html5&high_quality=1"
        var lastErr: Exception? = null
        val attempts = ArrayList<Pair<String, String>>()
        attempts.add(pcUrl to cookie)
        attempts.add(html5Url to "")
        for ((url, ck) in attempts) {
            try {
                val play = getJson(url, ck)
                checkCode(play, "获取播放直链")
                val pdata = play.getAsJsonObject("data") ?: continue
                val durl = pdata.getAsJsonArray("durl") ?: continue
                if (durl.size() == 0) continue
                // 多段分片（长视频/高画质）在 mpv 里无法无损拼接，交给 DASH 播放
                if (durl.size() > 1 && cookie.isNotEmpty()) throw ParseException("单文件多段分片")
                val first = durl[0].asJsonObject
                // 主地址经常是 PCDN 边缘节点（dvh*.edge.mountaintoys.cn:4483），手机网络下载会卡死一直缓冲；
                // 从 url + backup_url 里挑普通 CDN（*.bilivideo.com）优先
                val cands = ArrayList<String>()
                val direct = first.get("url")?.asString
                if (!direct.isNullOrEmpty()) cands.add(direct)
                val backups = first.getAsJsonArray("backup_url") ?: first.getAsJsonArray("backupUrl")
                backups?.forEach { el ->
                    val u = (el as? com.google.gson.JsonPrimitive)?.asString
                    if (!u.isNullOrEmpty()) cands.add(u)
                }
                if (cands.isEmpty()) continue
                // 做一次真实连通性探测：全都连得上优先普通 CDN；若都探测失败退回原候选（仍有一线机会）
                val chosen = pickReachable(cands).ifEmpty { pickBestCandidate(cands) }
                if (chosen.isEmpty()) continue
                val quality = pdata.get("quality")?.asInt ?: pcQn
                val accept = pdata.getAsJsonArray("accept_quality")?.map { it.asInt }
                    ?: listOf(64, 32, 16)
                return Result(bvid, cid, title, pages, chosen, null, null, false, quality, accept, cover, owner, durationSec)
            } catch (e: ParseException) {
                if (e.message == "单文件多段分片") throw e
                lastErr = e
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: ParseException("没有拿到直链（可能需要登录或该视频限制）")
    }

    private fun parseDash(
        bvid: String, cid: Long, title: String, pages: List<Page>, qn: Int, cookie: String,
        cover: String, owner: String, durationSec: Int
    ): Result {
        // fnval=16 为 DASH；4K（qn>=120）还需叠加 128 才会返回 4K 轨
        lastProbeInfo = ""
        val fnval = if (qn >= Quality.Q4K) 144 else 16
        var accept = listOf(80, 64, 32, 16)
        var fallbackTrack: JsonObject? = null
        var fallbackVUrl = ""
        var fallbackQuality = qn
        var fallbackAudio = ""
        var lastError: Exception? = null

        // B 站对部分网络/登录态只把 DASH 地址调度到 PCDN 边缘节点（*.mcdn.bilivideo.cn:8082 /
        // *.edge.mountaintoys.cn 等）：手机网络下要么连不上、要么数据损坏，表现为黑屏或长时间缓冲。
        // 同一参数重试 playurl 会换一批 CDN 调度（实测常能拿到 upos / bilivideo.com 普通 CDN），
        // 所以这里最多试 3 轮：拿到「普通 CDN 且探测可达」的地址才用；全都只有 PCDN 时才退回 PCDN。
        for (attempt in 0..2) {
            try {
                val play = getJson(
                    "https://api.bilibili.com/x/player/playurl" +
                        "?bvid=$bvid&cid=$cid&qn=$qn&fnval=$fnval&fnver=0&fourk=1&platform=pc&high_quality=1", cookie
                )
                checkCode(play, "获取 DASH 播放地址")
                val pdata = play.getAsJsonObject("data")
                accept = pdata.getAsJsonArray("accept_quality")?.map { it.asInt } ?: accept
                val dash = pdata.getAsJsonObject("dash")
                    ?: return parseSingle(bvid, cid, title, pages, qn, cookie, cover, owner, durationSec)
                val videos = dash.getAsJsonArray("video")?.mapNotNull { it.takeIf { v -> v.isJsonObject }?.asJsonObject }
                if (videos.isNullOrEmpty()) throw ParseException("DASH 无视频轨")

                // 候选轨排序：只考虑 id <= 请求画质；同画质优先 H.264（avc1）兼容性更好
                val orderedTracks = videos
                    .filter { (it.get("id")?.asInt ?: 0) <= qn }
                    .sortedWith(
                        compareByDescending<JsonObject> { it.get("id")?.asInt ?: 0 }
                            .thenBy { if (it.get("codecs")?.asString?.startsWith("avc1") == true) 0 else 1 }
                    )
                    .ifEmpty { videos.sortedByDescending { it.get("id")?.asInt ?: 0 } }

                var pcdnTrack: JsonObject? = null
                var pcdnUrl = ""
                for (t in orderedTracks.take(4)) {
                    val u = pickReachable(trackCandidates(t))
                    if (u.isEmpty()) continue
                    if (!isPcdnUrl(u)) {
                        // 拿到普通 CDN 且探测可达：直接用这一轨
                        val aUrl = pickAudioBest(dash.getAsJsonArray("audio"))
                        val quality = t.get("id")?.asInt ?: pdata.get("quality")?.asInt ?: qn
                        probeInfo("attempt=$attempt pick ${hostOf(u)} q=$quality audio=${hostOf(aUrl)}")
                        return Result(bvid, cid, title, pages, "", u, aUrl.ifEmpty { null }, true, quality, accept, cover, owner, durationSec)
                    }
                    if (pcdnUrl.isEmpty()) {
                        pcdnTrack = t
                        pcdnUrl = u
                    }
                }
                // 本轮只找到 PCDN 地址：记下来当兜底，继续下一轮换调度
                if (pcdnUrl.isNotEmpty() && fallbackVUrl.isEmpty()) {
                    fallbackTrack = pcdnTrack
                    fallbackVUrl = pcdnUrl
                    fallbackQuality = pcdnTrack?.get("id")?.asInt ?: qn
                    fallbackAudio = pickAudioBest(dash.getAsJsonArray("audio"))
                }
            } catch (e: Exception) {
                lastError = e
            }
        }

        // 3 轮都没拿到普通 CDN：退回探测通过的 PCDN 地址（总比黑屏/无法播好）
        if (fallbackTrack != null && fallbackVUrl.isNotEmpty()) {
            probeInfo("all attempts pcdn, use ${hostOf(fallbackVUrl)}")
            return Result(bvid, cid, title, pages, "", fallbackVUrl, fallbackAudio.ifEmpty { null }, true,
                fallbackQuality, accept, cover, owner, durationSec)
        }
        // 全都不可达：1080P 降级 720P 再试，最后回退单文件 MP4
        if (qn > Quality.Q720) {
            return parseDash(bvid, cid, title, pages, Quality.Q720, cookie, cover, owner, durationSec)
        }
        lastError?.let { throw it }
        return parseSingle(bvid, cid, title, pages, qn, cookie, cover, owner, durationSec)
    }

    /** 音频轨：按码率从高到低，优先「非 PCDN 且探测可达」的地址；没有才退回 PCDN；全不可达返回空（静音播画面） */
    private fun pickAudioBest(audios: com.google.gson.JsonArray?): String {
        val list = audios?.mapNotNull { it.takeIf { a -> a.isJsonObject }?.asJsonObject }
            ?.sortedByDescending { it.get("bandwidth")?.asLong ?: 0 }
            ?: return ""
        var pcdn = ""
        for (t in list.take(6)) {
            val u = pickReachable(trackCandidates(t))
            if (u.isEmpty()) continue
            if (!isPcdnUrl(u)) return u
            if (pcdn.isEmpty()) pcdn = u
        }
        return pcdn
    }

    /** DASH 轨 baseUrl + backupUrl 候选地址列表 */
    private fun trackCandidates(track: JsonObject): List<String> {
        val cands = ArrayList<String>()
        val base = track.get("baseUrl")?.asString ?: track.get("base_url")?.asString
        if (!base.isNullOrEmpty()) cands.add(base)
        val backups = track.getAsJsonArray("backupUrl") ?: track.getAsJsonArray("backup_url")
        backups?.forEach { el ->
            val u = (el as? com.google.gson.JsonPrimitive)?.asString
            if (!u.isNullOrEmpty()) cands.add(u)
        }
        return cands.distinct()
    }

    /** 是否为 PCDN/边缘节点地址（mcdn、mountaintoys、非标准端口 8082 等）：手机网络下经常不可达 */
    private fun isPcdnUrl(u: String): Boolean {
        val h = u.substringAfter("://", "").substringBefore("/").lowercase()
        if (h.isEmpty()) return false
        if (h.contains("mcdn") || h.contains("mountaintoys") || h.contains("pcdn") ||
            h.contains("szbdyd") || h.contains("dvh")
        ) return true
        val port = h.substringAfter(":", "")
        return port.isNotEmpty() && port != "443" && port != "80"
    }

    /** 单个地址探测：Range 请求前 32KB，返回耗时 ms（连不上/非 200|206 返回 -1） */
    private fun probeLatency(url: String): Long {
        val t0 = System.currentTimeMillis()
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Referer", REFERER)
                .header("Range", "bytes=0-32767")
                .get().build()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.code == 200 || resp.code == 206) {
                    try { resp.body?.bytes() } catch (_: Exception) { }
                    System.currentTimeMillis() - t0
                } else -1L
            }
        } catch (_: Exception) {
            -1L
        }
    }

    /** 解析时 CDN 候选探测摘要（写到 player.log，便于排查黑屏/卡顿选节点问题） */
    @Volatile var lastProbeInfo: String = ""
    private fun probeInfo(s: String) {
        lastProbeInfo = if (lastProbeInfo.isEmpty()) s else "$lastProbeInfo | $s"
        android.util.Log.i("BiliProbe", s)
    }

    /**
     * 候选地址并发探测：每个地址都测「能否连通 + 耗时」，在可达的普通 CDN 里选耗时最低的，
     * 普通 CDN 全不可达才退回可达的 PCDN。
     * 只判断「能不能通」会选中「通但很慢」的节点（B 站调度每次给的候选不同、各节点快慢差很多），
     * 房主先解析拿到的节点未必是成员能用的，成员自己解析时按实测耗时挑最快的更稳。
     */
    private fun pickReachable(cands: List<String>): String {
        if (cands.isEmpty()) return ""
        val ordered = cands.distinct().sortedBy { if (isPcdnUrl(it)) 1 else 0 }.take(6)
        val hosts = ordered.map { hostOf(it) }
        // 状态：-2 = 探测中，-1 = 失败，>=0 = 耗时 ms
        val res = java.util.concurrent.atomic.AtomicReferenceArray<Long>(ordered.size)
        for (i in ordered.indices) res.set(i, -2L)
        val started = System.currentTimeMillis()
        for ((i, u) in ordered.withIndex()) {
            val t = Thread({
                try {
                    res.set(i, probeLatency(u))
                } catch (_: Exception) {
                    res.set(i, -1L)
                }
            }, "bili-probe")
            t.isDaemon = true
            t.start()
        }
        // 优先组 = 普通 CDN；只要有普通 CDN 成功就立刻选最快的，不等慢吞吞的 PCDN 候选拖满超时；
        // 普通 CDN 全失败时才等 PCDN 候选（最多 4.2s）。
        val nonPcdnIdx = ordered.indices.filter { !isPcdnUrl(ordered[it]) }
        val deadline = System.currentTimeMillis() + 4200
        while (System.currentTimeMillis() < deadline) {
            var pending = 0
            var okNonPcdn = 0
            for (i in ordered.indices) {
                val l = res.get(i)
                if (l == -2L) pending++
                if (l >= 0 && !isPcdnUrl(ordered[i])) okNonPcdn++
            }
            if (okNonPcdn > 0) break
            // 没有普通 CDN 候选：所有候选都测完才退出；有普通 CDN 候选但全失败：等全部测完再兜底
            val allDone = pending == 0
            val nonPcdnAllFailed = nonPcdnIdx.isNotEmpty() && nonPcdnIdx.all { (res.get(it) ?: -2L) == -1L }
            if (allDone) break
            if (nonPcdnIdx.isNotEmpty() && nonPcdnAllFailed) {
                // 普通 CDN 全失败：继续等 PCDN 兜底（继续循环到 deadline 或全部有结果）
            }
            Thread.sleep(20)
        }
        var bestIdx = -1
        var bestLat = Long.MAX_VALUE
        var bestPcdnIdx = -1
        var bestPcdnLat = Long.MAX_VALUE
        val parts = ArrayList<String>()
        for (i in ordered.indices) {
            val l = res.get(i) ?: -2L
            if (l >= 0) {
                parts.add("${hosts[i]}:${l}ms")
                if (!isPcdnUrl(ordered[i])) {
                    if (l < bestLat) { bestLat = l; bestIdx = i }
                } else if (l < bestPcdnLat) { bestPcdnLat = l; bestPcdnIdx = i }
            } else {
                parts.add("${hosts[i]}:x")
            }
        }
        val hitIdx = if (bestIdx >= 0) bestIdx else bestPcdnIdx
        val hit = if (hitIdx >= 0) ordered[hitIdx] else ""
        probeInfo("cands=[${parts.joinToString(",")}] pick=${if (hit.isEmpty()) "none" else hostOf(hit)} cost=${System.currentTimeMillis() - started}ms")
        return hit
    }

    private fun hostOf(u: String): String = u.substringAfter("://", "").substringBefore("/")

    /**
     * 从 DASH 轨的 baseUrl + backupUrl 里挑最稳的地址。
     * B 站部分节点是 PCDN（mcdn、mountaintoys 等），移动网络/代理下经常下载卡死导致一直缓冲，
     * 优先选普通 CDN，没有才退回第一个。
     */
    private fun pickBestUrl(track: JsonObject): String {
        return pickBestCandidate(trackCandidates(track))
    }

    /** 从候选地址里挑最稳的：优先非 PCDN 的普通 CDN，没有才退回第一个 */
    private fun pickBestCandidate(cands: List<String>): String {
        if (cands.isEmpty()) return ""
        return cands.firstOrNull { !isPcdnUrl(it) } ?: cands[0]
    }

    /** 获取并缓存 buvid3/buvid4（B 站 Web 端基础指纹），拿不到返回空串 */
    @Synchronized
    private fun ensureBuvid(forceRefresh: Boolean = false): String {
        if (!forceRefresh && buvidCookie.isNotEmpty()) return buvidCookie
        try {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/frontend/finger/spi")
                .header("User-Agent", UA)
                .header("Referer", REFERER)
                .header("Origin", "https://www.bilibili.com")
                .header("Accept", "application/json, text/plain, */*")
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (body.trimStart().startsWith("{")) {
                    val j = gson.fromJson(body, JsonObject::class.java)
                    val d = j.getAsJsonObject("data")
                    val b3 = d?.get("b_3")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    val b4 = d?.get("b_4")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (b3.isNotEmpty()) {
                        buvidCookie = buildString {
                            append("buvid3=").append(b3)
                            if (b4.isNotEmpty()) append("; buvid4=").append(b4)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return buvidCookie
    }

    /**
     * 请求 B 站 JSON 接口。
     * B 站风控（HTTP 412 / 返回 HTML 拦截页 / 验证码页）时响应不是 JSON，
     * 旧实现直接 gson.fromJson 会把 HTML 宽松解析成 JsonPrimitive 抛出晦涩的 Gson 异常。
     * 这里：补齐 buvid 指纹 → 校验 Content-Type/JSON 形态 → 非 JSON 时刷新指纹重试一次 → 仍失败给出可读中文错误。
     */
    private fun getJson(url: String, cookie: String): JsonObject {
        var attempt = 0
        while (true) {
            attempt++
            val ck = buildString {
                if (cookie.isNotEmpty()) append(cookie)
                val bv = ensureBuvid(forceRefresh = attempt > 1)
                if (bv.isNotEmpty()) {
                    if (isNotEmpty()) append("; ")
                    append(bv)
                }
            }
            val req = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Referer", REFERER)
                .header("Origin", "https://www.bilibili.com")
                .header("Accept", "application/json, text/plain, */*")
                .apply { if (ck.isNotEmpty()) header("Cookie", ck) }
                .build()
            var httpCode = 0
            var body = ""
            try {
                client.newCall(req).execute().use { resp ->
                    httpCode = resp.code
                    body = resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                if (attempt == 1) continue
                throw ParseException("网络请求失败：${e.message ?: e.javaClass.simpleName}")
            }
            val trimmed = body.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            val isJsonObject = trimmed.startsWith("{")
            if (isJsonObject) {
                return try {
                    gson.fromJson(body, JsonObject::class.java) ?: throw ParseException("JSON 解析失败")
                } catch (e: ParseException) {
                    throw e
                } catch (e: Exception) {
                    throw ParseException("接口返回格式异常：${e.message ?: "解析失败"}")
                }
            }
            // 非 JSON：HTTP 412 风控页 / 验证码页 / 空响应 / 网络劫持页，刷新指纹重试一次
            if (attempt == 1) continue
            val isHtml = trimmed.startsWith("<")
            val hint = when {
                httpCode == 412 -> "B 站风控拦截（HTTP 412），请稍后重试或切换网络"
                isHtml && httpCode in 200..399 -> "B 站返回了验证/拦截页面（可能被风控或当前网络被劫持），请稍后重试或切换 WiFi/流量"
                isHtml -> "B 站返回了网页而不是数据（HTTP $httpCode），请检查网络后重试"
                body.isEmpty() -> "B 站接口返回空响应（HTTP $httpCode），请检查网络后重试"
                else -> "B 站接口返回了非 JSON 数据（HTTP $httpCode）"
            }
            throw ParseException(hint)
        }
    }

    private fun checkCode(json: JsonObject, what: String) {
        val code = json.get("code")?.asInt ?: -1
        if (code != 0) {
            throw ParseException("$what 失败（code=$code，${json.get("message")?.asString ?: ""}）")
        }
    }
}
