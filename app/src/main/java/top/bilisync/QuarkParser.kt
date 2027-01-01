package top.bilisync.clean

import com.google.gson.Gson
import com.google.gson.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 夸克网盘「我的网盘」解析：用登录态 Cookie 列目录 + 取带鉴权的视频直链。
 * 私有文件必须用自己的会员账号 Cookie 拉流，游客 stoken 没会员会限速，
 * 所以这里走账号态接口（不是公开分享的 sharepage 链路）：
 * - 列目录：GET  https://drive-pc.quark.cn/1/clouddrive/file/sort?pr=ucpro&fr=pc&pdir_fid=<fid>&_page=1&_size=50
 * - 会员播放：POST https://drive-pc.quark.cn/1/clouddrive/file/v2/play?pr=ucpro&fr=pc
 *     {"fid":"<fid>","resolutions":"normal,low,high,super,2k,4k","supports":"fmp4,m3u8"}
 *   → 返回 SVIP 转码 HLS（m3u8，H.264，满速，分片 2~5s），这才是会员权益真正生效的线路；
 *     实测同一个 4K HEVC 原文件：download 接口只有 ~33KB/s 且 moov 在文件尾易 STCO 损坏，
 *     而 v2/play 的 HLS 分片 ~2.4MB/s、H.264 无需 4K 硬解。
 * - 兜底下载：POST https://drive-pc.quark.cn/1/clouddrive/file/download?pr=ucpro&fr=pc {"fids":["<fid>"]}
 *   → 仅当 v2/play 无就绪转码档时才退回原文件直链。
 * - 拉流时 mpv 必须带 Cookie + Referer: https://pan.quark.cn/ + 夸克 Electron UA，否则 403/412。
 */
object QuarkParser {
    /** 夸克 PC 客户端 UA：取链接口据此识别已登录客户端，否则可能被判游客报 23018（大小限制） */
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/3.20.0 Chrome/112.0.0.0 Safari/537.36 Channel/pckk_other_ch"
    const val REFERER = "https://pan.quark.cn/"
    private const val BASE = "https://drive-pc.quark.cn/1/clouddrive/file"

    data class QuarkFile(
        val fid: String,
        val name: String,
        val size: Long,
        val isDir: Boolean,
        val category: String = "",
        val shareFidToken: String = ""
    ) {
        val isVideo: Boolean
            get() = !isDir && (category.equals("video", true) ||
                name.substringAfterLast('.').lowercase() in VIDEO_EXTS)

        val isSubtitle: Boolean
            get() = !isDir && name.substringAfterLast('.', "").lowercase() in SUB_EXTS
    }

    data class FolderResult(
        val files: List<QuarkFile>,
        val page: Int,
        val hasMore: Boolean
    )

    /** 取链结果：会员 HLS（m3u8，isHls=true）或兜底原文件直链 */
    data class PlayLink(
        val url: String,
        val durationSec: Int = 0,
        val resolution: String = "",
        val isHls: Boolean = false,
        /** 本次取链实际可用的 Cookie（原 Cookie 合并 v2/play 下发的 Video-Auth 播放鉴权字段） */
        val cookie: String = "",
        /** 夸克侧已转码就绪的档位键（4k/2k/super/high/normal/low；原文件兜底时为 ["raw"]） */
        val available: List<String> = emptyList()
    )

