package top.bilisync.clean

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 弹幕源热更新清单（对齐 Danmaku Anywhere 清单化 + 远端热更新，轻量：清单是参数，执行器仍是原生三段式）。
 * 四级回退：内置基线 → 本地缓存 → 远端源（Gitee 主 / 用户自定义）→ 内置基线。
 * 全程静默：拉取失败/超时/解析失败一律回退，绝不阻断搜索或播放。
 */
object DanmakuManifest {
    @Volatile private var current: JsonObject = JsonParser.parseString(BUILTIN_JSON).asJsonObject
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).build()

    private const val BUILTIN_JSON = """
    {
      "version": 3,
      "updated": "2027-01-01",
      "endpoints": {
        "iqiyi": {
          "search": "https://search.video.iqiyi.com/o?if=html5&key={kw}&pageNum=1&pageSize=10",
          "episodes": "https://pcw-api.iqiyi.com/albums/album/avlistinfo?aid={aid}&page=1&size=100",
          "comments": "https://cmts.iqiyi.com/bullet/{a}/{b}/{tvid}_300_{page}.z",
          "validDocType": "1", "ugcSourceType": "2", "maxPages": 45
        },
        "tencent": {
          "search": "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2",
          "episodes": "https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vversion_name=8.2.96&vversion_platform=2",
          "commentBase": "https://dm.video.qq.com/barrage",
          "searchVersion": "25071701", "validPlaySite": "qq"
        },
        "renren": {
          "apiBase": "https://api.gorafie.com",
          "dmBase": "https://static-dm.qwdjapp.com",
          "salt": "cf65GPholnICgyw1xbrpA79XVkizOdMq"
        },
        "youku": {
          "search": "https://search.youku.com/api/search?keyword={kw}&site=1&categories=0&ftype=0&ob=0&pg={pg}",
          "episodes": "https://openapi.youku.com/v2/shows/videos.json?client_id=53e6cc67237fc59a&package=com.huawei.hwvplayer.youku&ext=show&show_id={sid}&page={page}&count={count}",
          "videoInfo": "https://openapi.youku.com/v2/videos/show.json?client_id=53e6cc67237fc59a&package=com.huawei.hwvplayer.youku&ext=show&video_id={vid}",
          "token": "https://acs.youku.com/h5/mtop.com.youku.aplatform.weakget/1.0/?jsv=2.5.1&appKey=24679788",
          "comments": "https://acs.youku.com/h5/mopen.youku.danmu.list/1.0/",
          "appKey": "24679788", "salt": "MkmC9SoIw6xCkSKHhJ7b5D2r51kBiREr",
          "ctype": "10004", "cver": "v1.0", "jsv": "2.5.6", "maxMats": 120
        }
      },
      "filter": {
        "ugcTitleMarks": ["解锁","一口气看完","精讲","高光片段","深度解读","深度解析","解说","吐槽","盘点","混剪","名场面","片花","预告","花絮","#","鹅滴神片"],
        "iqiyiValidChannels": ["电视剧","电影","纪录片","动漫","综艺","剧集","少儿","戏曲","动画片","剧场"],
        "renrenValidClassify": ["电视剧","剧集","电影","纪录片","综艺","动漫","动画","短剧","微短剧","戏曲","少儿"],
        "youkuSkipTitleMarks": ["中配版","抢先看","非正片","解读","揭秘","赏析","《"]
      }
    }
    """

    private fun cacheFile(c: Context) = File(c.filesDir, "dm_manifest.json")

    /** 用户配置的 Gitee 清单地址（本地 SharedPreferences） */
    fun remoteUrl(c: Context): String =
        c.getSharedPreferences("bilisync_prefs", Context.MODE_PRIVATE).getString("dm_manifest_url", "")?.trim().orEmpty()

    fun setRemoteUrl(c: Context, url: String) {
        c.getSharedPreferences("bilisync_prefs", Context.MODE_PRIVATE).edit().putString("dm_manifest_url", url.trim()).apply()
    }

    fun version(): Int = runCatching { current.get("version").asInt }.getOrDefault(1)
    fun updated(): String = runCatching { current.get("updated").asString }.getOrDefault("")

    /** 启动时加载缓存并后台静默检查远端更新 */
    fun loadInitial(c: Context) {
        runCatching {
            val f = cacheFile(c)
            if (f.exists()) {
                val cached = JsonParser.parseString(f.readText()).asJsonObject
                if (healthy(cached) && ver(cached) >= version()) current = cached
            }
        }
        // 首次启动把默认清单地址回填到设置（设置页直接显示，不再留空）
        runCatching { if (remoteUrl(c).isEmpty()) setRemoteUrl(c, DEFAULT_URLS.first()) }
        Thread { refresh(c) }.start()
    }

    /** 内置默认清单地址（用户未填地址时自动使用；主：ghproxy 镜像国内直连，备：GitHub raw） */
    private val DEFAULT_URLS = listOf(
        "https://ghproxy.net/https://raw.githubusercontent.com/sky1483140308/BiliSync-Manifest/main/danmaku-manifest.json",
        "https://raw.githubusercontent.com/sky1483140308/BiliSync-Manifest/main/danmaku-manifest.json"
    )

    /** 拉取远端；仅当版本更高且结构完整时原子替换缓存与内存 */
    fun refresh(c: Context): Boolean {
        val urls = buildList {
            val custom = remoteUrl(c)
            if (custom.isNotEmpty()) add(custom)
            DEFAULT_URLS.forEach { if (it !in this) add(it) }
        }
        for (url in urls) {
            try {
                val req = okhttp3.Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val text = resp.body?.string().orEmpty()
                    val d = JsonParser.parseString(text).asJsonObject
                    if (!healthy(d) || ver(d) <= version()) return@use
                    val f = cacheFile(c)
                    val tmp = File(f.path + ".tmp")
                    tmp.writeText(text)
                    if (f.exists() && !f.delete()) return@use
                    if (!tmp.renameTo(f)) return@use
                    current = d
                    return true
                }
            } catch (_: Exception) {
                // 该地址失败，试下一个
            }
        }
        return false
    }

    private fun ver(o: JsonObject): Int = runCatching { o.get("version").asInt }.getOrDefault(0)
    private fun healthy(d: JsonObject): Boolean {
        val eps = d.getAsJsonObject("endpoints") ?: return false
        val f = d.getAsJsonObject("filter") ?: return false
        val marks = f.getAsJsonArray("ugcTitleMarks")?.size() ?: 0
        return eps.has("iqiyi") && eps.has("tencent") && eps.has("renren") && marks > 0
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ===== 便捷取值（带内置兜底，清单缺项不影响现有行为）=====
    private fun ep(src: String, key: String, fallback: String): String {
        val v = runCatching { current.getAsJsonObject("endpoints")?.getAsJsonObject(src)?.get(key)?.asString }.getOrNull()
        return if (v.isNullOrEmpty()) fallback else v
    }
    private fun strArr(key: String, fallback: Array<String>): List<String> {
        val a = runCatching { current.getAsJsonObject("filter")?.getAsJsonArray(key) }.getOrNull()
            ?: return fallback.toList()
        return a.mapNotNull { runCatching { it.asString }.getOrNull() }.ifEmpty { fallback.toList() }
    }

    fun iqiyiSearchUrl(kw: String) = ep("iqiyi", "search", "https://search.video.iqiyi.com/o?if=html5&key={kw}&pageNum=1&pageSize=10").replace("{kw}", enc(kw))
    fun iqiyiEpisodesUrl(aid: String) = ep("iqiyi", "episodes", "https://pcw-api.iqiyi.com/albums/album/avlistinfo?aid={aid}&page=1&size=100").replace("{aid}", enc(aid))
    fun iqiyiCommentsUrl(a: String, b: String, tvid: String, page: Int) = ep("iqiyi", "comments", "https://cmts.iqiyi.com/bullet/{a}/{b}/{tvid}_300_{page}.z")
        .replace("{a}", a).replace("{b}", b).replace("{tvid}", tvid).replace("{page}", page.toString())
    fun iqiyiValidDocType() = ep("iqiyi", "validDocType", "1")
    fun iqiyiUgcSourceType() = ep("iqiyi", "ugcSourceType", "2")
    fun iqiyiMaxPages() = ep("iqiyi", "maxPages", "45").toIntOrNull() ?: 45

    fun tencentSearchUrl() = ep("tencent", "search", "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2")
    fun tencentEpisodesUrl() = ep("tencent", "episodes", "https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vversion_name=8.2.96&vversion_platform=2")
    fun tencentCommentBase() = ep("tencent", "commentBase", "https://dm.video.qq.com/barrage")
    fun tencentSearchVersion() = ep("tencent", "searchVersion", "25071701")
    fun tencentValidPlaySite() = ep("tencent", "validPlaySite", "qq")

    fun renrenApiBase() = ep("renren", "apiBase", "https://api.gorafie.com")
    fun renrenDmBase() = ep("renren", "dmBase", "https://static-dm.qwdjapp.com")
    fun renrenSalt() = ep("renren", "salt", "cf65GPholnICgyw1xbrpA79XVkizOdMq")

    // ---------- 优酷 ----------
    fun youkuSearchUrl(kw: String, page: Int = 1) = ep("youku", "search",
        "https://search.youku.com/api/search?keyword={kw}&site=1&categories=0&ftype=0&ob=0&pg={pg}")
        .replace("{kw}", enc(kw)).replace("{pg}", page.toString())
    fun youkuEpisodesUrl(sid: String, page: Int = 1, count: Int = 100) = ep("youku", "episodes",
        "https://openapi.youku.com/v2/shows/videos.json?client_id=53e6cc67237fc59a&package=com.huawei.hwvplayer.youku&ext=show&show_id={sid}&page={page}&count={count}")
        .replace("{sid}", enc(sid)).replace("{page}", page.toString()).replace("{count}", count.toString())
    fun youkuVideoInfoUrl(vid: String) = ep("youku", "videoInfo",
        "https://openapi.youku.com/v2/videos/show.json?client_id=53e6cc67237fc59a&package=com.huawei.hwvplayer.youku&ext=show&video_id={vid}")
        .replace("{vid}", enc(vid))
    fun youkuTokenUrl() = ep("youku", "token", "https://acs.youku.com/h5/mtop.com.youku.aplatform.weakget/1.0/?jsv=2.5.1&appKey=24679788")
    fun youkuCommentsUrl() = ep("youku", "comments", "https://acs.youku.com/h5/mopen.youku.danmu.list/1.0/")
    fun youkuAppKey() = ep("youku", "appKey", "24679788")
    fun youkuSalt() = ep("youku", "salt", "MkmC9SoIw6xCkSKHhJ7b5D2r51kBiREr")
    fun youkuCtype() = ep("youku", "ctype", "10004")
    fun youkuCver() = ep("youku", "cver", "v1.0")
    fun youkuJsv() = ep("youku", "jsv", "2.5.6")
    fun youkuMaxMats() = ep("youku", "maxMats", "120").toIntOrNull() ?: 120
    fun youkuSkipTitleMarks() = strArr("youkuSkipTitleMarks", arrayOf("中配版","抢先看","非正片","解读","揭秘","赏析","《"))

    fun ugcTitleMarks() = strArr("ugcTitleMarks", arrayOf("解锁","一口气看完","精讲","高光片段","深度解读","深度解析","解说","吐槽","盘点","混剪","名场面","片花","预告","花絮","#","鹅滴神片"))
    fun iqiyiValidChannels() = strArr("iqiyiValidChannels", arrayOf("电视剧","电影","纪录片","动漫","综艺","剧集","少儿","戏曲","动画片","剧场")).toSet()
    fun renrenValidClassify() = strArr("renrenValidClassify", arrayOf("电视剧","剧集","电影","纪录片","综艺","动漫","动画","短剧","微短剧","戏曲","少儿")).toSet()

    fun isClipOrUgc(title: String?): Boolean {
        if (title.isNullOrBlank()) return true
        return ugcTitleMarks().any { title.contains(it, ignoreCase = true) }
    }
}
