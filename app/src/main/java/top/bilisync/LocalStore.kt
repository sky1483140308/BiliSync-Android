package top.bilisync.clean

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/** 本地持久化：我的房间 / 播放历史 / 昵称（SharedPreferences + JSON） */
object LocalStore {
    data class RoomEntry(
        val code: String,
        val title: String,
        val bvid: String,
        val page: Int,
        val ts: Long,
        /** 上次播放到的位置（毫秒）：重进房间时续播；0 表示从头 */
        val posMs: Long = 0L,
        /** 上次播放时的视频总时长（毫秒）：避免续播位置超出片尾 */
        val durMs: Long = 0L
    )

    data class HistoryEntry(
        val bvid: String,
        val title: String,
        val cover: String,
        val owner: String,
        val durationSec: Int,
        val ts: Long,
        /** 归属房间码：空=单人/未进房；按房间隔绝历史（旧数据无此字段时为 null，按空处理） */
        val room: String? = null
    )

    /** 房间码规范化：去掉全部空白并转大写（避免「RZ RW4R」与「RZRW4R」被当成两个房间） */
    fun normRoom(raw: String): String = raw.filterNot { it.isWhitespace() }.uppercase()

    /** 房间码格式校验：双端生成的房间码均为 6 位大写字母或数字（安卓字母数字 / iOS 纯数字） */
    fun isValidRoomCode(raw: String): Boolean = Regex("^[A-Z0-9]{6}$").matches(normRoom(raw))

    /** 进房密码（二重验证）总开关：默认开。关掉后新建房间不带 PIN，老房间仍可用已存 PIN */
    fun requirePin(c: Context): Boolean = prefs(c).getBoolean("require_pin", true)
    fun setRequirePin(c: Context, on: Boolean) { prefs(c).edit().putBoolean("require_pin", on).apply() }

    /** 按房间码记住 4 位进房 PIN（成员从链接/口令获得后记住，下次进同房间免输） */
    fun roomPin(c: Context, code: String): String =
        prefs(c).getString("room_pin_${normRoom(code)}", "").orEmpty()
    fun setRoomPin(c: Context, code: String, pin: String) {
        if (code.isEmpty()) return
        prefs(c).edit().putString("room_pin_${normRoom(code)}", pin).apply()
    }

    /** 生成 4 位数字进房 PIN */
    fun genPin(): String = (1..4).map { kotlin.random.Random.nextInt(10).toString() }.joinToString("")

    /** 真实 Syncplay 房间名：本机存有该房间 4 位 PIN 时用「房间码-PIN」，服务端原生房间隔离；
     *  否则退回纯房间码（兼容开关关闭 / 老房间）。本地记录与 UI 始终用 6 位房间码。
     *  注意：这里只看 PIN 是否存在，不依赖 requirePin 开关——开关只控制「建房是否生成 PIN」，
     *  进别人房间始终按本机已存 PIN 拼房间名，避免成员误关开关导致进不去带 PIN 的房间。 */
    fun makeSyncRoom(c: Context, code: String, pin: String = roomPin(c, code)): String {
        val cd = normRoom(code)
        val p = pin.trim()
        return if (p.length == 4) "$cd-$p" else cd
    }