    /**
     * 夸克播放 CDN（video-play-h-zb.drive.quark.cn）除登录态外强制校验 `Video-Auth` Cookie，
     * 该字段由 POST /v2/play 的 Set-Cookie 动态下发（不在浏览器复制/扫码登录的 Cookie 里）。
     * 缺失时播放 m3u8 一律 HTTP 412（X-Auth-Msg: 005）。取链时必须收集并合并进下发的 Cookie。
     */
    fun cookieWithPlayAuth(base: String, setCookies: List<String>): String {
        val parts = LinkedHashMap<String, String>()
        for (seg in base.split(";")) {
            val kv = seg.split("=", limit = 2)
            if (kv.size == 2) {
                val k = kv[0].trim()
                val v = kv[1].trim()
                if (k.isNotEmpty()) parts[k] = v
            }
        }
        for (h in setCookies) {
            // OkHttp 的 headers("Set-Cookie") 已按条分开，但保险起见仍按逗号切
            for (seg in h.split(",")) {
                val first = seg.substringBefore(";")
                val idx = first.indexOf('=')
                if (idx > 0) {
                    val k = first.substring(0, idx).trim()
                    val v = first.substring(idx + 1).trim()
                    if (k == "Video-Auth" || k == "__puus") parts[k] = v
                }
            }
        }
        return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "avi", "mov", "flv", "webm", "m4v", "ts", "wmv", "rmvb", "mpg", "mpeg"
    )
    private val SUB_EXTS = setOf("srt", "ass", "ssa", "vtt")

    /** 同目录字幕匹配：同集号（S01E03）优先，其次同名片源/前缀包含，最后单视频单字幕兜底 */
    fun matchSubtitles(videoName: String, files: List<QuarkFile>): List<QuarkFile> {
        val subs = files.filter { it.isSubtitle }
        if (subs.isEmpty()) return emptyList()
        val vBase = videoName.substringBeforeLast('.', videoName)
        val vEp = episodeKey(videoName)
        val vNorm = normName(vBase)
        fun score(s: QuarkFile): Int {
            val sBase = s.name.substringBeforeLast('.', s.name)
            if (sBase.equals(vBase, ignoreCase = true)) return 100
            val sEp = episodeKey(s.name)
            if (vEp != null && sEp != null && vEp == sEp) return 90
            val sNorm = normName(sBase)
            if (vNorm.isNotEmpty() && sNorm.isNotEmpty() && minOf(vNorm.length, sNorm.length) >= 4 &&
                (sNorm.startsWith(vNorm) || vNorm.startsWith(sNorm))) return 70
            return 0
        }
        val scored = subs.map { it to score(it) }.filter { it.second > 0 }
        if (scored.isEmpty()) {
            val vids = files.count { it.isVideo }
            if (vids == 1 && subs.size == 1) return subs
            return emptyList()
        }
        return scored.sortedWith(compareByDescending<Pair<QuarkFile, Int>> { it.second }
            .thenBy { chineseRank(it.first.name) }
            .thenBy { it.first.name }).map { it.first }
    }

    /** 正片体积门槛：夸克目录常混 .nfo/.jpg/.srt 刮削产物与广告碎片，低于 20MB 不当正片 */
    const val minEpisodeBytes: Long = 20L * 1024 * 1024

    /** 分 P 列表用的集数标签（S01E01）；识别不到返回 null */
    fun episodeLabel(name: String): String? {
        val m = Regex("(?i)(s\\d{1,2}[ ._-]*e\\d{1,3})").find(name) ?: return null
        return m.groupValues[1].uppercase()
            .replace(" ", "").replace(".", "").replace("_", "-")
    }

    /** 目录是否构成「整季剧集」：至少 2 个能解析出集数且 >=20MB 的视频 → 按集数升序返回。
     *  顺序必须由本地决定：接口 _sort=file_type:asc,updated_at:desc，整季转存 updated_at 相同，
     *  直接照接口顺序生成分 P 会乱序。 */
    fun seriesEpisodes(all: List<QuarkFile>): List<QuarkFile> {
        val keyed = all.filter { it.isVideo && it.size >= minEpisodeBytes }
            .mapNotNull { f -> episodeKey(f.name)?.let { f to it } }
        if (keyed.size < 2) return emptyList()
        return keyed.sortedBy { it.second }.map { it.first }
    }

