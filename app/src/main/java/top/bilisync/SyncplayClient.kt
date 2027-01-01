package top.bilisync.clean

import android.os.Handler
import android.os.Looper
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Syncplay 协议客户端 —— 逐段对照 Syncplay 官方源码实现
 * （ref/syncplay/syncplay/protocols.py 的 SyncClientProtocol / PingService，
 *   以及 client.py 的 sync 状态机由上层 PlayerActivity 实现）。
 *
 * 关键对齐点：
 *  1. Hello：version 固定 "1.2.255"（1.2.X 兼容标记），realversion 为真实版本 "1.7.6"；
 *     features 与 client.py#getFeatures 同构（featureList/chat/uiMode/...）。
 *  2. PingService：rtt 移动平均权重 0.85；forwardDelay = avrRtt/2 + (rtt - senderRtt)（当 senderRtt < rtt）。
 *  3. 收到 State 立刻回显一次 State（带 ping.latencyCalculation），不节流。
 *  4. sendState：仅当 clientIgnoringOnTheFly == 0 或 serverIgnoringOnTheFly != 0 时才带 playstate；
 *     stateChange 时先 clientIgnoringOnTheFly += 1 再把新值放进 ignoringOnTheFly 发出。
 *  5. 服务器 State 携带的 ignoringOnTheFly.client 与本地计数一致时，清零本地计数（解除忽略）。
 *
 * 线程模型：网络读写固定在 "syncplay-io" 线程；所有状态变量与回调统一在主线程处理（ui{}）。
 */