    private const val PREF = "bilisync_local"
    private val gson = Gson()
    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun rooms(c: Context): List<RoomEntry> {
        val s = prefs(c).getString("rooms", null) ?: return emptyList()
        return try {
            val t = object : TypeToken<List<RoomEntry>>() {}.type
            gson.fromJson<List<RoomEntry>>(s, t) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveRooms(c: Context, list: List<RoomEntry>) {
        prefs(c).edit().putString("rooms", gson.toJson(list)).apply()
    }

    fun upsertRoom(c: Context, e: RoomEntry) {
        val list = rooms(c).filter { it.code != e.code }.toMutableList()
        list.add(0, e)
        // 最多保留 5 个房间：超出时旧的房间记录直接销毁
        saveRooms(c, list.take(5))
    }

    fun removeRoom(c: Context, code: String) {
        saveRooms(c, rooms(c).filter { it.code != code })
    }

    /** 房间上次播放的片源（独立于房间列表保存，退出房间/重进房间后用于恢复播放） */
    fun roomSource(c: Context, code: String): RoomEntry? {
        val s = prefs(c).getString("room_src_${code.trim().uppercase()}", null) ?: return null
        return try {
            gson.fromJson(s, RoomEntry::class.java)
        } catch (_: Exception) {
            null
        }
    }

    fun setRoomSource(c: Context, code: String, bvid: String, page: Int, title: String, posMs: Long = -1L, durMs: Long = -1L) {
        val cd = code.trim()
        if (cd.isEmpty() || bvid.isBlank()) return
        val old = roomSource(c, cd)
        val sameVideo = old != null && old.bvid == bvid && old.page == page.coerceAtLeast(1)
        val pos = when {
            posMs > 0 -> posMs
            sameVideo -> old?.posMs ?: 0L
            else -> 0L
        }
        val dur = when {
            durMs >= 0 -> durMs
            sameVideo -> old?.durMs ?: 0L
            else -> 0L
        }
        val e = RoomEntry(cd, title, bvid, page.coerceAtLeast(1), System.currentTimeMillis(), pos, dur)
        prefs(c).edit().putString("room_src_${cd.uppercase()}", gson.toJson(e)).apply()
    }

    /** 更新本房间的播放进度（毫秒），只改 pos 与 dur，不动片源信息 */
    fun setRoomPos(c: Context, code: String, posMs: Long, durMs: Long = -1L) {
        val cd = code.trim()
        if (cd.isEmpty() || posMs < 0) return
        val old = roomSource(c, cd) ?: return
        if (old.bvid.isBlank()) return
        val e = old.copy(
            posMs = posMs,
            durMs = if (durMs > 0) durMs else old.durMs,
            ts = System.currentTimeMillis()
        )
        prefs(c).edit().putString("room_src_${cd.uppercase()}", gson.toJson(e)).apply()
    }

    /** room == null 返回全部历史；传入房间码只返回该房间播放过的内容（"" 表示单人/未进房） */
    fun history(c: Context, room: String? = null): List<HistoryEntry> {
        val s = prefs(c).getString("history", null) ?: return emptyList()
        val all = try {
            val t = object : TypeToken<List<HistoryEntry>>() {}.type
            gson.fromJson<List<HistoryEntry>>(s, t) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        if (room == null) return all
        val r = normRoom(room)
        return all.filter { normRoom(it.room.orEmpty()) == r }
    }

    fun addHistory(c: Context, e: HistoryEntry) {
        val r = normRoom(e.room.orEmpty())
        val entry = e.copy(room = r)
        // 同一房间内同一片源去重，其他房间的历史互不影响
        val list = history(c).filter { !(it.bvid == e.bvid && normRoom(it.room.orEmpty()) == r) }.toMutableList()
        list.add(0, entry)
        // 每个房间最多保留 24 条，总上限 120 条
        val counts = HashMap<String, Int>()
        val kept = ArrayList<HistoryEntry>()
        for (it in list) {
            val key = normRoom(it.room.orEmpty())
            val cnt = counts[key] ?: 0
            if (cnt < 24) { kept.add(it); counts[key] = cnt + 1 }
            if (kept.size >= 120) break
        }
        prefs(c).edit().putString("history", gson.toJson(kept)).apply()
    }

    fun nickname(c: Context): String = prefs(c).getString("nick", "") ?: ""

    fun setNickname(c: Context, n: String) {
        prefs(c).edit().putString("nick", n.trim().take(16)).apply()
    }

    /** Syncplay 服务器地址（默认公共服务器 syncplay.pl；局域网自建可填电脑 IP） */
    fun syncHost(c: Context): String {
        val h = prefs(c).getString("sync_host", "")?.trim().orEmpty()
        return h.ifEmpty { DEFAULT_SYNC_HOST }
    }

    fun setSyncHost(c: Context, host: String) {
        val h = host.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
        prefs(c).edit().putString("sync_host", if (h == DEFAULT_SYNC_HOST) "" else h).apply()
    }

    /** 房主代取链下发开关：房主把已解析直链广播给成员，成员免各自解析（默认开） */
    fun shareDirectLink(c: Context): Boolean = prefs(c).getBoolean("share_link", true)

    fun setShareDirectLink(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("share_link", on).apply()
    }

    /** 夸克网盘登录 Cookie（账号级凭证，仅本地保存，播放私有文件时随 Referer/UA 一起带） */
    fun quarkCookie(c: Context): String = prefs(c).getString("quark_cookie", "")?.trim().orEmpty()

    fun setQuarkCookie(c: Context, cookie: String) {
        prefs(c).edit().putString("quark_cookie", QuarkParser.cleanCookie(cookie)).apply()
    }

    // ============ 弹幕源（端侧能力，仅本机保存，不随 Syncplay 房间传） ============
    /** 自建弹幕源：御坂 / 弹弹play 兼容 API，url 填到 /api/v1/<Token> 这一层 */
    data class DanmakuSource(
        val id: String,
        val name: String,
        val url: String,
        val enabled: Boolean = true
    )

    /** 内置「B站登录搜索」源开关（默认开；朋友端零配置即可用） */
    fun biliSearchDanmaku(c: Context): Boolean = prefs(c).getBoolean("dm_bili_search", true)
    fun setBiliSearchDanmaku(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("dm_bili_search", on).apply()
    }

    fun danmakuSources(c: Context): List<DanmakuSource> {
        val s = prefs(c).getString("danmaku_sources", null) ?: return emptyList()
        return try {
            val t = object : TypeToken<List<DanmakuSource>>() {}.type
            gson.fromJson<List<DanmakuSource>>(s, t) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveDanmakuSources(c: Context, list: List<DanmakuSource>) {
        prefs(c).edit().putString("danmaku_sources", gson.toJson(list)).apply()
    }

    fun addDanmakuSource(c: Context, name: String, url: String): DanmakuSource {
        val e = DanmakuSource(
            id = "dm_${System.currentTimeMillis()}_${(1..4).map { kotlin.random.Random.nextInt(36).toString(36) }.joinToString("")}",
            name = name.trim().take(24),
            url = url.trim().trimEnd('/')
        )
        saveDanmakuSources(c, danmakuSources(c) + e)
        return e
    }

    fun removeDanmakuSource(c: Context, id: String) {
        saveDanmakuSources(c, danmakuSources(c).filter { it.id != id })
    }

    fun setDanmakuSourceEnabled(c: Context, id: String, on: Boolean) {
        saveDanmakuSources(c, danmakuSources(c).map { if (it.id == id) it.copy(enabled = on) else it })
    }

    /** 已启用的弹幕源数量（含内置 B站搜索），用于「我的」页副标题 */
    fun enabledDanmakuSourceCount(c: Context): Int =
        (if (biliSearchDanmaku(c)) 1 else 0) + danmakuSources(c).count { it.enabled }

    /** 弹幕屏蔽关键词：逗号/换行/分号分隔，命中即不显示 */
    fun danmakuBlockWords(c: Context): String =
        prefs(c).getString("dm_block_words", "") ?: ""
    fun setDanmakuBlockWords(c: Context, s: String) {
        prefs(c).edit().putString("dm_block_words", s).apply()
    }

    /** 中文简繁转换：0 不转换 / 1 转简体 / 2 转繁体 */
    fun danmakuConvertMode(c: Context): Int = prefs(c).getInt("dm_convert_mode", 0)
    fun setDanmakuConvertMode(c: Context, mode: Int) {
        prefs(c).edit().putInt("dm_convert_mode", mode).apply()
    }

    /** 当前片源的手动匹配结果（用户手动选过作品/集后记住，避免下次自动又配错） */
    data class DanmakuMatchState(
        val sourceId: String,        // 弹幕源 id（"bili" = 内置 B站登录搜索；"iqiyi"/"tencent"/"renren" = 内置兜底源）
        val animeId: String,
        val animeTitle: String,
        val episodeId: String,
        val episodeTitle: String,
        val offsetSec: Int = 0
    )

    private fun matchKey(title: String, page: Int, pagePart: String): String =
        "$title|$page|${pagePart.take(40)}"

    fun danmakuMatchState(c: Context, title: String, page: Int, pagePart: String): DanmakuMatchState? {
        val s = prefs(c).getString("dm_match_state", null) ?: return null
        return try {
            val t = object : TypeToken<MutableMap<String, DanmakuMatchState>>() {}.type
            val map = gson.fromJson<MutableMap<String, DanmakuMatchState>>(s, t) ?: return null
            map[matchKey(title, page, pagePart)]
        } catch (_: Exception) {
            null
        }
    }

    fun setDanmakuMatchState(c: Context, title: String, page: Int, pagePart: String, st: DanmakuMatchState) {
        val s = prefs(c).getString("dm_match_state", null)
        val map = try {
            val t = object : TypeToken<MutableMap<String, DanmakuMatchState>>() {}.type
            (if (s != null) gson.fromJson<MutableMap<String, DanmakuMatchState>>(s, t) else null)
                ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
        map[matchKey(title, page, pagePart)] = st
        // 只保留最近 120 条，避免无限增长（LinkedHashMap 保持插入顺序，淘汰最早的）
        while (map.size > 120) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        prefs(c).edit().putString("dm_match_state", gson.toJson(map)).apply()
    }

    fun clearDanmakuMatchState(c: Context, title: String, page: Int, pagePart: String) {
        val s = prefs(c).getString("dm_match_state", null) ?: return
        val map = try {
            val t = object : TypeToken<MutableMap<String, DanmakuMatchState>>() {}.type
            gson.fromJson<MutableMap<String, DanmakuMatchState>>(s, t) ?: return
        } catch (_: Exception) {
            return
        }
        map.remove(matchKey(title, page, pagePart))
        prefs(c).edit().putString("dm_match_state", gson.toJson(map)).apply()
    }

    // ============ 房间销毁（房主与成员全部退出后 5 分钟销毁，销毁后无法用该房间码重建） ============

    private fun longMap(c: Context, key: String): MutableMap<String, Long> {
        val s = prefs(c).getString(key, null) ?: return mutableMapOf()
        return try {
            val t = object : TypeToken<MutableMap<String, Long>>() {}.type
            gson.fromJson<MutableMap<String, Long>>(s, t) ?: mutableMapOf()
        } catch (_: Exception) {
            mutableMapOf()
        }
    }

    private fun saveLongMap(c: Context, key: String, m: Map<String, Long>) {
        prefs(c).edit().putString(key, gson.toJson(m)).apply()
    }

    /** 记录/读取某房间的房主昵称（房主创建时写入；重进/改名后仍认自己是房主） */
    fun setRoomOwner(c: Context, code: String, nickname: String) {
        prefs(c).edit().putString("room_owner_${normRoom(code)}", nickname).apply()
    }
    fun roomOwner(c: Context, code: String): String =
        prefs(c).getString("room_owner_${normRoom(code)}", "") ?: ""

    /** 房主退出房间二次确认（默认开，防误触解散房间） */
    fun ownerExitConfirm(c: Context): Boolean = prefs(c).getBoolean("owner_exit_confirm", true)
    fun setOwnerExitConfirm(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("owner_exit_confirm", on).apply()
    }

    /** 尚未到期、等待销毁的房间：房间码 -> 到期时间戳（毫秒） */
    fun pendingDestroyDeadlines(c: Context): Map<String, Long> = longMap(c, "room_destroy_pending")

    fun isRoomDestroyed(c: Context, code: String): Boolean =
        longMap(c, "room_destroyed").containsKey(normRoom(code))

    /** 房间已空：登记 5 分钟后销毁 */
    fun scheduleRoomDestroy(c: Context, code: String, afterMs: Long = 300_000L) {
        val k = normRoom(code)
        if (k.isEmpty()) return
        val m = longMap(c, "room_destroy_pending")
        m[k] = System.currentTimeMillis() + afterMs
        saveLongMap(c, "room_destroy_pending", m)
    }

    fun cancelRoomDestroy(c: Context, code: String) {
        val k = normRoom(code)
        val m = longMap(c, "room_destroy_pending")
        if (m.remove(k) != null) saveLongMap(c, "room_destroy_pending", m)
    }

    /** 立即销毁：删除房间记录/片源记录，并标记为已销毁（之后无法用该房间码重建） */
    fun destroyRoomNow(c: Context, code: String) {
        val k = normRoom(code)
        if (k.isEmpty()) return
        removeRoom(c, k)
        prefs(c).edit().remove("room_src_$k").remove("room_owner_$k").apply()
        val p = longMap(c, "room_destroy_pending")
        p.remove(k)
        saveLongMap(c, "room_destroy_pending", p)
        val d = longMap(c, "room_destroyed")
        d[k] = System.currentTimeMillis()
        saveLongMap(c, "room_destroyed", d)
    }

    /** 处理已到期的销毁登记，返回本次销毁数量 */
    fun processPendingDestroy(c: Context): Int {
        val now = System.currentTimeMillis()
        val p = longMap(c, "room_destroy_pending")
        val due = p.filter { it.value <= now }.keys.toList()
        for (k in due) destroyRoomNow(c, k)
        return due.size
    }

    // ---- 外观主题（Clean 规范）：0 跟随系统 / 1 深色 / 2 浅色 ----
    fun themeMode(c: Context): Int = prefs(c).getInt("clean_theme_mode", 0)
    fun setThemeMode(c: Context, mode: Int) { prefs(c).edit().putInt("clean_theme_mode", mode).apply() }

    // ---- 夸克整季分 P 映射（只存在房主本机，协议零新增）----
    // 分 P 的房间 fileId 仍是 `quark|<该集fid>`，切 P 走现成的换源管道，
    // 安卓/iOS 成员端都按「房主换了一部片」跟随，天然保持进度/暂停同步。
    data class QuarkPart(
        val fid: String,
        val name: String,      // 集数标签，如 S01E01
        val subFid: String = "",
        val subName: String = ""
    )
    data class QuarkSeries(
        val dirFid: String,
        val dirName: String,
        val parts: List<QuarkPart>
    )

    /** 以每一集的 fid 为键各存一份映射，切 P 时 O(1) 命中，不需扫表 */
    fun setQuarkSeries(c: Context, dirFid: String, dirName: String, parts: List<QuarkPart>) {
        if (dirFid.isEmpty() || parts.size < 2) return
        val capped = parts.take(300)
        val json = Gson().toJson(QuarkSeries(dirFid, dirName, capped))
        val ed = prefs(c).edit()
        for (p in capped) ed.putString("quark_v2s_${p.fid}", json)
        ed.apply()
    }

    fun quarkSeries(c: Context, videoFid: String): QuarkSeries? {
        if (videoFid.isEmpty()) return null
        val json = prefs(c).getString("quark_v2s_$videoFid", "") ?: ""
        if (json.isEmpty()) return null
        return try { Gson().fromJson(json, QuarkSeries::class.java) } catch (_: Exception) { null }
    }

    const val DEFAULT_SYNC_HOST = "syncplay.pl"
    const val SYNC_PORT = 8995
}