    /** 剧集/电影标题：从目录名剥掉 Emby 元数据尾巴（[2023] / {tmdbid-123} / (2009)） */
    fun seriesTitle(name: String): String {
        // 注意：Java 正则里字符类内未转义的 '[' 会触发嵌套字符类解析（[{[(] 会报 Unclosed character class），
        // 故拆成三个互不相干的简单正则，避免复杂字符类。剥掉 [2023] / {tmdbid-123} / (2009) 等 Emby 元数据尾巴。
        var out = Regex("""\[[^\]]*\]""").replace(name, " ")
        out = Regex("""\{[^}]*\}""").replace(out, " ")
        out = Regex("""\([^)]*\)""").replace(out, " ")
        out = Regex("""\s*[ ._\-]+(19|20)\d{2}\s*$""").replace(out, "")
        out = out.trim(' ', '.', '_', '-', '\n', '\r', '\t')
        return out.ifEmpty { name }
    }

    fun episodeKey(name: String): String? {
        Regex("(?i)s(\\d{1,2})[ ._-]*e(\\d{1,3})").find(name)?.let { m ->
            val s = m.groupValues[1].toIntOrNull() ?: return@let
            val e = m.groupValues[2].toIntOrNull() ?: return@let
            return String.format("s%02de%03d", s, e)
        }
        Regex("第\\s*(\\d{1,3})\\s*[集话期]").find(name)?.let { m ->
            val e = m.groupValues[1].toIntOrNull() ?: return@let
            return String.format("e%03d", e)
        }
        Regex("(?i)(?:^|[^a-z0-9])ep?(\\d{1,3})(?:[^a-z0-9]|$)").find(name)?.let { m ->
            val e = m.groupValues[1].toIntOrNull() ?: return@let
            return String.format("e%03d", e)
        }
        return null
    }