class SyncplayClient(
    private val host: String,
    private val port: Int,
    private val username: String,
    private val room: String,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onStatus(text: String)
        fun onConnection(connected: Boolean)
        fun onUsers(users: List<String>)
        fun onChat(username: String, message: String)
        /** 房间内其他成员切换了倍速（通过 Chat 通道的私有控制消息同步） */
        fun onRemoteSpeed(speed: Float) {}
        /** 收到房主下发的直链信息（Chat 分片重组后的完整 JSON），成员可直接拉流免各自解析 */
        fun onRemoteDirectLink(json: String) {}
        /** 房间内其他成员切换了片源（Set.user[*].file，成员主动切换，立即跟随） */
        fun onRemoteFile(fileId: String) {}
        /** List 全量快照里看到的他方片源（可能残留尚未刷新 Set.file 的旧成员片源，需结合换源保护窗口） */
        fun onRemoteFileList(fileId: String) { onRemoteFile(fileId) }
        /** List 快照里没有任何其他成员的片源（房间当前无人在播，可用于恢复本机上次片源） */
        fun onRoomListWithoutFile() {}
        /** List 快照里正在播片源成员的当前进度（秒）：新成员握手时早于首条 State 到达，用于起播不回到开头；
         *  fromOwner=true 表示该进度来自房主（切 P 跟随起播只认房主进度） */
        fun onRoomListState(position: Double, paused: Boolean, fromOwner: Boolean = false) {}
        /** 远端全局状态；position 单位秒，messageAge 单位秒（已含 forwardDelay） */
        fun onGlobalState(position: Double, paused: Boolean, doSeek: Boolean, setBy: String?, messageAge: Double)
        /** 收到房主昵称声明（SYNCOWNER|）：标记房主并只跟随房主片源 */
        fun onRoomOwner(nickname: String) {}
        /** 房主退出广播房间销毁（SYNCDESTROY|）：成员立即退房并标记房间销毁 */
        fun onRoomDestroy() {}
        /** 新成员已对齐房主进度，请求房主自动启播（SYNCREQPLAY|）：仅房主响应，统一发播放态 */
        fun onRequestOwnerPlay() {}
        /** 本地播放器当前状态；回显与主动上报都从这里取 */
        fun getLocalState(): LocalState?
    }
    data class LocalState(val position: Double, val paused: Boolean, val doSeek: Boolean = false)

    private val gson = Gson()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    // 跨线程共享（IO 线程写入、主线程读取）：必须 @Volatile，否则主线程可能一直读到 null/false，
    // 表现为 Hello 能发出去但之后的 State 全部静默丢失 → 服务器 12.5 秒超时踢人
    @Volatile private var socket: Socket? = null
    private var writer: PrintWriter? = null
    /** 发送队列：网络写必须在 IO 线程（主线程写 socket 会抛 NetworkOnMainThreadException） */
    private val sendQueue = LinkedBlockingQueue<String>()
    private var fileIdentity: String = ""
    private var fileDuration: Double = 0.0
    /** 房主昵称（由上层同步）：非空时只接受房主的片源/换源指令，成员无法改片源 */
    @Volatile var roomOwner: String = ""
    @Volatile private var logged = false
    private var lastReportedRemoteFile = ""
    /** 房间成员快照（主线程访问）：用户名 -> 片源名。Set 只带单个用户增量，必须本地维护完整名单 */
    private val userList = LinkedHashMap<String, String>()
    @Volatile private var rxCount = 0
    @Volatile private var txStateCount = 0
    // 用户主动断开标志 + 连接代次（断线自动重连时让旧的收发线程自然退出）
    @Volatile private var stopped = false
    @Volatile private var connGen = 0

    /** 是否参与同步（关闭 = 独立播放：不上报进度、也不应用远端状态） */
    @Volatile
    var stateEnabled = true

    /** 协议诊断日志（RX/TX State 落 main.log，定位掉线用） */
    @Volatile
    var diag = true

    // ---- 以下状态只在主线程访问 ----
    private var clientIgnoringOnTheFly = 0
    private var serverIgnoringOnTheFly = 0
    private var pendingLatencyCalculation: Double? = null

    // PingService（protocols.py）
    @Volatile private var rtt = 0.0
    @Volatile private var avrRtt = 0.0
    @Volatile private var forwardDelay = 0.0

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private fun status(text: String) = ui { callbacks.onStatus(text) }

    fun start(fileId: String, durationSec: Double = 0.0) {
        fileIdentity = fileId
        fileDuration = durationSec
        if (running.get()) return
        stopped = false
        running.set(true)
        Thread({ runLoop() }, "syncplay-io").start()
    }

    fun stop() {
        stopped = true
        running.set(false)
        connGen++
        sendQueue.clear()
        pendingDirectLinkJson = null
        try { socket?.close() } catch (_: Exception) {}
        ui { callbacks.onConnection(false) }
    }

    /**
     * 发送片源（Set.file）。Syncplay 服务端 setFile 要求 file 为 JSON 对象
     * （{"name": 文件名, "duration": 秒数}）：发裸字符串会让服务端在广播/客户端解析时异常并断开连接。
     */
    private fun sendFileMsg() {
        if (fileIdentity.isEmpty() || !logged) return
        val f = mapOf("name" to fileIdentity, "duration" to fileDuration)
        send(mapOf("Set" to mapOf("file" to f)))
    }

    /** 切换片源（Set.file + List），服务端会向房间广播 Set.user */
    fun setFile(fileId: String, durationSec: Double = 0.0) {
        fileIdentity = fileId
        fileDuration = durationSec
        ui {
            // Hello 完成前不能发 Set：服务端未登录状态下收到 Set 会直接断开连接（实测重连必掉）
            if (!logged) return@ui
            sendFileMsg()
            requestList()
        }
    }

    /** 跟随远端片源时只更新本机 fileIdentity（让 List 过滤/握手补发正确），不广播 Set.file。
     *  只有主动换源/建房 publish 才用 setFile；跟随者不回广播 + 众数选源，
     *  消除多人进房时片源在几个用户间互相 Set.file 来回对调的正反馈震荡。 */
    fun adoptFile(fileId: String, durationSec: Double = 0.0) {
        if (fileId.isEmpty()) return
        fileIdentity = fileId
        if (durationSec > 0) fileDuration = durationSec
    }

    /** 发送房间聊天消息（Chat 的值直接是字符串） */
    fun sendChat(message: String) {
        val trimmed = message.trim().take(150)
        if (trimmed.isEmpty() || !logged) return
        ui { send(mapOf("Chat" to trimmed)) }
    }

    /**
     * 同步倍速：Syncplay 服务端广播 State 时会重建 playstate（只保留 position/paused/doSeek），
     * 自定义字段会被丢掉，所以倍速借 Chat 通道发一条带不可见前缀的控制消息，我们自己的客户端拦截不显示。
     */
    fun sendSpeed(speed: Float) {
        if (!logged) return
        val s = String.format(java.util.Locale.US, "%.2f", speed)
        ui { send(mapOf("Chat" to (SPEED_PREFIX + s))) }
    }

    /** 房主广播自己的昵称，成员据此标记「房主」并只跟随房主片源/换源指令 */
    fun sendOwner(nickname: String) {
        if (!logged || nickname.isEmpty()) return
        val payload = OWNER_PREFIX + nickname
        if (payload.length > 148) return
        ui { send(mapOf("Chat" to payload)) }
    }

    /** 房主退出时广播房间销毁指令，成员收到后立即退房并标记房间销毁。
     *  用真实 Syncplay 房间名（可能带 -PIN）做载荷，与成员端 `room.trim()` 校验一致。 */
    fun sendRoomDestroy(code: String = room.trim()) {
        val target = code.ifEmpty { room.trim() }
        if (!logged || target.isEmpty()) return
        val payload = DESTROY_PREFIX + target
        if (payload.length > 148) return
        ui { send(mapOf("Chat" to payload)) }
    }

    /** 新成员对齐房主进度后请求房主自动启播（带房间码防串房，仅房主端响应） */
    fun sendRequestOwnerPlay() {
        if (!logged) return
        val payload = REQPLAY_PREFIX + room.trim()
        if (payload.length > 148) return
        ui { send(mapOf("Chat" to payload)) }
    }

    /**
     * 房主代取链下发：把已解析好的直链 JSON 切成 ≤140 字符的片，借 Chat 通道广播给房间成员。
     * 服务端 MAX_CHAT_MESSAGE_LENGTH=150，超长会被 truncateText 截断，所以必须分片；
     * 成员收到后按 token + 序号重组，直接拿视频/音频 URL 拉流，免各自解析（避开 412 / PCDN / 卡顿）。
     * 直链只含 B 站公开 CDN 地址（校验 URL 签名 + 固定 Referer/UA，不绑 Cookie），属资源级短期权限。
     */
    /** 握手前先排队的直链（首条 applyResult 可能早于 syncClient 握手完成） */
    @Volatile private var pendingDirectLinkJson: String? = null

    fun sendDirectLink(json: String) {
        if (!logged) {
            pendingDirectLinkJson = json
            return
        }
        emitDirectLink(json)
    }

    private fun emitDirectLink(json: String) {
        val token = (System.currentTimeMillis() % 1000000).toString(36).padStart(4, '0')
        val chunkMax = 120
        val total = (json.length + chunkMax - 1) / chunkMax
        if (total <= 0 || total > 60) return
        for (i in 0 until total) {
            val chunk = json.substring(i * chunkMax, minOf((i + 1) * chunkMax, json.length))
            val payload = "$LINK_PREFIX$token|$i/$total|$chunk"
            if (payload.length > 148) return
            ui { send(mapOf("Chat" to payload)) }
        }
    }

    /** 握手完成后补发排队中的直链（在 TX 线程调用，保证分片顺序） */
    private fun flushPendingDirectLink() {
        pendingDirectLinkJson?.let { json ->
            pendingDirectLinkJson = null
            emitDirectLink(json)
        }
    }

    /** 直链分片重组缓冲（只在 IO 线程访问）：token -> (序号 -> 片段, 总片数) */
    private val linkAssembly = HashMap<String, Pair<MutableMap<Int, String>, Int>>()

    private fun handleLinkChunk(rest: String) {
        val p1 = rest.indexOf('|')
        if (p1 < 0) return
        val token = rest.substring(0, p1)
        val p2 = rest.indexOf('|', p1 + 1)
        if (p2 < 0) return
        val range = rest.substring(p1 + 1, p2)
        val slash = range.indexOf('/')
        if (slash < 0) return
        val idx = range.substring(0, slash).toIntOrNull() ?: return
        val total = range.substring(slash + 1).toIntOrNull() ?: return
        if (total <= 0 || total > 60 || idx < 0 || idx >= total) return
        val chunk = rest.substring(p2 + 1)
        val entry = linkAssembly.getOrPut(token) { Pair(HashMap(), total) }
        if (entry.second != total) return
        entry.first[idx] = chunk
        if (entry.first.size == total) {
            linkAssembly.remove(token)
            val full = StringBuilder()
            for (i in 0 until total) full.append(entry.first[i] ?: "")
            ui { callbacks.onRemoteDirectLink(full.toString()) }
        }
        if (linkAssembly.size > 8) linkAssembly.remove(linkAssembly.keys.first())
    }

    /**
     * 主动上报本地状态变更（用户播放/暂停/拖动/±10s/切 P），stateChange=true。
     * 对齐 client.py：updatePlayerStatus 中 pauseChange 或 seeked 时 sendState(..., stateChange=True)。
     */
    fun reportState(doSeek: Boolean) {
        if (!logged || !stateEnabled) return
        ui {
            val local = callbacks.getLocalState() ?: return@ui
            sendState(local.position, local.paused, doSeek, null, stateChange = true)
        }
    }

    /** 心跳：未变化时只发 ping 回显（不带 stateChange、不打扰 ignoring 计数） */
    fun sendStateNow() {
        if (!logged || !stateEnabled) return
        ui {
            // 等待片源 / 预览暂停 / 缓冲中时 getLocalState() 为 null：此时只发带 ping 的保活 State，
            // 不带 playstate（position/paused 传 null，sendState 会省略 playstate 字段）。
            // 服务端 12.5 秒收不到 State 会把我们踢出房间，所以 State 心跳必须继续发；
            // 但若填 (0, paused=true) 参与全局进度，服务端取 min 会把整个房间进度拉回 0
            // 并暂停所有人（与 localStateForSync 返回 null 的初衷自相矛盾）。
            val local = callbacks.getLocalState()
            sendState(local?.position, local?.paused, local?.doSeek ?: false, null, stateChange = false)
        }
    }

    private fun runLoop() {
        var failStreak = 0
        while (!stopped && running.get()) {
            val gen = ++connGen
            val ok = runOnce(gen)
            logged = false
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            writer = null
            sendQueue.clear()
            if (stopped || !running.get()) break
            failStreak = if (ok) 1 else failStreak + 1
            ui { callbacks.onConnection(false) }
            status("同步连接已断开，自动重连中（当前片源保持不变）…")
            try { Thread.sleep(if (failStreak >= 3) 4000L else 1500L) } catch (_: Exception) {}
        }
        logged = false
        running.set(false)
        connGen++
        try { socket?.close() } catch (_: Exception) {}
        ui { callbacks.onConnection(false) }
    }

    /** 单次连接会话：返回本次是否收到过服务端数据（用于重连退避） */
    private fun runOnce(gen: Int): Boolean {
        var gotData = false
        try {
            status("连接 $host:$port ...")
            val s = Socket(host, port)
            s.soTimeout = 0
            socket = s
            val w = PrintWriter(OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true)
            writer = w
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))

            // 独立发送线程：所有 TX 都经 sendQueue 在这里写 socket，避免主线程网络 IO 异常
            Thread({
                while (running.get() && !stopped && connGen == gen) {
                    try {
                        val line = sendQueue.poll(300, TimeUnit.MILLISECONDS) ?: continue
                        w.print(line + "\r\n")
                        w.flush()
                        if (w.checkError()) status("TX 写入失败（连接异常）：" + line.take(40))
                    } catch (_: Exception) {
                    }
                }
            }, "syncplay-tx-$gen").start()

            sendHello()
            status("已连接，进入房间 $room")

            Thread({
                while (running.get() && !stopped && connGen == gen) {
                    try { Thread.sleep(1000) } catch (_: Exception) { break }
                    if (logged) sendStateNow()
                }
            }, "syncplay-heartbeat-$gen").start()

            while (running.get() && !stopped && connGen == gen) {
                val line = reader.readLine() ?: break
                gotData = true
                rxCount++
                if (line.isBlank()) continue
                try {
                    handleMessages(JsonParser.parseString(line).asJsonObject)
                } catch (e: Exception) {
                    status("忽略异常消息：${e.message}")
                }
            }
            status("连接已断开 rx=$rxCount txState=$txStateCount")
        } catch (e: Exception) {
            status("连接失败：${e.message}")
        }
        return gotData
    }

    // ==================== 发送 ====================

    private fun sendHello() {
        // 对照 protocols.py#SyncClientProtocol.sendHello + client.py#getFeatures
        val features = mapOf(
            "sharedPlaylists" to false,
            "chat" to true,
            "uiMode" to "desktop",
            "featureList" to true,
            "readiness" to false,
            "managedRooms" to false,
            "persistentRooms" to false,
            "setOthersReadiness" to false
        )
        send(
            mapOf(
                "Hello" to mapOf(
                    "username" to username,
                    "room" to mapOf("name" to room),
                    "version" to "1.2.255",
                    "realversion" to "1.7.6",
                    "features" to features
                )
            )
        )
    }

    /**
     * 对照 protocols.py#syncClientProtocol.sendState：
     * position/paused 可空；stateChange=true 时先递增 clientIgnoringOnTheFly 再把新计数发出去。
     */
    private fun sendState(
        position: Double?,
        paused: Boolean?,
        doSeek: Boolean,
        latencyCalculation: Double?,
        stateChange: Boolean
    ) {
        if (!logged) return
        val state = mutableMapOf<String, Any>()

        val clientIgnoreIsNotSet = clientIgnoringOnTheFly == 0 || serverIgnoringOnTheFly != 0
        if (clientIgnoreIsNotSet && position != null && paused != null) {
            val play = mutableMapOf<String, Any>(
                "position" to position,
                "paused" to paused
            )
            if (doSeek) play["doSeek"] = true
            state["playstate"] = play
        }

        val ping = mutableMapOf<String, Any>(
            "clientLatencyCalculation" to nowSeconds(),
            "clientRtt" to rtt
        )
        if (latencyCalculation != null && latencyCalculation != 0.0) {
            ping["latencyCalculation"] = latencyCalculation
        }
        state["ping"] = ping

        if (stateChange) clientIgnoringOnTheFly += 1

        if (serverIgnoringOnTheFly != 0 || clientIgnoringOnTheFly != 0) {
            val ignore = mutableMapOf<String, Int>()
            if (serverIgnoringOnTheFly != 0) {
                ignore["server"] = serverIgnoringOnTheFly
                serverIgnoringOnTheFly = 0
            }
            if (clientIgnoringOnTheFly != 0) {
                ignore["client"] = clientIgnoringOnTheFly
            }
            state["ignoringOnTheFly"] = ignore
        }
        if (diag) status("TX State " + gson.toJson(mapOf("State" to state)).take(220))
        send(mapOf("State" to state))
    }

    @Synchronized
    private fun send(map: Map<String, Any?>) {
        sendRaw(gson.toJson(map))
    }

    /**
     * 发送原始 JSON 行。注意：Gson 默认不序列化 null 值，`mapOf("List" to null)` 会被打成 `{}`，
     * 服务器对空对象不做任何响应 → 永远收不到 List（房间成员+已有片源快照）。
     * 因此 List 请求必须用本方法原样发送 `{"List":null}`。
     */
    @Synchronized
    private fun sendRaw(line: String) {
        // 握手前只允许发 Hello：服务端对未登录连接发来的其它消息会直接断开（Set/State 都不行）
        if (!logged && !line.startsWith("{\"Hello\"")) {
            status("丢弃握手前消息：${line.take(80)}")
            return
        }
        if (line.startsWith("{\"State\"")) txStateCount++
        if (line.startsWith("{\"Hello\"") || line.startsWith("{\"Set\"") || line.startsWith("{\"Chat\"") || line.startsWith("{\"List\"")) {
            status("TX " + line.take(180))
        }
        // 只入队不直接写 socket：socket write 由 syncplay-tx 线程执行（主线程写会 NetworkOnMainThreadException）
        if (sendQueue.size > 200) return
        sendQueue.offer(line)
    }

    private fun requestList() {
        sendRaw("{\"List\":null}")
    }

    // ==================== 接收 ====================

    private fun handleMessages(msg: JsonObject) {
        if (diag) status("RX " + msg.toString().take(220))
        for (entry in msg.entrySet()) {
            when (entry.key) {
                "Hello" -> {
                    val hello = entry.value.asJsonObject
                    ui {
                        logged = true
                        // 新连接：清空成员快照与片源去重（List 会返回房间完整成员与片源）
                        userList.clear()
                        lastReportedRemoteFile = ""
                        val feats = hello.getAsJsonObject("features")
                        val motd = hello.get("motd")?.takeIf { it.isJsonPrimitive }?.asString
                        if (!motd.isNullOrBlank()) callbacks.onStatus("服务器公告：$motd")
                        callbacks.onStatus("已加入房间 $room")
                        callbacks.onConnection(true)
                        // 对照 protocols.py#handleHello：sendFile() + List
                        sendFileMsg()
                        requestList()
                        flushPendingDirectLink()
                    }
                }
                "State" -> entry.value.asJsonObject?.let { handleState(it) }
                "Set" -> entry.value.asJsonObject?.let { handleSet(it) }
                "List" -> handleList(entry.value)
                "Chat" -> {
                    val obj = entry.value
                    if (obj.isJsonObject) {
                        val msg = obj.asJsonObject.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
                        val user = obj.asJsonObject.get("username")?.takeIf { it.isJsonPrimitive }?.asString ?: "未知"
                        when {
                            msg.startsWith(SPEED_PREFIX) -> {
                                // 倍速控制消息：不显示为聊天，交给上层设置播放速度
                                val sp = msg.removePrefix(SPEED_PREFIX).trim().toFloatOrNull()
                                if (sp != null && sp >= 0.25f && sp <= 4.0f) {
                                    ui { callbacks.onRemoteSpeed(sp) }
                                }
                            }
                            msg.startsWith(LINK_PREFIX) -> {
                                // 房主直链分片：不显示为聊天，收齐后回调上层。
                                // Syncplay 会把 Chat 广播回发送者自身：自己的直链无需再接收处理，
                                // 否则每发一次链接都会触发一轮 onRemoteDirectLink→apply（风暴/新旧片源回跳）
                                if (user != username) {
                                    // 自愈认主：服务器不回放历史聊天，后加入的成员收不到 SYNCOWNER 广播；
                                    // 协议上只有房主会发直链（SYNCLINK），roomOwner 为空时以直链发送者认主
                                    if (roomOwner.isEmpty() && user.isNotEmpty()) {
                                        roomOwner = user
                                        ui { callbacks.onRoomOwner(user) }
                                    }
                                    handleLinkChunk(msg.removePrefix(LINK_PREFIX))
                                }
                            }
                            msg.startsWith(OWNER_PREFIX) -> {
                                // 房主声明：忽略自身回显；发送者必须就是被声明的昵称本人（防冒名声明房主）
                                if (user != username) {
                                    val owner = msg.removePrefix(OWNER_PREFIX).trim()
                                    if (owner.isNotEmpty() && user == owner) ui { callbacks.onRoomOwner(owner) }
                                }
                            }
                            msg.startsWith(DESTROY_PREFIX) -> {
                                // 房主解散房间：忽略自身回显、房间码匹配；已知房主时只接受房主本人发的销毁
                                if (user != username &&
                                    (roomOwner.isEmpty() || user == roomOwner)) {
                                    val code = msg.removePrefix(DESTROY_PREFIX).trim()
                                    if (code == room.trim()) ui { callbacks.onRoomDestroy() }
                                }
                            }
                            msg.startsWith(REQPLAY_PREFIX) -> {
                                // 新成员对齐进度后请求房主启播：忽略自身回显、房间码匹配；上层仅房主响应
                                if (user != username) {
                                    val code = msg.removePrefix(REQPLAY_PREFIX).trim()
                                    if (code == room.trim()) ui { callbacks.onRequestOwnerPlay() }
                                }
                            }
                            else -> ui { callbacks.onChat(user, msg) }
                        }
                    }
                }
                "Error" -> {
                    val m = entry.value.asJsonObject?.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "未知错误"
                    status("服务器错误：$m")
                }
            }
        }
    }

    /**
     * 对照 protocols.py#handleState：
     * 处理 ignoringOnTheFly、ping(latencyCalculation/clientLatencyCalculation)，
     * 若 playstate 完整且未被忽略 → 回调上层应用；无论是否忽略，立即回显一份 State。
     */
    private fun handleState(raw: JsonObject) {
        val ignore = raw.getAsJsonObject("ignoringOnTheFly")
        val play = raw.getAsJsonObject("playstate")
        val ping = raw.getAsJsonObject("ping")

        // 计算 RTT / messageAge 可以留在 IO 线程（只涉及 pingService 的数值）
        var messageAge = forwardDelay
        var latencyCalculation: Double? = null
        if (ping != null) {
            if (ping.has("latencyCalculation") && !ping.get("latencyCalculation").isJsonNull) {
                latencyCalculation = ping.get("latencyCalculation").asDouble
            }
            if (ping.has("clientLatencyCalculation") && !ping.get("clientLatencyCalculation").isJsonNull) {
                val ts = ping.get("clientLatencyCalculation").asDouble
                val senderRtt = ping.get("serverRtt")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
                receiveMessage(ts, senderRtt)
                messageAge = forwardDelay
            }
        }

        val position: Double? = if (play != null && play.has("position") && !play.get("position").isJsonNull)
            play.get("position").asDouble else null
        val paused: Boolean? = if (play != null && play.has("paused") && !play.get("paused").isJsonNull)
            play.get("paused").asBoolean else null
        val doSeek = play != null && play.has("doSeek") && !play.get("doSeek").isJsonNull && play.get("doSeek").asBoolean
        val setBy = if (play != null && play.has("setBy") && !play.get("setBy").isJsonNull) play.get("setBy").asString else null

        ui {
            if (ignore != null) {
                if (ignore.has("server") && !ignore.get("server").isJsonNull) {
                    serverIgnoringOnTheFly = ignore.get("server").asInt
                    clientIgnoringOnTheFly = 0
                } else if (ignore.has("client") && !ignore.get("client").isJsonNull) {
                    if (ignore.get("client").asInt == clientIgnoringOnTheFly) clientIgnoringOnTheFly = 0
                }
            }
            if (position != null && paused != null && clientIgnoringOnTheFly == 0) {
                callbacks.onGlobalState(position, paused, doSeek, setBy, messageAge)
            }
            // 对照源码：handleState 末尾无条件回显一份本地 State（带 latencyCalculation）
            val local = callbacks.getLocalState()
            sendState(local?.position, local?.paused, local?.doSeek ?: false, latencyCalculation, stateChange = false)
        }
    }

    private fun handleSet(set: JsonObject) {
        ui {
            set.getAsJsonObject("user")?.let { users ->
                handleUsers(users)
                callbacks.onUsers(userList.keys.toList())
            }
            set.getAsJsonObject("room")?.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.let {
                callbacks.onStatus("房间：$it")
            }
        }
    }

    /** file 字段：官方 1.7.x 发对象 {"name","duration"}，兼容旧的裸字符串；空/缺省返回 "" */
    private fun fileNameOf(f: JsonElement?): String {
        if (f == null || f.isJsonNull) return ""
        return when {
            f.isJsonPrimitive -> f.asString
            f.isJsonObject -> f.asJsonObject.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            else -> ""
        }
    }

    /**
     * 对照 protocols.py#_SetUser：Set.user 只包含「发生变化的单个用户」：
     * { 用户名: { room, file, event: {joined} / {left} } }。
     * 因此必须自己维护 userList 增量（joined 加入 / left 移除 / 其它为改片源），
     * 再挑出第一个非本地、非空、未上报过的片源通知上层跟随。
     */
    /** 确定性众数选源：统计房间所有在线用户的有效片源，取出现次数最多的；
     *  平局按字典序取最小，保证所有客户端对同一份用户表算出完全一致的权威片源，
     *  避免「取第一个与自己不同」在多人进房时互相跟随、片源来回对调的震荡。 */
    private fun majorityFile(): String {
        val counts = HashMap<String, Int>()
        for (file in userList.values) {
            if (file.isEmpty()) continue
            counts[file] = (counts[file] ?: 0) + 1
        }
        return counts.entries.sortedWith { a, b ->
            if (a.value != b.value) b.value - a.value else a.key.compareTo(b.key)
        }.firstOrNull()?.key.orEmpty()
    }

    private fun handleUsers(users: JsonObject) {
        // Set.user 只包含「发生变化的单个用户」：明确的主动换源/回广播指令，
        // 直接跟随该用户的 file，不参与众数投票；否则主动换源会被 List 里残留的旧片源多数票否决。
        var remoteCandidate = ""
        for (entry in users.entrySet()) {
            val name = entry.key
            val u = entry.value
            if (!u.isJsonObject) continue
            val obj = u.asJsonObject
            val file = fileNameOf(obj.get("file"))
            val evEl = obj.get("event")
            val ev = if (evEl != null && evEl.isJsonObject) evEl.asJsonObject else null
            val left = ev != null && ev.has("left") && !ev.get("left").isJsonNull &&
                (!ev.get("left").isJsonPrimitive || ev.get("left").asBoolean)
            val joined = ev != null && ev.has("joined") && !ev.get("joined").isJsonNull
            if (left) {
                userList.remove(name)
                continue
            }
            val hadFile = userList.containsKey(name)
            // joined 事件通常不带 file，不能覆盖该用户已记录的片源
            if (joined && !hadFile) userList[name] = file
            else if (file.isNotEmpty() || !hadFile) userList[name] = file
            // 房主已知时只接受房主的 Set.file 换源指令；成员发来的换源一律忽略
            if (roomOwner.isNotEmpty() && name != roomOwner) continue
            if (remoteCandidate.isEmpty() && file.isNotEmpty() && file != fileIdentity) {
                remoteCandidate = file
            }
        }
        if (remoteCandidate.isNotEmpty()) {
            callbacks.onRemoteFile(remoteCandidate)
        }
    }

    /**
     * 对照 protocols.py#handleList：
     * { 房间名: { 用户名: { position, file: {name,duration} | {}, controller, ... } } }
     * 这是加入房间时获取「已在播放的房主片源」的唯一途径（服务端只会广播新的 Set.file）。
     */
    private fun handleList(list: JsonElement?) {
        if (list == null || list.isJsonNull || !list.isJsonObject) return
        ui {
            userList.clear()
            var remotePos = -1.0
            var remotePaused = false
            var ownerPos = -1.0
            var ownerPaused = false
            val myRoom = room.trim()
            list.asJsonObject.entrySet().forEach { roomEntry ->
                // 协议 List 返回服务器上所有房间：必须只取本房间，否则会串入其他房间的成员与片源
                if (roomEntry.key.trim() != myRoom) return@forEach
                val roomUsers = roomEntry.value
                if (!roomUsers.isJsonObject) return@forEach
                roomUsers.asJsonObject.entrySet().forEach { userEntry ->
                    val uname = userEntry.key
                    // 跳过持久化空房间占位用的空白用户名
                    if (uname.trim().isEmpty()) return@forEach
                    val info = userEntry.value
                    val file = if (info.isJsonObject) fileNameOf(info.asJsonObject.get("file")) else ""
                    userList[uname] = file
                    if (info.isJsonObject) {
                        val obj = info.asJsonObject
                        val p = obj.get("position")?.takeIf { it.isJsonPrimitive }?.asDouble ?: -1.0
                        val paus = obj.get("paused")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
                        // 房主进度单独记录：新成员进房优先对齐房主进度条
                        if (roomOwner.isNotEmpty() && uname == roomOwner) {
                            ownerPos = p
                            ownerPaused = paus
                        }
                        // 多个成员进度不一致时取「最长进度」（房主未知时的回退）
                        if (p > remotePos) {
                            remotePos = p
                            obj.get("paused")?.takeIf { it.isJsonPrimitive }?.asBoolean?.let { remotePaused = it }
                        }
                    }
                }
            }
            callbacks.onUsers(userList.keys.toList())
            // 房主已知时对齐房主进度，否则取房间最长进度
            val alignPos = if (ownerPos >= 0.0) ownerPos else remotePos
            val alignPaused = if (ownerPos >= 0.0) ownerPaused else remotePaused
            if (alignPos >= 0.0) callbacks.onRoomListState(alignPos, alignPaused, ownerPos >= 0.0)
            // 权威片源 = 房主的 file（房主已知时），否则退回众数
            val candidate = if (roomOwner.isNotEmpty() && !userList[roomOwner].isNullOrEmpty()) {
                userList[roomOwner]!!
            } else majorityFile()
            if (candidate.isNotEmpty() && candidate != fileIdentity) {
                callbacks.onRemoteFileList(candidate)
            } else if (candidate.isEmpty() && fileIdentity.isEmpty()) {
                callbacks.onRoomListWithoutFile()
            }
        }
    }

    /** PingService.receiveMessage 移植（PING_MOVING_AVERAGE_WEIGHT = 0.85） */
    private fun receiveMessage(timestamp: Double, senderRtt: Double) {
        if (timestamp <= 0.0) return
        rtt = nowSeconds() - timestamp
        if (rtt < 0 || senderRtt < 0) return
        if (avrRtt == 0.0) avrRtt = rtt
        avrRtt = avrRtt * PING_MOVING_AVERAGE_WEIGHT + rtt * (1 - PING_MOVING_AVERAGE_WEIGHT)
        forwardDelay = if (senderRtt < rtt) avrRtt / 2 + (rtt - senderRtt) else avrRtt / 2
    }

    private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

    companion object {
        private const val PING_MOVING_AVERAGE_WEIGHT = 0.85
        /** 倍速控制消息前缀（用 \u0001 不可见字符开头，避免和正常聊天冲突） */
        const val SPEED_PREFIX = "\u0001SYNCSPEED|"
        /** 房主代取链下发前缀（Chat 分片，成员重组后直接拉流） */
        const val LINK_PREFIX = "\u0001SYNCLINK|"
        /** 房主昵称声明前缀（Chat 控制消息，成员据此标房主并只认房主片源） */
        const val OWNER_PREFIX = "\u0001SYNCOWNER|"
        /** 房间销毁前缀（房主退出时广播，成员立即退房并标记销毁） */
        const val DESTROY_PREFIX = "\u0001SYNCDESTROY|"
        /** 新成员对齐进度后请求房主启播前缀（Chat 控制消息，仅房主响应） */
        const val REQPLAY_PREFIX = "\u0001SYNCREQPLAY|"
    }
}