    private fun normName(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    private fun chineseRank(name: String): Int {
        val l = name.lowercase()
        return if (l.contains("zh") || l.contains("chi") || l.contains("chs") || l.contains("cht") ||
            name.contains("中") || name.contains("简") || name.contains("繁")) 0 else 1
    }

    /** 取夸克网盘内某个文本字幕文件内容：download 接口拿直链后带 Cookie 下载，按字节自动识别编码 */
    fun fetchSubtitleText(cookie: String, fid: String): String {
        val ck = cleanCookie(cookie)
        if (ck.isEmpty()) throw Exception("缺少夸克 Cookie，无法下载外挂字幕")
        val raw = downloadRawResp(ck, fid)
        val fullCookie = cookieWithPlayAuth(ck, raw.setCookies)
        val req = Request.Builder()
            .url(raw.body)
            .header("Cookie", fullCookie)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw Exception("下载外挂字幕失败 HTTP ${resp.code}")
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) throw Exception("外挂字幕为空")
            return SubtitleParser.decode(bytes)
        }
    }

    /** 夸克网页登录态的核心字段，缺这些列目录/取链会报 500 inner error 或 401 */
    fun hasLoginFields(ck: String): Boolean =
        ck.contains("__pus=") || ck.contains("__puus=")

    /** 清洗粘贴带入的换行/回车/引号/花括号/JSON 包裹：OkHttp 的 Cookie 头不允许 CR/LF 或杂字符 */
    fun cleanCookie(raw: String): String {
        var s = raw.replace("\r", "").replace("\n", "").replace("\u0000", "").trim()
        // 兼容从 JSON 复制：{"cookie": "b-user-id=...; __pus=...; __puus=..."}
        if (s.startsWith("{")) {
            try {
                val obj = gson.fromJson(s, JsonObject::class.java)
                val v = obj?.get("cookie") ?: obj?.get("Cookie") ?: obj?.get("COOKIE")
                if (v != null && v.isJsonPrimitive) s = v.asString.trim()
            } catch (_: Exception) {
            }
        }
        s = s.removePrefix("Cookie:").removePrefix("cookie:").removePrefix("COOKIE:").trim()
        // 剥离首尾残留的引号、花括号、分号（粘贴不完整时常见）
        s = s.trim().trim('"', '\'', ';', '{', '}').trim()
        if (s.length >= 2 && ((s.first() == '"' && s.last() == '"') || (s.first() == '\'' && s.last() == '\''))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s.trim(';').trim()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val gson = Gson()

    /** 列目录（pdir_fid="0" 为根目录；支持分页与子目录） */
    fun listFolder(cookie: String, pdirFid: String = "0", page: Int = 1, size: Int = 50): FolderResult {
        val ck = cleanCookie(cookie)
        if (ck.isEmpty()) throw Exception("请先填写夸克网盘 Cookie")
        if (!hasLoginFields(ck)) throw Exception(
            "Cookie 缺少登录态字段 __pus / __puus：请从 pan.quark.cn 的请求头完整复制 Cookie 值（只复制冒号后的内容，不要带 Cookie: 前缀或引号）"
        )
        val url = "$BASE/sort?pr=ucpro&fr=pc&pdir_fid=$pdirFid&_page=$page&_size=$size" +
            "&_sort=file_type:asc,updated_at:desc&_fetch_total=1"
        val req = Request.Builder()
            .url(url)
            .header("Cookie", ck)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Origin", "https://pan.quark.cn")
            .get()
            .build()
        val body = exec(req)
        val root = gson.fromJson(body, JsonObject::class.java) ?: throw Exception("夸克返回空响应")
        ensureOk(root, "列目录")
        val data = root.getAsJsonObject("data") ?: throw Exception("夸克返回缺少 data")
        val arr = data.getAsJsonArray("list") ?: throw Exception("夸克返回缺少文件列表")
        val files = parseFileList(arr)
        // 夸克分页元信息在顶层 metadata（_total）
        val topMeta = root.getAsJsonObject("metadata")
        val total = topMeta?.get("_total")?.takeIf { it.isJsonPrimitive }?.asInt
            ?: data.getAsJsonObject("metadata")?.get("total")?.takeIf { it.isJsonPrimitive }?.asInt
            ?: -1
        val hasMore = if (total >= 0) page * size < total else files.size >= size
        return FolderResult(files, page, hasMore)
    }

    /** 公共文件项解析（列目录 / 全盘搜索共用） */
    private fun parseFileList(arr: com.google.gson.JsonArray): List<QuarkFile> {
        val files = ArrayList<QuarkFile>()
        for (e in arr) {
            if (!e.isJsonObject) continue
            val o = e.asJsonObject
            val fid = o.get("fid")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val name = o.get("file_name")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
            val isDir = o.get("dir")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
            val sizeB = o.get("size")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
            // 列目录的 category 是字符串（"video"），搜索接口是数字（1=视频，4=其他，0=文件夹）
            val catEl = o.get("category")?.takeIf { it.isJsonPrimitive }
            val cat = when {
                catEl == null -> ""
                catEl.asString == "1" -> "video"
                else -> catEl.asString
            }
            val token = o.get("share_fid_token")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            files.add(QuarkFile(fid, name, sizeB, isDir, cat, token))
        }
        return files
    }

    /**
     * 全盘搜索文件（夸克网页搜索接口，走账号 Cookie）：
     * GET https://drive-pc.quark.cn/1/clouddrive/file/search?pr=ucpro&fr=pc&q=<关键词>&_page=1&_size=50&_fetch_total=1&_sort=...&_is_hl=1
     * 夸克前端实测参数；q 为搜索词，跨所有目录搜文件名，命中项含 pdir_fid / hl_file_name。
     */
    fun search(cookie: String, query: String, page: Int = 1, size: Int = 50): FolderResult {
        val ck = cleanCookie(cookie)
        if (ck.isEmpty()) throw Exception("请先填写夸克网盘 Cookie")
        if (!hasLoginFields(ck)) throw Exception(
            "Cookie 缺少登录态字段 __pus / __puus：请从 pan.quark.cn 的请求头完整复制 Cookie 值"
        )
        if (query.isBlank()) return FolderResult(emptyList(), 1, false)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$BASE/search?pr=ucpro&fr=pc&q=$q&_page=$page&_size=$size" +
            "&_fetch_total=1&_sort=file_type:asc,updated_at:desc&_is_hl=1"
        val req = Request.Builder()
            .url(url)
            .header("Cookie", ck)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Origin", "https://pan.quark.cn")
            .get()
            .build()
        val body = exec(req)
        val root = gson.fromJson(body, JsonObject::class.java) ?: throw Exception("夸克返回空响应")
        ensureOk(root, "搜索")
        val data = root.getAsJsonObject("data")
        val arr = data?.getAsJsonArray("list")
        val files = if (arr != null) parseFileList(arr) else emptyList()
        val total = root.getAsJsonObject("metadata")?.get("_total")?.takeIf { it.isJsonPrimitive }?.asInt
            ?: -1
        val hasMore = if (total >= 0) page * size < total else files.size >= size
        return FolderResult(files, page, hasMore)
    }

    /** 自动翻完所有页再返回：目录里常混大量 .nfo/.json 刮削文件，只取第一页会让视频一条都看不到 */
    fun listAllFolder(cookie: String, pdirFid: String = "0", pageSize: Int = 200, maxPages: Int = 30): FolderResult {
        val all = ArrayList<QuarkFile>()
        var page = 1
        while (page <= maxPages) {
            val r = listFolder(cookie, pdirFid, page, pageSize)
            all.addAll(r.files)
            if (r.files.size < pageSize || !r.hasMore) break
            page++
        }
        return FolderResult(all, 1, false)
    }

    /** 校验 Cookie 是否有效：能成功列出根目录即有效，返回根目录第一页 */
    fun checkCookie(cookie: String): FolderResult = listFolder(cookie, "0", 1, 30)

    /**
     * 按 fid 取视频播放链接：优先会员转码 HLS（v2/play，真正调用到 SVIP 权益、满速、H.264 分片），
     * 无就绪转码档时才回退原文件下载直链（download，慢且 4K HEVC 易卡）。
     * @param prefer 优先清晰度：4k / super / high / low；不可用时自动降档
     */
    fun getDownloadUrl(cookie: String, fid: String, prefer: String = "4k"): PlayLink {
        val ck = cleanCookie(cookie)
        if (ck.isEmpty()) throw Exception("请先填写夸克网盘 Cookie")
        // 0) 明确要原文件（源码流）：跳过会员转码，直接走原文件下载直链
        //    （旧逻辑 prefer=raw 仍会落入 v2/play 被 4k 顶掉，这里修正）
        if (prefer.lowercase() == "raw") {
            val raw = downloadRawResp(ck, fid)
            return PlayLink(raw.body, isHls = false, resolution = "raw",
                cookie = cookieWithPlayAuth(ck, raw.setCookies), available = listOf("raw"))
        }
        // 1) 会员在线播放接口：HLS 转码流，这才是会员权益生效的线路
        try {
            val hls = tryV2Play(ck, fid, prefer)
            if (hls != null) return hls
        } catch (e: Exception) {
            // v2/play 失败不直接抛，降级到 download 兜底
        }
        // 2) 兜底：原文件下载直链
        val raw = downloadRawResp(ck, fid)
        return PlayLink(raw.body, isHls = false, resolution = "raw",
            cookie = cookieWithPlayAuth(ck, raw.setCookies), available = listOf("raw"))
    }

    /** 会员转码 HLS：POST /1/clouddrive/file/v2/play，从 video_list 挑就绪的最高档 */
    private fun tryV2Play(ck: String, fid: String, prefer: String): PlayLink? {
        val url = "$BASE/v2/play?pr=ucpro&fr=pc"
        val payload = gson.toJson(
            mapOf(
                "fid" to fid,
                "resolutions" to "normal,low,high,super,2k,4k",
                "supports" to "fmp4,m3u8"
            )
        )
        val req = Request.Builder()
            .url(url)
            .header("Cookie", ck)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Origin", "https://pan.quark.cn")
            .header("Content-Type", "application/json;charset=UTF-8")
            .post(payload.toRequestBody("application/json;charset=UTF-8".toMediaType()))
            .build()
        val resp = execResp(req)
        val root = gson.fromJson(resp.body, JsonObject::class.java) ?: return null
        ensureOk(root, "会员播放")
        val data = root.getAsJsonObject("data") ?: return null
        val list = data.getAsJsonArray("video_list") ?: return null
        // 按优先档位排序，取第一个 trans_status=success 且 url 非空的
        val order = listOf(prefer, "4k", "2k", "super", "high", "normal", "low")
        val candidates = ArrayList<JsonObject>()
        for (e in list) {
            val o = e.asJsonObject
            val status = o.get("trans_status")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            if (status != "success") continue
            val vi = o.getAsJsonObject("video_info") ?: continue
            val u = vi.get("url")?.takeIf { it.isJsonPrimitive }?.asString
            if (u.isNullOrBlank()) continue
            candidates.add(o)
        }
        if (candidates.isEmpty()) return null
        val chosen = order.firstNotNullOfOrNull { r ->
            candidates.firstOrNull { it.get("resolution")?.asString == r }
        } ?: candidates[0]
        val vi = chosen.getAsJsonObject("video_info")
        val m3u8 = vi.get("url").asString
        val dur = vi.get("duration")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asDouble.toInt() }.getOrDefault(0)
        } ?: 0
        val res = chosen.get("resolution")?.asString ?: ""
        val resOrder = listOf("4k", "2k", "super", "high", "normal", "low")
        val avail = candidates.mapNotNull {
            it.get("resolution")?.takeIf { e -> e.isJsonPrimitive }?.asString?.lowercase()
        }.filter { it.isNotEmpty() }.distinct().sortedBy { key ->
            val idx = resOrder.indexOf(key)
            if (idx >= 0) idx else 99
        }
        return PlayLink(m3u8, dur, res, isHls = true,
            cookie = cookieWithPlayAuth(ck, resp.setCookies), available = avail)
    }

    /** 夸克档位键 → 展示标签（与 iOS 端一致：super=1080P、high=720P、normal=480P、low=360P） */
    fun resolutionLabel(r: String): String = when (r.lowercase()) {
        "4k", "2160p" -> "4K"
        "2k" -> "2K"
        "super" -> "1080P"
        "high" -> "720P"
        "normal", "medium" -> "480P"
        "low" -> "360P"
        "raw", "" -> "原文件"
        else -> r.uppercase()
    }

    /** 夸克档位排序（4K > 2K > 1080P > 720P > 480P > 360P > 原文件兜底） */
    fun resolutionRank(r: String): Int = when (r.lowercase()) {
        "4k", "2160p" -> 0
        "2k" -> 1
        "super" -> 2
        "high" -> 3
        "normal", "medium" -> 4
        "low" -> 5
        else -> 6
    }

    /** 兜底：原文件下载直链（慢，仅在无转码流时使用） */
    private fun downloadRawResp(ck: String, fid: String): Resp {
        val url = "$BASE/download?pr=ucpro&fr=pc"
        val payload = gson.toJson(mapOf("fids" to listOf(fid)))
        val req = Request.Builder()
            .url(url)
            .header("Cookie", ck)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
            .header("Origin", "https://pan.quark.cn")
            .header("Content-Type", "application/json;charset=UTF-8")
            .post(payload.toRequestBody("application/json;charset=UTF-8".toMediaType()))
            .build()
        val resp = execResp(req)
        val root = gson.fromJson(resp.body, JsonObject::class.java) ?: throw Exception("夸克返回空响应")
        ensureOk(root, "取直链")
        val data = root.get("data")
        // 实测返回可能是数组（[{"download_url":"..."}]）或对象（{"download_url":"..."}）
        val first = when {
            data == null || data.isJsonNull -> null
            data.isJsonArray -> data.asJsonArray.firstOrNull()?.asJsonObject
            data.isJsonObject -> data.asJsonObject
            else -> null
        }
        val dl = first?.get("download_url")?.takeIf { it.isJsonPrimitive }?.asString
        if (dl.isNullOrBlank()) throw Exception("未取到下载直链（${root.get("message")?.asString ?: "未知"}）")
        return Resp(dl, resp.setCookies)
    }

    private fun ensureOk(root: JsonObject, action: String) {
        val status = root.get("status")?.takeIf { it.isJsonPrimitive }?.asInt ?: -1
        val code = root.get("code")?.takeIf { it.isJsonPrimitive }?.asInt ?: -1
        if (status != 200 || code != 0) {
            val msg = root.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            throw Exception("${action}失败($status/$code)：$msg" + if (ckHint(msg)) "（Cookie 可能已过期，请重新获取）" else "")
        }
    }

    /** 供 UI 判断是否需要重新弹出 Cookie 输入框（登录态失效 / 风控 / 格式错误） */
    fun looksLikeCookieExpired(msg: String): Boolean =
        ckHint(msg) || msg.contains("23018", true) || msg.contains("inner error", true) ||
            msg.contains("403", true) || msg.contains("unauthorized", true)

    private fun ckHint(msg: String): Boolean =
        msg.contains("登录", true) || msg.contains("login", true) || msg.contains("guest", true) ||
            msg.contains("token", true) || msg.contains("401", true) ||
            msg.contains("未授权", true) || msg.contains("失效", true)

    /** 取链专用：返回响应体 + Set-Cookie（视频播放 CDN 需要 v2/play 下发的 Video-Auth） */
    private data class Resp(val body: String, val setCookies: List<String>)

    private fun execResp(req: Request): Resp {
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val hint = when {
                    resp.code == 500 && body.contains("inner error", true) ->
                        "（Cookie 格式不对或已过期：请确认是 pan.quark.cn 请求头里完整的一整段，含 __pus/__puus，不带 Cookie: 前缀、引号或花括号）"
                    resp.code == 401 -> "（Cookie 未登录或已失效，请重新获取）"
                    else -> ""
                }
                throw Exception("夸克接口 HTTP ${resp.code}：${body.take(160)}$hint")
            }
            return Resp(body, resp.headers("Set-Cookie"))
        }
    }

    private fun exec(req: Request): String = execResp(req).body

    /** 纯季/部目录：S01 / Season 02 / 第3季 / 第二部 —— 对搜片名没有帮助 */
    private val seasonDirRx = Regex(
        """^(?:(?:s|season)\.?\s*\d{1,2}(?:\s*(?:e|ep|episode)\s*\d{1,2})?|第\s*[0-9一二三四五六七八九十]+\s*[季部辑])$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * 片名上下文：Emby/Jellyfin 命名常是「片名 / S01 / S01E03 - 第 3 集 - 2160p.mkv」，
     * 文件名里完全没有片名（清洗后只剩季集号），单靠文件名搜弹幕必然 0 结果。
     * 从 startFid 沿父目录往上走最多 4 层，跳过季目录和「4K」这类无意义目录，
     * 取第一个像片名的目录名（含 ≥2 连续汉字或 ≥2 字母）。对齐 PC QuarkShowContextAsync。
     */
    fun showContext(cookie: String, startFid: String): String {
        val ck = cleanCookie(cookie)
        if (ck.isEmpty()) return ""
        var fid = startFid
        for (depth in 0 until 5) {
            if (fid.isEmpty() || fid == "0") break
            val url = "$BASE/info?pr=ucpro&fr=pc&fid=$fid"
            val req = Request.Builder()
                .url(url).header("Cookie", ck).header("User-Agent", UA)
                .header("Referer", REFERER).header("Origin", "https://pan.quark.cn")
                .get().build()
            val root = try {
                gson.fromJson(exec(req), JsonObject::class.java) ?: break
            } catch (e: Exception) { break }
            val d = root.getAsJsonObject("data") ?: break
            val name = d.get("file_name")?.asString.orEmpty().trim()
            val up = d.get("pdir_fid")?.asString.orEmpty()
            fid = up
            // 第一层是视频文件本身，跳过；从父目录往上找
            if (depth == 0) continue
            if (name.isEmpty()) continue
            if (seasonDirRx.matches(name)) continue
            if (!Regex("""[\u4e00-\u9fff]{2}|[A-Za-z]{2}""").containsMatchIn(name)) continue
            return name.trim('.', '_', ' ', '-')
        }
        return ""
    }
}
