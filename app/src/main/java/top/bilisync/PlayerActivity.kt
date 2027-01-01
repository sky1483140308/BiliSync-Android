package top.bilisync.clean

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.Rational
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import java.net.URLEncoder
import java.util.Locale
import `is`.xyz.mpv.MPVLib

/** 主界面 → 播放页 的结果传递（避免大对象走 Intent） */
object PlayBridge {
    @Volatile
    var result: BiliParser.Result? = null

    @Volatile
    var page: Int = 1

    @Volatile
    var qn: Int = BiliParser.Quality.Q720

    @Volatile
    var room: String = ""

    /** 当前播放器打开的片源 ID（bili|bvid|cid），供同步层去重 */
    @Volatile
    var currentFileId: String = ""

    /** 当前账号昵称（判断 setBy 是否是自己） */
    @Volatile
    var nickname: String = ""

    // —— 同步桥：PlayerActivity 注册本地能力，MainActivity 注入上行通道与开关 ——
    @Volatile
    var playerLocalState: (() -> SyncplayClient.LocalState?)? = null
    @Volatile
    var playerOnGlobalState: ((Double, Boolean, Boolean, String?, Double) -> Unit)? = null
    @Volatile
    var playerOnRemoteFile: ((String, Boolean) -> Unit)? = null
    /** 重新进入房间且房间暂无在线片源时，用本房间上次的片源恢复播放（bvid, page） */
    @Volatile
    var playerOnRestoreSource: ((String, Int) -> Unit)? = null
    @Volatile
    var playerOnUsers: ((List<String>) -> Unit)? = null

    /** 房主身份确认/变更：通知前台播放页立即刷新成员列表的「房主」后缀 */
    @Volatile
    var playerOnRoomOwner: (() -> Unit)? = null

    /** 收到房间聊天消息（username, message）→ 播放页聊天区 */
    @Volatile
    var playerOnChat: ((String, String) -> Unit)? = null

    /** 收到房间其他成员切换倍速 */
    @Volatile
    var playerOnSpeed: ((Float) -> Unit)? = null

    /** 最近一次收到的房间倍速（新进房的播放页 onCreate 时补应用，避免错过加入瞬间的广播） */
    @Volatile
    var lastRemoteSpeed: Float = 0f

    /** 退出播放页（= 退出房间）：通知 MainActivity 断开同步连接，让服务器与房主端立刻移除本机 */
    @Volatile
    var playerOnLeaveRoom: (() -> Unit)? = null

    /** 房主解散/离开房间：MainActivity 通知前台播放页立即关闭退出（成员端） */
    @Volatile
    var playerOnRoomDestroyed: (() -> Unit)? = null

    /** 房主离线等待态（4.1）：MainActivity 房主离线定时器触发 → 通知播放页暂停+横幅；房主回归清除 */
    @Volatile
    var playerOnOwnerWaiting: ((Boolean) -> Unit)? = null

    /** 播放页发评论 → 同步客户端 Chat */
    @Volatile
    var syncSendChat: ((String) -> Unit)? = null

    /** 播放页切倍速 → 同步客户端广播倍速控制消息 */
    @Volatile
    var syncSendSpeed: ((Float) -> Unit)? = null
    @Volatile
    var syncSendRoomDestroy: ((String) -> Unit)? = null

    /** 成员对齐房主进度后 → 请求房主自动启播（走 Chat 私有信令） */
    @Volatile
    var syncSendRequestOwnerPlay: (() -> Unit)? = null
    /** 房主收到新成员启播请求 → 前台播放页自动启播并上报播放态 */
    @Volatile
    var playerOnRequestOwnerPlay: (() -> Unit)? = null

    /**
     * 房主代取链下发：房主解析成功后，把直链信息（不含 Cookie）序列化下发；
     * 成员收到后缓存到这里，跟随片源时直接用它拉流，免各自解析（避开 412 / PCDN / 卡顿）。
     * 直链签名有时效，超过 [DIRECT_LINK_TTL_MS] 或播放失败时自动回退各自解析。
     */
    data class DirectLink(
        val fileId: String,
        val videoUrl: String?,
        val audioUrl: String?,
        val playUrl: String,
        val isDash: Boolean,
        val quality: Int,
        val durationSec: Int,
        val title: String = "",
        val sentAt: Long = 0L,
        /** 夸克私有文件：拉流需带房主 Cookie + Referer + 客户端 UA（账号级凭证，仅房间内下发） */
        val cookie: String = "",
        val referrer: String = "",
        val userAgent: String = "",
        val sourceKind: String = "bili",
        /** 完整分P列表：成员收到直链后无需再请求 view 接口也能显示/切换全部分P */
        val pages: List<BiliParser.Page>? = null,
        /** 夸克同目录匹配到的外挂字幕（fid / 文件名）；旧版未传时为 null */
        val subFid: String? = null,
        val subName: String? = null,
        /** 房主解析到的封面绝对地址：成员走缓存直链分支时不再丢封面（对齐 iOS 双端对齐说明 §5） */
        val cover: String? = "",
        /** 夸克命中档位键（4k/2k/super/high/normal/low/raw），成员端用于显示真实画质 */
        val resolution: String = "",
        /** 夸克当前分P序号（1-based），成员端用于选集高亮 */
        val page: Int = 1,
        /** 夸克该文件已就绪档位列表，成员端画质面板展示用。
         *  必须可空：Gson 反射绕过 Kotlin 默认值，老版本/ iOS 端下发的 JSON 没有该字段时会写成 null，
         *  非空类型会直接抛「Parameter specified as non-null is null」导致跟随直链失败、房间退房。 */
        val quarkAvail: List<String>? = emptyList(),
        /** B 站视频合集（ugc_season）：合集标题与选集列表，成员端据此显示/切换合集选集；旧版/iOS 下发为 null */
        val seasonTitle: String? = null,
        val seasonEpisodes: List<BiliParser.SeasonEpisode>? = null,
        val seasonIndex: Int = 0
    ) {
        fun fresh(now: Long = System.currentTimeMillis()): Boolean =
            sentAt > 0L && now - sentAt <= DIRECT_LINK_TTL_MS
    }
    @Volatile
    var directLink: DirectLink? = null
    /** 房间片源可能在播放页 onCreate 之前就由 List 到达，先缓存，播放页就绪后补跟随 */
    @Volatile
    var pendingRoomFileId: String = ""
    /** 本机作为房主最近一次解析并发布的直链（进房握手后补发） */
    @Volatile
    var lastPublishedLink: DirectLink? = null
    /** 播放页解析成功 → 上行通知 MainActivity 广播直链 */
    @Volatile
    var syncSendDirectLink: ((DirectLink) -> Unit)? = null
    /** MainActivity 收到房主下发直链 → 转发给播放页缓存（并按需立即应用） */
    @Volatile
    var playerOnDirectLink: ((DirectLink) -> Unit)? = null

    /** 最近一次房间成员列表（进入播放页先展示，避免错过 Set 广播） */
    @Volatile
    var lastUsers: List<String> = emptyList()

    /**
     * 最近一次收到的房间全局状态（已折算到「此刻」的位置秒数 + 记录时刻）。
     * 成员跟随房间片源时用它当 mpv 的 start：从房间当前进度直接起播，而不是先从头加载再
     * seek——后者会丢弃已缓冲数据、重新向 CDN 发起 range 请求，是成员进房容易卡顿的主因。
     */
    @Volatile
    var roomStatePosSec: Double = -1.0

    @Volatile
    var roomStatePaused: Boolean = true

    @Volatile
    var roomStateAtMs: Long = 0L

    fun recordRoomState(position: Double, paused: Boolean, messageAge: Double) {
        val eff = position + if (paused) 0.0 else messageAge.coerceAtLeast(0.0)
        roomStatePosSec = eff.coerceAtLeast(0.0)
        roomStatePaused = paused
        roomStateAtMs = System.currentTimeMillis()
    }

    /** 按房间状态推算「此刻」应播到的进度（ms）；没有收到过房间状态时返回 0 */
    fun expectedRoomPosMs(): Long {
        val p = roomStatePosSec
        if (p < 0.0 || roomStateAtMs <= 0L) return 0L
        val extra = if (roomStatePaused) 0.0 else (System.currentTimeMillis() - roomStateAtMs) / 1000.0
        return ((p + extra).coerceAtLeast(0.0) * 1000.0).toLong()
    }

    fun resetRoomState() {
        roomStatePosSec = -1.0
        roomStatePaused = true
        roomStateAtMs = 0L
        resetOwnerState()
    }

    /**
     * 房主最近一次 State/List 进度（仅由房主 setBy==roomOwner 的状态更新）。
     * 「切 P / 换源」跟随新片源时，起播位置只认房主进度，不用房间最长进度 / 旧集残留 / 本地记忆。
     * 进房首次跟随不走这套（仍用 expectedRoomPosMs），避免影响进房对齐。
     */
    @Volatile
    var ownerStatePosSec: Double = -1.0
    @Volatile
    var ownerStatePaused: Boolean = true
    @Volatile
    var ownerStateAtMs: Long = 0L
    /** 最近一次跟随新片源的时刻：只接受此之后到达的房主 State，避免旧集房主进度套到新集 */
    @Volatile
    var sourceSwitchAtMs: Long = 0L
    /** 最近一次 applyResult 实际起播位置（ms）：切源窗口守卫用它豁免“接近新片起播点”的状态 */
    @Volatile
    var lastApplyStartMs: Long = 0L

    fun recordOwnerState(position: Double, paused: Boolean, messageAge: Double) {
        val eff = position + if (paused) 0.0 else messageAge.coerceAtLeast(0.0)
        ownerStatePosSec = eff.coerceAtLeast(0.0)
        ownerStatePaused = paused
        ownerStateAtMs = System.currentTimeMillis()
    }

    /** 开始跟随新片源：只认此刻之后到达的房主 State（切 P 前的旧集房主进度由 ownerStateAtMs 门控过滤） */
    fun markSourceSwitch() {
        sourceSwitchAtMs = System.currentTimeMillis()
        // 关键：清跨片源残留。旧集房主进度不清，会在切换后 1~2 秒的迟到旧集 State 中
        // 被重新记录（ownerStateAtMs > sourceSwitchAtMs 通过门控），泄漏到新片源——
        // 起播位置带出旧视频秒数、成员同步按钮永远对齐旧片位置
        ownerStatePosSec = -1.0
        ownerStateAtMs = 0L
        lastApplyStartMs = 0L
    }

    /** 切 P / 换源跟随起播位置（ms）：只认切换之后更新的房主进度；尚无则归 0 等房主心跳对齐 */
    fun expectedOwnerPosMs(): Long {
        val p = ownerStatePosSec
        if (p < 0.0 || ownerStateAtMs <= 0L || ownerStateAtMs < sourceSwitchAtMs) return 0L
        val extra = if (ownerStatePaused) 0.0 else (System.currentTimeMillis() - ownerStateAtMs) / 1000.0
        return ((p + extra).coerceAtLeast(0.0) * 1000.0).toLong()
    }

    fun resetOwnerState() {
        ownerStatePosSec = -1.0
        ownerStatePaused = true
        ownerStateAtMs = 0L
        sourceSwitchAtMs = 0L
    }

    /** 房间最近聊天记录（username to message），进播放页回填 */
    val chatHistory: MutableList<Pair<String, String>> =
        java.util.Collections.synchronizedList(ArrayList<Pair<String, String>>())

    @Volatile
    var syncReportLocal: ((Boolean) -> Unit)? = null
    @Volatile
    var syncSetFile: ((String, Double) -> Unit)? = null
    @Volatile
    var syncAdoptFile: ((String, Double) -> Unit)? = null
    /** 小窗播放/暂停按钮回调（静态 Receiver 转发给当前活着的 PlayerActivity） */
    @Volatile
    var pipToggle: (() -> Unit)? = null
    /** 房主昵称（由 MainActivity 同步）：成员列表标房主、限制成员换源 */
    @Volatile
    var roomOwner: String = ""
    @Volatile
    var syncEnabledQuery: (() -> Boolean)? = null
    @Volatile
    var syncToggle: (() -> Boolean)? = null

    const val DIRECT_LINK_TTL_MS = 20 * 60 * 1000L
}

/**
 * 独立播放器页面：横屏全屏播放 B 站视频。
 * 播放内核为 libmpv（mpv-android 发布的 libmpv.so），硬解、音画同步、缓冲、容错由 mpv 负责；
 * 本页只做：B 站取流、控件 UI、弹幕叠加、房间同步。
 */
class PlayerActivity : Activity() {

    companion object {
        private const val TAG = "BiliSync"
        const val EXTRA_BVID = "bvid"
        const val EXTRA_PAGE = "page"
        const val EXTRA_QN = "qn"
        const val EXTRA_WAITING = "waiting"
        private const val SPEED_STEPS = "0.5,0.75,1.0,1.25,1.5,2.0"
        const val PIP_ACTION_TOGGLE = "top.bilisync.clean.PIP_TOGGLE_PLAY"
        /** 底部字幕避让：弹幕区域底部让出画面高度的 28% */
        private const val BOTTOM_RESERVE_FRAC = 0.28f
        /** 全屏评论气泡：最多同屏 3 条，每条停留 5 秒后淡出 */
        private const val MAX_BUBBLES = 3
        private const val BUBBLE_LIFE_MS = 5000L

        fun intent(c: Context, bvid: String, page: Int, qn: Int, room: String = ""): Intent =
            Intent(c, PlayerActivity::class.java)
                .putExtra(EXTRA_BVID, bvid)
                .putExtra(EXTRA_PAGE, page)
                .putExtra(EXTRA_QN, qn)
                .putExtra("room", room)

        /** 由主界面拉起：传入已解析好的结果，秒进播放器 */
        fun launch(act: Activity, res: BiliParser.Result, page: Int, qn: Int, room: String = "") {
            PlayBridge.result = res
            PlayBridge.page = page
            PlayBridge.qn = qn
            PlayBridge.room = room
            act.startActivity(
                Intent(act, PlayerActivity::class.java)
                    .putExtra(EXTRA_BVID, res.bvid)
                    .putExtra(EXTRA_PAGE, page)
                    .putExtra(EXTRA_QN, qn)
                    .putExtra("room", room)
            )
        }

        /**
         * 无片源加入房间：直接进入播放页的「等待片源」状态。
         * 房间面板（成员 / 聊天 / 邀请）立即可用；房主选片广播 Set.file 后自动跟随加载，
         * 本机也可以点底栏「更换视频」自己选片成为片源发布者。
         */
        fun launchWaiting(act: Activity, room: String, qn: Int) {
            PlayBridge.result = null
            PlayBridge.page = 1
            PlayBridge.qn = qn
            PlayBridge.room = room
            act.startActivity(
                Intent(act, PlayerActivity::class.java)
                    .putExtra(EXTRA_BVID, "")
                    .putExtra(EXTRA_PAGE, 1)
                    .putExtra(EXTRA_QN, qn)
                    .putExtra("room", room)
                    .putExtra(EXTRA_WAITING, true)
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    // SupervisorJob：单个协程失败不影响其余；onDestroy 统一 cancel，避免销毁后 IO 回到主线程继续
    // 操作已销毁的 mpvView / PlayBridge（JNI 崩溃风险 + 退房后污染新房间片源）
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var dmSearchSeq = 0

    private var res: BiliParser.Result? = null
    private var bvid = ""
    private var pageIndex = 1
    private var currentQn = BiliParser.Quality.Q720
    private var userSpeed = 1.0f
    private var danmakuOn = true
    private var danmakuCoverage = 1.0f
    private var danmakuBottomReserve = true
    private var danmakuFontScale = 1.0f
    // 弹幕外观（SyncWe 式）：不透明度 / 滚动时长 ms / 描边系数 / 按类型隐藏
    private var danmakuOpacity = 1.0f
    private var danmakuScrollMs = 8000L
    private var danmakuStroke = 0.10f
    private var danmakuHideScroll = false
    private var danmakuHideTop = false
    private var danmakuHideBottom = false
    private var subtitleFontSize = 16f  // 字幕字号（sp），本地叠加与 mpv 内嵌字幕共用
    private var danmakuTotal = -1
    private var uiPrefs: android.content.SharedPreferences? = null
    private var danmakuCid = -1L
    private var videoDurationMs = 0L
    /** 夸克匹配弹幕当前状态（用于弹幕入口浮层显示匹配信息 / 时间偏移） */
    private var danmakuMatchState: LocalStore.DanmakuMatchState? = null
    private var danmakuMatchLabel: String = ""
    /** 自动匹配集数可能对不上当前集时的提示（空 = 无提示） */
    private var danmakuMatchWarn: String = ""
    /** 全屏弹幕右侧悬浮框（单实例，页内替换，绝不叠加） */
    private var dmPanel: IosFloatPanel? = null

    private var controlsVisible = true
    /** 锁定屏幕（防误触）：隐藏全部控件并屏蔽画面点击，仅中央悬浮锁按钮可解锁 */
    private var screenLocked = false
    private var inPip = false
    private var finishing = false
    private var loading = false
    /** 进入 loading 的时刻：切 P / 换源解析有硬超时看门狗，防止长时间播放后 B 站风控/网络抖动
     *  导致解析卡住、loading 永久为 true 屏蔽所有后续切 P 与 ticker 自动恢复（「切 P 一直缓冲无法切换」）。 */
    private var loadingStartAt = 0L
    /** 切 P 解析进行中的目标 P：解析卡住被看门狗打断时，按目标 P 重解析而不是退回旧 P */
    private var pendingSwitchPage = 0
    private fun setLoading(v: Boolean) {
        loading = v
        loadingStartAt = if (v) System.currentTimeMillis() else 0L
    }
    /** 已加入房间但尚无片源（等待房主选片 / 自己点「更换视频」） */
    private var waitingForSource = false
    /** 正在跟随的远端片源（防止 List/Set 重复推送同一片源时并发解析两次） */
    private var followingFile = ""
    /** 最近一次应用的房主夸克直链 sentAt：用于识别「同一集换画质」的新直链 */
    private var appliedRemoteLinkSentAt = 0L
    /** 本机作为片源发布者最近一次广播的直链（新成员进房时补发，避免错过首次广播） */
    private var seekingByUser = false
    private var pausedByUser = false

    // ---- mpv 状态（由 mpv 事件线程写入，主线程读取） ----
    @Volatile private var fileLoaded = false
    @Volatile private var posMs = 0L
    @Volatile private var durationMs = 0L
    @Volatile private var pauseFlag = true
    @Volatile private var pausedForCache = false
    @Volatile private var eofReached = false
    @Volatile private var videoAspect = 0.0
    /** 实际解码出的视频宽（px）：4K 非标准 SAR 片 video-params/aspect 可能为 null，
     *  仅凭 aspect 判「有画面」会误杀已正常出画面的片，加宽高一起判断 */
    @Volatile private var videoW = 0
    @Volatile private var hwdecCurrent = ""
    @Volatile private var lastPosAt = 0L
    @Volatile private var posAtClock = 0L
    @Volatile private var lastMpvError = ""
    @Volatile private var loadGen = 0
    @Volatile private var loadedGen = 0
    private var wantStartMs = 0L
    @Volatile private var loadStartAt = 0L
    /** file-loaded 时刻：用于黑屏（已加载但一直拿不到视频画面参数）快速兜底恢复 */
    @Volatile private var fileLoadedAt = 0L
    /** 进入「缓冲中」的时刻（mpv paused-for-cache=true）：长时间缓冲超时换节点用 */
    @Volatile private var cachePauseAt = 0L
    private var lastProgressSaveAt = 0L
    private var blackRetries = 0
    private var lastAppliedAspect = 0f
    private var errorMessage: String? = null

    // ---- 同步状态（对照 syncplay/client.py#_changePlayerStateAccordingToGlobalState） ----
    private var room = ""
    private var myName = ""
    private var globalPosMs = 0L
    private var globalPaused = true
    private var lastLocalActionAt = 0L
    private var firstGlobalApplied = false
    // 位置纠偏节流：距上次纠偏 seek 不足 1.5s 不再 seek（对齐 iOS lastCorrectAt）
    private var lastCorrectSeekAt = 0L
    // 纠偏倍速微调当前生效倍率（0 = 用户倍速，未在追赶）
    private var chaseRateApplied = 0f
    // 缓冲/seek 稳定期 + 追赶熔断（参考 SyncWe：连续 3 次追赶不稳定暂停追赶 45 秒）
    private var stableUntil = 0L
    private var chaseFailCount = 0
    private var chaseMutedUntil = 0L
    private var lastCatchUpJumpAt = 0L
    private var wasBuffering = false
    private var syncSyncedOnce = false
    private var entered = false
    private var suppressReport = false
    // 片源刚切换的时间：短时间内忽略 List 残留的旧片源快照，防止新旧片源来回跳
    private var lastSourceSwitchAt = 0L
    // 新加入房间先暂停预览：本地暂停且不上报状态，进度条自动对齐房间当前进度，用户点播放后才开始
    private var previewPaused = false
    private var previewUserSeeked = false
    /** 成员对齐进度后请求房主启播的节流时间戳，以及房主收到请求后自动启播的节流时间戳 */
    private var lastReqOwnerPlayAt = 0L
    private var lastOwnerAutoPlayAt = 0L
    // 自动连播下一集：房主自然播完 4s 后切下一 P/下一集/夸克下一 P；任何本地操作取消
    private var autoNextRunnable: Runnable? = null
    private var autoNextToken = 0
    // mpv 内核硬重建：每部片源最多一次（recover 重试耗尽时触发）
    private var mpvCoreRebuiltOnce = false
    // 最近一次「正常播完到片尾」的时刻：EOF 后 mpv 内核大概率僵死，切换片源前直接重建
    @Volatile private var lastFileEndedAt = 0L

    /** 硬重建 mpv 内核：普通 recover 只会重新 loadfile，内核僵死时毫无作用；
     *  销毁并重建 MpvView/MPVLib 后由调用方重新加载当前片源。 */
    private fun rebuildMpvCore() {
        fileLog("mpv core rebuild start")
        try { videoWrap.removeView(mpvView) } catch (_: Exception) {}
        try {
            MPVLib.removeObserver(mpvObserver)
            MPVLib.removeLogObserver(mpvLog)
        } catch (_: Exception) {}
        try { mpvView.destroy() } catch (_: Exception) {}
        mpvView = MpvView(this)
        videoWrap.addView(mpvView, 0, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        initMpv()
        fileLog("mpv core rebuild done")
    }
    // 新用户预览暂停期间记录「房间最长进度」（毫秒）
    private var previewMaxPosMs = 0L
    // 字幕（B 站 CC/AI 字幕 + 夸克同目录外挂字幕本地叠加渲染；内嵌字幕交给 mpv 原生渲染）
    private data class EmbeddedSub(val id: Int, val label: String)

    private var subtitleTracks: List<BiliParser.SubtitleTrack> = emptyList()
    private var subtitleCues: List<BiliParser.SubtitleCue> = emptyList()
    private var extSubFid: String = ""
    private var extSubName: String = ""
    private var extSubCues: List<BiliParser.SubtitleCue> = emptyList()
    private var embeddedSubs: List<EmbeddedSub> = emptyList()
    private var subtitleLan: String = ""
    private var subtitleKey: String = ""
    @Volatile private var subtitleLoading = false
    private lateinit var tvSubtitle: TextView
    private lateinit var btnSubtitle: TextView
    private val subtitleCueCache = java.util.concurrent.ConcurrentHashMap<String, List<BiliParser.SubtitleCue>>()
    // 顶部右侧「选集 P」右侧半透明悬浮框
    private var partsOverlay: View? = null
    private var insetTopPx = 0
    private var insetRightPx = 0
    private lateinit var historyStrip: android.widget.HorizontalScrollView
    private lateinit var historyRow: LinearLayout
    private var roomUsers = 0
    private var roomUsersKnown = false
    private var roomUserList: List<String> = emptyList()
    private var roomPanelOpen = false
    private var lastOrientationPortrait = false
    private var fullscreenMode = false
    private var recoverCount = 0
    private var lastRecoverAt = 0L
    /** 主动 stop 换源后，mpv 会为旧文件补发 END_FILE；此时间点前的 END_FILE 不算新片源加载失败 */
    @Volatile private var ignoreEndFileUntil = 0L

    // 视图
    private lateinit var root: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var videoArea: FrameLayout
    private lateinit var videoWrap: AspectFrameLayout
    private lateinit var mpvView: MpvView
    private lateinit var danmakuView: DanmakuView
    private lateinit var tapLayer: View
    private lateinit var controls: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var seekRow: LinearLayout
    private lateinit var btnRow: LinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvQuality: TextView
    private lateinit var tvParts: TextView
    private lateinit var tvTimeCur: TextView
    private lateinit var tvTimeTotal: TextView
    private lateinit var tvBuffering: TextView
    private lateinit var tvWaitHint: TextView
    private lateinit var tvOwnerWait: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnClose: PlayerIconView
    private lateinit var btnPip: PlayerIconView
    private lateinit var btnBack10: PlayerIconView
    private lateinit var btnPlay: PlayerIconView
    private lateinit var btnFwd10: PlayerIconView
    private lateinit var btnDanmaku: PlayerIconView
    private lateinit var btnFull: PlayerIconView
    private lateinit var btnComment: PlayerIconView
    private lateinit var btnLock: PlayerIconView
    private lateinit var lockPill: FrameLayout
    private lateinit var btnSpeed: TextView
    /** 进度同步：手动把本机进度对齐到房间当前进度 */
    private lateinit var btnResync: TextView
    // 房间观众 / 聊天（竖屏下方停靠，横屏右侧浮层）
    private lateinit var roomPill: LinearLayout
    private lateinit var tvRoomCount: TextView
    private lateinit var tvSyncCount: TextView
    private lateinit var roomPanel: LinearLayout
    private lateinit var tvRoomTitle: TextView
    private lateinit var tvRoomCode: TextView
    private lateinit var tvInvite: TextView
    private lateinit var tvRoomClose: TextView
    private var keyboardPx = 0
    private lateinit var pillRowView: LinearLayout
    private lateinit var chipUsers: MainActivity.FlowChipLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var chatContainer: LinearLayout
    private lateinit var etChat: EditText

    // 全屏同步评论气泡 / 历史面板
    private lateinit var bubbleLayer: FrameLayout
    private lateinit var bubbleColumn: LinearLayout
    private lateinit var avatarStrip: HorizontalScrollView
    private lateinit var avatarRow: LinearLayout
    private lateinit var fsCommentBar: LinearLayout
    private lateinit var etFsComment: EditText
    private lateinit var tvFsHistory: TextView
    private lateinit var fsHistoryScrim: FrameLayout
    private lateinit var fsHistoryCard: LinearLayout
    private lateinit var fsHistoryScroll: ScrollView
    private lateinit var fsHistoryList: LinearLayout
    private lateinit var tvFsHistoryTitle: TextView
    private var fsHistoryOpen = false
    private var fsComposerOpen = false
    /** 刚由本机发出的评论（用于过滤服务器回显，避免气泡/历史重复） */
    private val recentOwnChats = ArrayDeque<Pair<String, Long>>()
    private val activeBubbles = ArrayList<View>()
    private val bubbleQueue = ArrayDeque<Pair<String, String>>()
    private val bubbleExpiry = java.util.IdentityHashMap<View, Long>()
    private var bubbleTickerOn = false
    private val sessionComments = ArrayList<Triple<String, String, Long>>() // 昵称, 内容, 时间戳

    private fun dp(v: Int): Int = AppUi.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppUi.applyTheme(this)
        PlayBridge.pipToggle = {
            togglePlayPause()
            updatePipActions()
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val pending = PlayBridge.result
        bvid = intent.getStringExtra(EXTRA_BVID) ?: pending?.bvid.orEmpty()
        pageIndex = intent.getIntExtra(EXTRA_PAGE, PlayBridge.page).coerceAtLeast(1)
        currentQn = intent.getIntExtra(EXTRA_QN, PlayBridge.qn)
        // 已登录（含从邀请链接直接进房）时默认拉到 1080P，不再停在 720P
        if (BiliLogin.isLoggedIn(this) && currentQn < BiliParser.Quality.Q1080) {
            currentQn = BiliParser.Quality.Q1080
        }
        currentQn = minOf(currentQn, BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this), BiliLogin.isVip(this)))
        room = LocalStore.normRoom(intent.getStringExtra("room") ?: PlayBridge.room)
        myName = PlayBridge.nickname.ifEmpty { LocalStore.nickname(this) }
        if (myName.isNotEmpty()) PlayBridge.nickname = myName
        roomUserList = PlayBridge.lastUsers
        roomUsers = roomUserList.size
        roomUsersKnown = roomUserList.isNotEmpty()
        PlayBridge.room = room
        PlayBridge.playerLocalState = { localStateForSync() }
        PlayBridge.playerOnGlobalState = { pos, paused, doSeek, setBy, age ->
            applyGlobalState(pos, paused, doSeek, setBy, age)
        }
        PlayBridge.playerOnRemoteFile = { fileId, fromList -> followRemoteFile(fileId, fromList) }
        PlayBridge.playerOnRestoreSource = { b, p -> restoreSourceAfterRejoin(b, p) }
        PlayBridge.playerOnUsers = { users -> onRoomUsers(users) }
        PlayBridge.playerOnRoomOwner = { runOnUiThread { if (!finishing) refreshRoomUi() } }
        // 4.1 房主离线等待态：MainActivity 触发 → 暂停播放 + 常驻横幅；房主回归 → 清横幅，
        // 播放由房主 paused=false 状态经 applyGlobalState 自动复播
        PlayBridge.playerOnOwnerWaiting = { waiting ->
            handler.post {
                if (finishing) return@post
                tvOwnerWait.visibility = if (waiting) View.VISIBLE else View.GONE
                if (waiting && fileLoaded && !pauseFlag && !eofReached) {
                    setPaused(true)
                    updatePlayIcon()
                }
            }
        }
        PlayBridge.playerOnChat = { user, msg -> onRoomChat(user, msg) }
        PlayBridge.playerOnSpeed = { sp -> applyRemoteSpeed(sp) }
        PlayBridge.playerOnDirectLink = { dl -> onRemoteDirectLink(dl) }
        // 房内保活：前台服务 + WakeLock/WiFi 锁，防止切后台/锁屏/小窗时系统冻结进程
        // 导致 Syncplay 断连（房主掉线）与 mpv 停播
        if (room.isNotEmpty()) startPlaybackKeep()
        // 房主解散/离开房间：成员端立即关闭播放页回到首页（MainActivity 收到 DESTROY 或房主离线时触发）
        PlayBridge.playerOnRoomDestroyed = {
            runOnUiThread { if (!finishing) doExitPlayer() }
        }
        // 新成员对齐进度后请求启播：房主端自动启播并上报播放态，成员跟随
        PlayBridge.playerOnRequestOwnerPlay = {
            runOnUiThread { if (!finishing) onRequestOwnerPlay() }
        }

        uiPrefs = getSharedPreferences("bilisync_ui", MODE_PRIVATE)
        danmakuCoverage = uiPrefs?.getFloat("danmaku_coverage", 1.0f) ?: 1.0f
        danmakuBottomReserve = uiPrefs?.getBoolean("danmaku_bottom_reserve", true) ?: true
        danmakuFontScale = uiPrefs?.getFloat("danmaku_font_scale", 1.0f) ?: 1.0f
        danmakuOpacity = uiPrefs?.getFloat("danmaku_opacity", 1.0f) ?: 1.0f
        danmakuScrollMs = uiPrefs?.getLong("danmaku_scroll_ms", 8000L) ?: 8000L
        danmakuStroke = uiPrefs?.getFloat("danmaku_stroke", 0.10f) ?: 0.10f
        danmakuHideScroll = uiPrefs?.getBoolean("danmaku_hide_scroll", false) ?: false
        danmakuHideTop = uiPrefs?.getBoolean("danmaku_hide_top", false) ?: false
        danmakuHideBottom = uiPrefs?.getBoolean("danmaku_hide_bottom", false) ?: false
        subtitleLan = uiPrefs?.getString("subtitle_lan", "") ?: ""
        subtitleFontSize = uiPrefs?.getFloat("subtitle_font_size", 16f) ?: 16f

        buildUi()
        danmakuView.setCoverage(danmakuCoverage)
        danmakuView.setBottomReserve(if (danmakuBottomReserve) BOTTOM_RESERVE_FRAC else 0f)
        danmakuView.setFontScale(danmakuFontScale)
        danmakuView.setOpacity(danmakuOpacity)
        danmakuView.setScrollMs(danmakuScrollMs)
        danmakuView.setStrokeFactor(danmakuStroke)
        danmakuView.setHideTypes(danmakuHideScroll, danmakuHideTop, danmakuHideBottom)
        MpvView.subtitleScale = (subtitleFontSize / 16f).toDouble()
        initMpv()
        applyOrientationLayout()
        hydrateChatHistory()
        refreshRoomUi()

        fileLog("onCreate bvid=$bvid page=$pageIndex qn=$currentQn room=$room pending=${pending != null} mv=${Build.VERSION.SDK_INT}")
        waitingForSource = intent.getBooleanExtra(EXTRA_WAITING, false) ||
            (pending == null && bvid.isEmpty() && room.isNotEmpty())
        if (waitingForSource) {
            // 无片源加入房间：不解析、不退出，显示等待提示；房主选片（Set.file）后由 followRemoteFile 自动加载
            res = null
            PlayBridge.result = null
            PlayBridge.currentFileId = ""
            showWaitHint()
            // List/直链可能在播放页 onCreate 之前就已到达，补消费一次，避免一直停在等待
            val pendingFile = PlayBridge.pendingRoomFileId
            if (pendingFile.startsWith("quark|")) {
                PlayBridge.pendingRoomFileId = ""
                handler.post { followRemoteFile(pendingFile) }
            }
        } else if (pending != null && pending.bvid == bvid) {
            res = pending
            // 重进房间/重新打开同一视频：从本房间上次保存的进度续播（随后 sync 首次对齐会优先跟房间在线成员进度）
            applyResult(pending, autoPlay = true, startPosMs = savedResumePos(pending.bvid, pageIndex))
        } else {
            loadSource(pageIndex, startPosMs = savedResumePos(bvid, pageIndex), autoPlay = true)
        }
        // 加入房间瞬间可能已收到倍速广播（那时播放页还没创建）：补应用一次
        if (PlayBridge.lastRemoteSpeed > 0f) applyRemoteSpeed(PlayBridge.lastRemoteSpeed)
    }

    /** 本房间该视频上次保存的续播位置（毫秒）；视频/分P不匹配或位置已到片尾返回 0 */
    private fun savedResumePos(bv: String, page: Int): Long {
        if (room.isEmpty() || bv.isEmpty()) return 0L
        val src = try { LocalStore.roomSource(this, room) } catch (_: Exception) { null } ?: return 0L
        if (src.bvid != bv || src.page != page.coerceAtLeast(1)) return 0L
        val pos = src.posMs
        val dur = src.durMs
        if (pos <= 1000L) return 0L
        if (dur > 0L && pos > dur - 10_000L) return 0L
        return pos
    }

    /** 等待房主选片：占用提示 + 标题文案；房间面板（成员/聊天/邀请）照常可用 */
    private fun showWaitHint() {
        waitingForSource = true
        if (::tvWaitHint.isInitialized) {
            tvWaitHint.text = "已进入房间 $room\n等待房主选片…\n\n点底栏「更换视频」也可自己选片，房间成员会同步跟随"
            tvWaitHint.visibility = View.VISIBLE
        }
        if (::tvBuffering.isInitialized) tvBuffering.visibility = View.GONE
        if (::tvTitle.isInitialized) {
            tvTitle.text = "房间 $room · 等待片源"
            tvSub.text = "已加入房间，房主选片后自动同步播放"
        }
        if (::btnPlay.isInitialized) btnPlay.updateIcon("play", Color.WHITE)
    }

    private fun hideWaitHint() {
        waitingForSource = false
        if (::tvWaitHint.isInitialized) tvWaitHint.visibility = View.GONE
    }

    // ==================== 界面 ====================
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        videoWrap = AspectFrameLayout(this)
        // 注意：SurfaceView 本身绝不能设置背景色！它的 Surface 位于窗口内容层之后，
        // 给 SurfaceView 设背景（或不透明的内容）会把视频画面整块盖成黑色（只有声音没画面的根因）。
        // 黑底由外层 videoArea 提供。
        mpvView = MpvView(this)
        danmakuView = DanmakuView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        tapLayer = View(this).apply {
            isClickable = true
            setOnClickListener { toggleControls() }
        }
        tvBuffering = TextView(this).apply {
            text = "缓冲中…"
            textSize = 13f
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        }
        // 字幕叠加层（位于视频上方、底部控制栏之上）
        tvSubtitle = TextView(this).apply {
            textSize = subtitleFontSize
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
            background = GradientDrawable().apply {
                setColor(0x8C000000.toInt())
                cornerRadius = dp(6).toFloat()
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            isClickable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(20)
                leftMargin = dp(24); rightMargin = dp(24)
            }
        }
        // 等待片源占位提示（无片源加入房间时显示，独立于缓冲提示，避免被缓冲状态机隐藏）
        tvWaitHint = TextView(this).apply {
            textSize = 14f
            setTextColor(0xEEFFFFFF.toInt())
            gravity = Gravity.CENTER
            setLineSpacing(dp(5).toFloat(), 1f)
            background = GradientDrawable().apply {
                setColor(0xCC000000.toInt())
                cornerRadius = dp(18).toFloat()
            }
            setPadding(dp(24), dp(16), dp(24), dp(16))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        }
        // 房主离线等待横幅（4.1）：常驻顶部、可被控制栏盖住，房主回归后隐藏
        tvOwnerWait = TextView(this).apply {
            text = "房主离线，已暂停播放，等 TA 回来自动继续"
            textSize = 12f
            setTextColor(0xEEFFFFFF.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xB3000000.toInt())
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            isClickable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dp(56)
            }
        }

        controls = FrameLayout(this)

        // 顶部栏：CapyPlayer 风格——纯白线性图标、无胶囊背景、间距均匀
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PlayerUi.gradient(0xC7000000.toInt(), 0x00000000)
            setPadding(dp(8), dp(8), dp(10), dp(18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.TOP }
        }
        btnClose = PlayerUi.iconButton(this, "close", 36, 22, Color.WHITE).apply {
            contentDescription = "全屏时退出全屏，竖屏时退出房间"
            setOnClickListener {
                if (!lastOrientationPortrait && !inPip) {
                    toggleFullscreen()
                } else {
                    exitPlayer()
                }
            }
        }
        topBar.addView(btnClose)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
            }
        }
        tvTitle = TextView(this).apply {
            textSize = 15f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSub = TextView(this).apply {
            textSize = 11f
            setTextColor(0xCCFFFFFF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSub)
        topBar.addView(titleCol)

        // 房间观众：纯线性图标 + 人数，点击展开观众 + 聊天
        roomPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)
            ).apply { leftMargin = dp(6); rightMargin = dp(2) }
            isClickable = true
            contentDescription = "房间观众与聊天"
            setOnClickListener { toggleRoomPanel() }
            AppUi.pressable(this, 14)
        }
        roomPill.addView(PlayerIconView(this, "users", Color.WHITE, 17, 24))
        tvRoomCount = TextView(this).apply {
            text = "0"
            textSize = 12f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            setPadding(dp(2), 0, 0, 0)
        }
        roomPill.addView(tvRoomCount)
        roomPill.visibility = View.GONE

        // 分P选集入口：纯白文字，点开右侧半透明悬浮框上下滑动选 P
        tvParts = TextView(this).apply {
            text = ""
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            contentDescription = "选集：打开分P列表"
            visibility = View.GONE
            setOnClickListener { togglePartsPanel() }
            AppUi.pressable(this, 12)
        }
        btnPip = PlayerUi.iconButton(this, "pip", 44, 24, Color.WHITE).apply {
            contentDescription = "小窗播放"
            setOnClickListener { enterPipMode(auto = false) }
        }

        // 底部栏
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PlayerUi.gradient(0x00000000, 0xD9000000.toInt())
            setPadding(dp(16), dp(22), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM }
        }

        // 全屏同步评论输入条（仅在横屏全屏 + 已加入房间时显示，位于底部控件栏最上方）
        buildFsCommentBar()
        bottomBar.addView(fsCommentBar)

        // 进度条行
        seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvTimeCur = TextView(this).apply {
            text = "00:00"
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        tvTimeTotal = TextView(this).apply {
            text = "00:00"
            textSize = 12f
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seekBar = PlayerUi.seekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    seekingByUser = true
                    handler.removeCallbacks(hideRunnable)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    seekingByUser = false
                    // 成员（房间内非房主）：进度拖动权限禁用，进度条只跟随房主（SyncWe 式权限模型）
                    if (isMemberReadOnly()) {
                        toast("进度跟随房主，成员不能拖动")
                        return
                    }
                    val dur = effectiveDurationMs()
                    val pos = ((sb?.progress ?: 0) / 1000.0 * dur).toLong()
                    cancelAutoNext()
                    if (previewPaused) previewUserSeeked = true
                    mpvSeek(pos)
                    danmakuView.setPosition(pos)
                    lastLocalActionAt = System.currentTimeMillis()
                    reportLocal(true)
                    showControls(autoHide = !pauseFlag)
                }
            })
        }
        seekRow.addView(tvTimeCur)
        seekRow.addView(seekBar)
        seekRow.addView(tvTimeTotal)
        bottomBar.addView(seekRow)

        // 底栏控件行：纯白线性图标，无圆底，等距排列
        // 顺序：字幕 · 倍速 · 退10s · 播放/暂停 · 进10s · 评论 · 锁 · 全屏
        // 画质已移至顶栏（竖屏底栏等宽时 1080P 会折成两行），播放键居中，评论紧挨前进10s
        btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)
            ).apply { topMargin = dp(2) }
        }
        btnBack10 = PlayerUi.iconButton(this, "back10", 44, 24, Color.WHITE)
        btnPlay = PlayerUi.iconButton(this, "play", 48, 30, Color.WHITE)
        btnFwd10 = PlayerUi.iconButton(this, "fwd10", 44, 24, Color.WHITE)
        btnComment = PlayerUi.iconButton(this, "comment", 44, 22, Color.WHITE).apply {
            contentDescription = "发评论"
            setOnClickListener { toggleFsCommentComposer() }
        }
        btnDanmaku = PlayerUi.iconButton(this, "danmaku", 38, 20, Color.WHITE)
        btnFull = PlayerUi.iconButton(this, "fullscreen", 44, 24, Color.WHITE)
        btnSpeed = TextView(this).apply {
            text = "1.0x"
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
        }
        // 进度同步：纯白文字，顶部右簇，把本机进度对齐到房间当前进度
        btnResync = TextView(this).apply {
            text = "同步"
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            contentDescription = "进度同步：对齐到房间当前进度"
            setOnClickListener { syncProgressToRoom() }
        }
        // 画质按钮：放顶栏右簇，单行显示（竖屏底栏等宽时 1080P 会被挤成两行）
        tvQuality = TextView(this).apply {
            text = "720P"
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isSingleLine = true
            maxLines = 1
            isClickable = true
            contentDescription = "画质选择"
            setOnClickListener { showQualityPicker() }
        }
        // 顶栏右簇（画质 / 房间人数 / 弹幕 / 同步 / 小窗）
        // 分P选集已由房间聊天区「换P / 分集」胶囊承担，顶栏不再重复显示 tvParts
        // 画质与房间人数对调：画质在前、人数在后，避免「1720」和「720P」贴成一串
        topBar.addView(tvQuality, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)
        ).apply { leftMargin = dp(8); rightMargin = dp(2) })
        topBar.addView(roomPill)
        topBar.addView(btnDanmaku)
        topBar.addView(btnResync, LinearLayout.LayoutParams(dp(38), dp(36)))
        topBar.addView(btnPip)
        // 字幕按钮：纯白文字，选字幕（关闭 / B 站 CC / AI 字幕）
        btnSubtitle = TextView(this).apply {
            text = "字幕"
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            contentDescription = "字幕选择"
            setOnClickListener { showSubtitlePanel() }
        }
        // 锁屏按钮：纯白线性图标（点击锁定防误触，解锁按钮仍在屏幕中央）
        btnLock = PlayerUi.iconButton(this, "lock", 44, 22, Color.WHITE).apply {
            contentDescription = "锁定屏幕（防误触）"
            setOnClickListener { setScreenLocked(true) }
        }
        val rowItems = listOf<View>(
            btnSubtitle, btnSpeed,
            btnBack10, btnPlay, btnFwd10, btnComment,
            btnLock, btnFull
        )
        // 左侧 3 项 + 播放 + 右侧 4 项：右侧各 0.75f，使播放键严格居中
        for (v in rowItems) {
            val w = if (rowItems.indexOf(v) >= 4) 0.75f else 1f
            val lp = LinearLayout.LayoutParams(0, dp(46), w)
            if (v === btnFull) {
                // 全屏图标贴本格右边缘：与顶栏最右「小窗」(44dp盒/24dp图标/右padding 16dp)
                // 图标右边缘严格上下对齐，其余按钮均分与播放居中不变
                val slot = FrameLayout(this).apply { layoutParams = lp }
                slot.addView(v, FrameLayout.LayoutParams(dp(44), dp(46), Gravity.END))
                btnRow.addView(slot)
            } else {
                btnRow.addView(v, lp)
            }
        }
        btnBack10.setOnClickListener { seekBy(-10_000L) }
        btnFwd10.setOnClickListener { seekBy(10_000L) }
        btnPlay.setOnClickListener { togglePlayPause() }
        btnSpeed.setOnClickListener { cycleSpeed() }
        btnDanmaku.setOnClickListener { showDanmakuPanel() }
        btnDanmaku.contentDescription = "弹幕设置（开关 / 20%·50%·全屏 / 不遮挡底部字幕）"
        btnFull.setOnClickListener { toggleFullscreen() }
        btnFull.contentDescription = "切换全屏 / 退出全屏"
        bottomBar.addView(btnRow)

        controls.addView(topBar)
        controls.addView(bottomBar)

        videoWrap.addView(mpvView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        videoWrap.addView(danmakuView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))


        // 视频区（横屏=整屏；竖屏=顶部 16:9）：控件层与缓冲提示都挂在视频区内，
        // 竖屏时不会盖到下方房间/聊天面板上
        videoArea = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        videoArea.addView(videoWrap, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        // 触摸层盖满整个视频区（含两侧黑边），任意位置可唤出控制条
        videoArea.addView(tapLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        videoArea.addView(tvWaitHint)
        videoArea.addView(tvOwnerWait)
        videoArea.addView(tvSubtitle)
        videoArea.addView(controls, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        videoArea.addView(tvBuffering)

        // 锁屏后的解锁按钮：视频画面正中央大号圆形按钮（锁定期间唯一可点的控件，必须好点、点了必解锁）
        lockPill = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xB3000000.toInt())
                setStroke(dp(1), 0x55FFFFFF)
            }
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "解锁屏幕"
            elevation = dp(16).toFloat()
            setOnClickListener { setScreenLocked(false) }
        }
        val lockCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = false
            isFocusable = false
        }
        lockCol.addView(PlayerIconView(this, "lock", Color.WHITE, 20, 30).apply {
            // PlayerIconView 默认 isClickable=true 会吃掉触摸，导致外层 lockPill 的点击事件不触发（解锁没反应）
            isClickable = false
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        })
        lockCol.addView(TextView(this).apply {
            text = "解锁"
            textSize = 10f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = false
        })
        lockPill.addView(lockCol, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        ))
        videoArea.addView(lockPill, FrameLayout.LayoutParams(dp(64), dp(64)).apply {
            gravity = Gravity.CENTER
        })

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppUi.BG)
        }
        mainColumn.addView(videoArea, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        // 播放器下方历史播放记录横滑条（左→右：新→旧），仅竖屏显示；roomPanel 会在其后以 weight=1 填充
        historyStrip = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setBackgroundColor(AppUi.SURFACE)
            clipToPadding = false
        }
        historyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        historyStrip.addView(historyRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        mainColumn.addView(historyStrip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(108)
        ))
        root.addView(mainColumn, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        buildRoomPanel()
        buildBubbleOverlay()
        buildHistoryPanel()
        setContentView(root)
        refreshHistoryStrip()

        // 处理刘海/挖孔安全区 + 房间面板底部对齐键盘（原版机制：面板 padding = max(系统栏, 键盘高度)）
        root.setOnApplyWindowInsetsListener { _, insets ->
            val l: Int
            val t: Int
            val r: Int
            val b: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                l = i.left; t = i.top; r = i.right; b = i.bottom
            } else {
                @Suppress("DEPRECATION")
                l = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                t = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                r = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                b = insets.systemWindowInsetBottom
            }
            insetTopPx = t
            insetRightPx = r
            val portrait = isPortraitNow()
            var imeB = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                imeB = insets.getInsets(WindowInsets.Type.ime()).bottom
            }
            if (::mainColumn.isInitialized) {
                mainColumn.setPadding(0, if (portrait) t else 0, 0, 0)
            }
            // 顶栏右 padding 与底栏一致（dp(16)+r），让最右「小窗」图标与底栏最右「全屏」图标右边缘对齐
            topBar.setPadding(dp(6) + l, dp(8) + (if (portrait) 0 else t), dp(16) + r, dp(18))
            if (::danmakuView.isInitialized) {
                val tiny = 0.1f / 25.4f * resources.displayMetrics.xdpi
                danmakuView.setTopInset(tiny)
            }
            val bb = if (portrait) 0 else maxOf(b, imeB)
            bottomBar.setPadding(dp(16) + l, dp(22), dp(16) + r, dp(10) + bb)
            if (::roomPanel.isInitialized) {
                roomPanel.setPadding(dp(14) + l, dp(10), dp(14) + r, dp(10))
                if (!portrait && roomPanel.parent === root) {
                    val lp = roomPanel.layoutParams as? FrameLayout.LayoutParams
                    if (lp != null) {
                        lp.topMargin = dp(54) + t
                        lp.rightMargin = dp(10) + r
                        roomPanel.layoutParams = lp
                    }
                }
            }
            insets
        }

        // AndroidBug5497 经典键盘检测：可视区域法。
        // 本机 ROM 在 decorFitsSystemWindows(false) 下不派发 ime insets，
        // 全屏高 - 可视底 = 被键盘遮挡高度，>25% 屏高判定键盘弹起（不依赖派发/缩放，任何 ROM 可用）
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val r = android.graphics.Rect()
            root.getWindowVisibleDisplayFrame(r)
            val occluded = root.rootView.height - r.bottom
            val kb = if (occluded > root.height / 4) occluded else 0
            if (kotlin.math.abs(kb - keyboardPx) > dp(60)) {
                keyboardPx = kb
                if (::roomPanel.isInitialized && isPortraitNow()) {
                    roomPanel.setPadding(dp(14), dp(10), dp(14), dp(10) + keyboardPx)
                    val typing = keyboardPx > 0
                    if (::pillRowView.isInitialized) pillRowView.visibility = if (typing) View.GONE else View.VISIBLE
                    if (::chipUsers.isInitialized) chipUsers.visibility = if (typing) View.GONE else View.VISIBLE
                }
            }
        }
    }

    // ==================== 竖屏 / 横屏 布局 ====================
    private fun isPortraitNow(): Boolean =
        !inPip && resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    /** 竖屏：视频顶部 16:9 + 房间/聊天面板停靠下方；横屏：视频整屏 + 控件全屏 */
    private fun applyOrientationLayout() {
        if (!::roomPanel.isInitialized || !::videoArea.isInitialized) return
        val portrait = isPortraitNow()
        val wasPortrait = lastOrientationPortrait
        lastOrientationPortrait = portrait
        if (!inPip) fullscreenMode = !portrait
        // 进入全屏（竖屏 → 横屏）不再自动弹出房间评论浮层：默认收起，需要时点顶栏观众胶囊再展开
        if (!portrait && wasPortrait) roomPanelOpen = false
        // 退出全屏（横屏 → 竖屏）：清空气泡缓存与历史评论状态
        if (portrait && !wasPortrait) clearCommentOverlay()
        if (::btnFull.isInitialized) {
            btnFull.updateIcon(if (portrait) "fullscreen" else "exitfullscreen", Color.WHITE)
        }
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        if (portrait) {
            val vh = (w * 9 / 16).coerceAtMost((h * 0.56f).toInt())
            videoArea.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, vh
            )
        } else {
            videoArea.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        dockRoomPanel(portrait)
        if (::historyStrip.isInitialized) {
            historyStrip.visibility = if (portrait && historyRow.childCount > 0) View.VISIBLE else View.GONE
        }
        updateFsCommentBarVisibility()
        applySystemBars(portrait)
        root.requestApplyInsets()
    }

    /** portrait 时停靠在主列（权重填充剩余高度）；横屏时作为右侧浮层（按钮切换显隐） */
    private fun dockRoomPanel(docked: Boolean) {
        val parent = roomPanel.parent as? ViewGroup
        if (parent != null) parent.removeView(roomPanel)
        roomPanel.setPadding(dp(14), dp(10), dp(14), dp(10))
        if (docked) {
            // 音理式全宽贴合 BottomSheet：仅顶部 22dp 圆角，无四边框/边距
            roomPanel.background = AppUi.topRounded(this@PlayerActivity, AppUi.SURFACE, 22)
            roomPanel.outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val r = dp(22).toFloat()
                    outline.setRoundRect(0, 0, view.width, view.height + r.toInt(), r)
                }
            }
            roomPanel.clipToOutline = true
            tvRoomClose.visibility = View.GONE
            mainColumn.addView(roomPanel, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            roomPanel.visibility = View.VISIBLE
            roomPanelOpen = true
        } else {
            roomPanel.background = AppUi.rounded(this, AppUi.SHEET_BG, 20, 0x26FFFFFF, 1)
            tvRoomClose.visibility = View.VISIBLE
            root.addView(roomPanel, FrameLayout.LayoutParams(
                dp(340), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END
            ).apply {
                topMargin = dp(54)
                bottomMargin = dp(12)
                rightMargin = dp(10)
            })
            roomPanel.visibility = if (roomPanelOpen && !inPip) View.VISIBLE else View.GONE
        }
    }

    private fun applySystemBars(portrait: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        window.insetsController?.let {
                if (portrait) {
                    it.show(WindowInsets.Type.systemBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_DEFAULT
                } else {
                    it.hide(WindowInsets.Type.systemBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (portrait) {
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            } else {
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationLayout()
    }

    /** 全屏 / 退出全屏：竖屏（视频 + 观众聊天）⇄ 横屏沉浸全屏 */
    private fun toggleFullscreen() {
        if (inPip) return
        if (lastOrientationPortrait) {
            // 进入全屏：锁横屏 + 隐藏系统栏
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            fullscreenMode = true
            showControls(autoHide = !pauseFlag)
        } else {
            // 退出全屏：回到竖屏模式（下方显示房间观众 + 评论输入）
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            fullscreenMode = false
            showControls(autoHide = !pauseFlag)
        }
    }

    // ==================== 房间观众 / 评论聊天 ====================
    private fun buildRoomPanel() {
        roomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvRoomTitle = TextView(this).apply {
            text = "房间聊天"
            textSize = 14f
            typeface = IosUi.semibold()
            setTextColor(AppUi.TEXT1)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvRoomCode = TextView(this).apply {
            text = ""
            textSize = 12f
            typeface = IosUi.semibold()
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(AppUi.TEXT1)
            background = AppUi.rounded(this@PlayerActivity, 0x52B6BAC8, 14)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
            isClickable = true
            AppUi.pressable(this, 14)
            setOnClickListener {
                if (room.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("room", room))
                    toast("房码已复制：$room")
                }
            }
        }
        tvInvite = TextView(this).apply {
            text = "分享房间"
            textSize = 12f
            typeface = IosUi.semibold()
            setTextColor(AppUi.TEXT1)
            background = AppUi.rounded(this@PlayerActivity, 0x52B6BAC8, 12)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isClickable = true
            AppUi.pressable(this, 12)
            setOnClickListener { showRoomInviteDialog() }
        }
        tvRoomClose = TextView(this).apply {
            text = "收起"
            textSize = 12f
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(dp(10), dp(4), dp(2), dp(4))
            isClickable = true
            setOnClickListener {
                roomPanelOpen = false
                roomPanel.visibility = View.GONE
            }
        }
        // 房码胶囊与「房间聊天」标题横向对齐（左标题、右房码 + 收起）
        header.addView(tvRoomTitle)
        header.addView(tvRoomCode)
        header.addView(tvRoomClose)
        roomPanel.addView(header)

        // 同步状态行（设计图 §4：绿点 + 在线人数）
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        statusRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) }
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(AppUi.STATUS_OK) }
        })
        tvSyncCount = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(AppUi.TEXT2)
        }
        statusRow.addView(tvSyncCount, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(4) })
        statusRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        roomPanel.addView(statusRow)

        // 功能胶囊行：换P / 邀请 / 换源（设计图 §4）
        pillRowView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        fun mkPill(t: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = t
            textSize = 12f
            typeface = IosUi.semibold()
            gravity = Gravity.CENTER
            setTextColor(AppUi.TEXT1)
            background = AppUi.rounded(this@PlayerActivity, 0x52B6BAC8, 14)
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
            isClickable = true
            AppUi.pressable(this, 14)
            setOnClickListener { onClick() }
        }
        pillRowView.addView(mkPill("换P / 分集") { togglePartsPanel() })
        pillRowView.addView(mkPill("邀请好友") { showRoomInviteDialog() })
        // 最后一个按钮不留右侧间距，右边缘与上方「房码」胶囊严格对齐
        pillRowView.addView(mkPill("粘贴换源") { showSwitchSourceSheet() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        })
        roomPanel.addView(pillRowView)

        chipUsers = MainActivity.FlowChipLayout(this).apply { setPadding(0, dp(8), 0, dp(6)) }
        roomPanel.addView(chipUsers)

        chatScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }
        chatScroll.addView(chatContainer, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        roomPanel.addView(chatScroll)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        etChat = EditText(this).apply {
            hint = "发评论给房间里的朋友…"
            setHintTextColor(AppUi.TEXT3)
            setTextColor(AppUi.TEXT1)
            textSize = 14f
            isSingleLine = true
            background = AppUi.rounded(this@PlayerActivity, AppUi.SURFACE2, 20, AppUi.ACCENT, 1)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            imeOptions = EditorInfo.IME_ACTION_SEND or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            inputType = InputType.TYPE_CLASS_TEXT
            setOnEditorActionListener { _, _, _ -> sendRoomChat(); true }
        }
        inputRow.addView(etChat)
        inputRow.addView(TextView(this).apply {
            text = "发送"
            textSize = 14f
            typeface = IosUi.semibold()
            setTextColor(AppUi.ON_PRIMARY)
            gravity = Gravity.CENTER
            background = AppUi.rounded(this@PlayerActivity, AppUi.PRIMARY, 20)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            isClickable = true
            AppUi.pressable(this, 20)
            setOnClickListener { sendRoomChat() }
        })
        roomPanel.addView(inputRow)
    }

    private fun toggleRoomPanel() {
        if (room.isEmpty()) {
            toast("当前是独立播放，未加入房间")
            return
        }
        if (lastOrientationPortrait) {
            // 竖屏已停靠：直接聚焦输入框弹键盘
            etChat.requestFocus()
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(etChat, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        } else {
            roomPanelOpen = !roomPanelOpen
            if (roomPanelOpen) {
                // 打开浮层时把输入框推到聊天区底部
                roomPanel.animate().cancel()
                roomPanel.visibility = View.VISIBLE
                roomPanel.alpha = 0f
                roomPanel.animate().alpha(1f).setDuration(160).start()
                chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            } else {
                roomPanel.visibility = View.GONE
            }
        }
    }

    private fun onRoomUsers(users: List<String>) {
        val first = !roomUsersKnown
        val old = roomUserList
        roomUserList = users
        PlayBridge.lastUsers = users
        roomUsers = users.size
        roomUsersKnown = true
        if (!first) {
            val joined = users.filter { it !in old && it != myName && it.isNotBlank() }
            val left = old.filter { it !in users && it != myName && it.isNotBlank() }
            joined.forEach {
                toast("$it 加入了房间")
                addSystemChat("$it 加入了房间")
            }
            left.forEach {
                toast("$it 离开了房间")
                addSystemChat("$it 离开了房间")
            }
            // 有成员新加入：把当前房间倍速补发给新成员（倍速不在服务器 State 里，靠房内成员转发）
            if (joined.isNotEmpty() && room.isNotEmpty()) {
                PlayBridge.syncSendSpeed?.invoke(userSpeed)
                // 补发直链给新成员：只补发「当前片源」的直链，避免把已换掉的旧片源直链再发出去
                PlayBridge.lastPublishedLink?.takeIf {
                    it.fresh() && (PlayBridge.currentFileId.isEmpty() || it.fileId == PlayBridge.currentFileId)
                }?.let { PlayBridge.syncSendDirectLink?.invoke(it) }
            }
        }
        refreshRoomUi()
    }

    private fun onRoomChat(username: String, message: String) {
        val mine = username == myName && myName.isNotEmpty()
        if (mine) {
            val now = System.currentTimeMillis()
            val idx = recentOwnChats.indexOfFirst { it.first == message && now - it.second < 3000L }
            if (idx >= 0) {
                // 本机刚发出去的评论被服务器回显：本地已经显示过，跳过避免重复
                recentOwnChats.removeAt(idx)
                return
            }
        }
        addChatBubble(username, message, mine)
        // 全屏模式下以浮动气泡展示（5 秒后淡出），同时记入历史评论
        appendSessionComment(username, message, mine)
    }

    private fun rememberOwnChat(text: String) {
        val now = System.currentTimeMillis()
        while (recentOwnChats.isNotEmpty() && now - recentOwnChats.first().second > 5000L) {
            recentOwnChats.removeFirst()
        }
        recentOwnChats.addLast(text to now)
    }

    private fun refreshRoomUi() {
        if (!::roomPill.isInitialized) return
        val hasRoom = room.isNotEmpty()
        roomPill.visibility = if (hasRoom) View.VISIBLE else View.GONE
        val list = if (roomUserList.isEmpty() && hasRoom) listOf(myName.ifEmpty { "我" }) else roomUserList
        tvRoomCount.text = list.size.coerceAtLeast(if (hasRoom) 1 else 0).toString()
                tvRoomTitle.text = "房间聊天"
        tvRoomCount.text = list.size.coerceAtLeast(if (hasRoom) 1 else 0).toString()
        if (::tvSyncCount.isInitialized) tvSyncCount.text = if (hasRoom) "${list.size} 人在线" else "未加入房间"
        tvRoomCode.text = if (hasRoom) "房码 $room" else ""
        tvRoomCode.visibility = if (hasRoom) View.VISIBLE else View.GONE
        if (::tvInvite.isInitialized) tvInvite.visibility = if (hasRoom) View.VISIBLE else View.GONE
        chipUsers.setUsers(list.map { if (it == myName && myName.isNotEmpty()) "$it（我）" else it }, PlayBridge.roomOwner)
        refreshUserAvatars()
        if (!hasRoom && chatContainer.childCount == 0) {
            addSystemChat("当前是独立播放；加入房间后可以看到朋友并一起发评论")
        }
        updateFsCommentBarVisibility()
    }

    private fun hydrateChatHistory() {
        try {
            val hist = synchronized(PlayBridge.chatHistory) {
                PlayBridge.chatHistory.takeLast(30).toList()
            }
            val now = System.currentTimeMillis()
            var i = 0
            for (p in hist) {
                val mine = p.first == myName && myName.isNotEmpty()
                addChatBubble(p.first, p.second, mine)
                sessionComments.add(
                    Triple(p.first.ifEmpty { "房友" }, p.second, now - (hist.size - i) * 1000L)
                )
                i++
            }
            updateFsHistoryBadge()
        } catch (_: Exception) {
        }
    }

    private fun sendRoomChat() {
        val text = etChat.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (room.isEmpty()) {
            toast("当前是独立播放，先加入房间才能发评论")
            return
        }
        val sender = PlayBridge.syncSendChat
        if (sender == null) {
            toast("房间连接已断开，请返回主页重新进入房间")
            return
        }
        val me = myName.ifEmpty { "我" }
        rememberOwnChat(text)
        sender.invoke(text)
        etChat.setText("")
        PlayBridge.chatHistory.add(me to text)
        addChatBubble(me, text, true)
        appendSessionComment(me, text, true)
    }

    private fun addChatBubble(username: String, message: String, isMine: Boolean) {
        if (!::chatContainer.isInitialized) return
        val bubble = TextView(this).apply {
            text = if (isMine) message else "${username.ifEmpty { "房友" }}：$message"
            textSize = 14f
            setTextColor(if (isMine) AppUi.ON_PRIMARY else AppUi.TEXT1)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = AppUi.rounded(
                this@PlayerActivity,
                if (isMine) AppUi.PRIMARY else AppUi.SURFACE2,
                16
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            maxWidth = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isMine) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        }
        row.addView(bubble)
        chatContainer.addView(row)
        while (chatContainer.childCount > 80) chatContainer.removeViewAt(0)
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun addSystemChat(text: String) {
        if (!::chatContainer.isInitialized) return
        chatContainer.addView(TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(0x88FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ==================== 全屏同步评论气泡 / 历史面板 ====================
    private fun buildFsCommentBar() {
        fsCommentBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@PlayerActivity, 0xCC1A1922.toInt(), 22, 0x33FFFFFF, 1)
            setPadding(dp(14), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { bottomMargin = dp(8) }
            visibility = View.GONE
        }
        etFsComment = EditText(this).apply {
            hint = "发条评论，全房间弹气泡…"
            setHintTextColor(0x77FFFFFF)
            setTextColor(Color.WHITE)
            textSize = 13.5f
            isSingleLine = true
            background = null
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            // 关键：禁止横屏输入法进入全屏提取编辑模式，保持半屏键盘，视频仍可见
            imeOptions = EditorInfo.IME_ACTION_SEND or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            inputType = InputType.TYPE_CLASS_TEXT
            setOnEditorActionListener { _, _, _ -> sendFsComment(); true }
        }
        fsCommentBar.addView(etFsComment)

        tvFsHistory = TextView(this).apply {
            text = "历史 0"
            textSize = 12f
            typeface = IosUi.semibold()
            setTextColor(0xFFD9D4FF.toInt())
            background = AppUi.rounded(this@PlayerActivity, 0x33FFFFFF, 14)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            contentDescription = "查看历史评论"
            AppUi.pressable(this, 14)
            setOnClickListener { openFsHistory() }
        }
        fsCommentBar.addView(tvFsHistory, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(6) })

        fsCommentBar.addView(TextView(this).apply {
            text = "发送"
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(AppUi.ON_PRIMARY)
            gravity = Gravity.CENTER
            background = AppUi.rounded(this@PlayerActivity, AppUi.PRIMARY, 18)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
            isClickable = true
            AppUi.pressable(this, 18)
            setOnClickListener { sendFsComment() }
        })
    }

    /** 气泡浮层：挂在视频之上、不拦截任何触摸 */
    private fun buildBubbleOverlay() {
        bubbleLayer = FrameLayout(this).apply {
            isClickable = false
            isFocusable = false
        }
        bubbleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            isClickable = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(14)
                topMargin = dp(60)
            }
        }
        bubbleLayer.addView(bubbleColumn)
        root.addView(bubbleLayer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // 顶部在线观众头像条（横屏全屏时显示在状态栏/标题栏下方，可横向滚动）
        avatarStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(14)
                topMargin = dp(50)
            }
        }
        avatarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = AppUi.rounded(this@PlayerActivity, 0xB314131A.toInt(), 16, 0x22FFFFFF, 1)
        }
        avatarStrip.addView(avatarRow, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(avatarStrip)
    }

    /** 刷新在线观众头像条（同一房间按成员顺序分配不重复的颜色头像） */
    private fun refreshUserAvatars() {
        if (!::avatarRow.isInitialized || !::avatarStrip.isInitialized) return
        val hasRoom = room.isNotEmpty()
        val list = if (roomUserList.isEmpty() && hasRoom) {
            listOf(myName.ifEmpty { "我" })
        } else roomUserList
        avatarRow.removeAllViews()
        for (u in list) {
            val av = Avatars.circle(this, u, 26, list)
            av.contentDescription = u
            avatarRow.addView(av, LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(6) })
        }
        avatarStrip.visibility = if (hasRoom && !lastOrientationPortrait && !inPip) View.VISIBLE else View.GONE
    }

    /** 半透明历史评论面板 */
    private fun buildHistoryPanel() {
        fsHistoryScrim = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeFsHistory() }
        }
        fsHistoryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AppUi.rounded(this@PlayerActivity, 0xF214131A.toInt(), 22, 0x30FFFFFF, 1)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            isClickable = true
            setOnClickListener { }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvFsHistoryTitle = TextView(this).apply {
            text = "历史评论"
            textSize = 16f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvClose = TextView(this).apply {
            text = "关闭"
            textSize = 13f
            setTextColor(0xFFB9B3FF.toInt())
            setPadding(dp(10), dp(4), dp(2), dp(4))
            isClickable = true
            AppUi.pressable(this, 10)
            setOnClickListener { closeFsHistory() }
        }
        header.addView(tvFsHistoryTitle)
        header.addView(tvClose)
        fsHistoryCard.addView(header)
        fsHistoryScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) }
        }
        fsHistoryList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }
        fsHistoryScroll.addView(fsHistoryList, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        fsHistoryCard.addView(fsHistoryScroll)
        fsHistoryScrim.addView(fsHistoryCard, FrameLayout.LayoutParams(
            dp(400), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER
        ).apply {
            topMargin = dp(34)
            bottomMargin = dp(22)
        })
        root.addView(fsHistoryScrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
    }

    private fun shouldShowBubbles(): Boolean =
        !isPortraitNow() && !inPip && !finishing && room.isNotEmpty()

    private fun avatarColor(name: String): Int = Avatars.colorFor(name, roomUserList)

    /** 记录一条会话评论：更新历史角标；全屏时投递浮动气泡 */
    private fun appendSessionComment(username: String, message: String, mine: Boolean) {
        if (!::tvFsHistory.isInitialized) return
        val name = username.ifEmpty { "房友" }
        val ts = System.currentTimeMillis()
        sessionComments.add(Triple(name, message, ts))
        if (sessionComments.size > 300) sessionComments.removeAt(0)
        updateFsHistoryBadge()
        if (fsHistoryOpen) {
            // 历史面板打开期间：新评论直接进列表，不弹气泡
            addHistoryRow(name, message, ts, mine)
            fsHistoryScroll.post { fsHistoryScroll.fullScroll(View.FOCUS_DOWN) }
        } else if (shouldShowBubbles()) {
            bubbleQueue.addLast(name to message)
            fileLog("bubble enqueue user=$name msg=${message.take(24)} queue=${bubbleQueue.size} active=${activeBubbles.size}")
            pumpBubbles()
        } else {
            fileLog("bubble skip portrait=${isPortraitNow()} pip=$inPip room=$room")
        }
    }

    private fun updateFsHistoryBadge() {
        if (::tvFsHistory.isInitialized) tvFsHistory.text = "历史 ${sessionComments.size}"
        if (::tvFsHistoryTitle.isInitialized) {
            tvFsHistoryTitle.text = if (sessionComments.isEmpty()) "历史评论" else "历史评论 · ${sessionComments.size} 条"
        }
    }

    private fun addBubbleView(user: String, message: String) {
        val avatar = Avatars.circle(this, user, 26, roomUserList)
        val nameTv = TextView(this).apply {
            text = user
            textSize = 11f
            typeface = IosUi.semibold()
            setTextColor(0xFFD9D4FF.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val msgTv = TextView(this).apply {
            text = message
            textSize = 13f
            setTextColor(Color.WHITE)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, 0)
            maxWidth = dp(250)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        }
        col.addView(nameTv)
        col.addView(msgTv)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@PlayerActivity, 0xE61B1A22.toInt(), 18, 0x2EFFFFFF, 1)
            setPadding(dp(8), dp(7), dp(12), dp(7))
            isClickable = false
            alpha = 0f
            translationX = dp(26).toFloat()
        }
        card.addView(avatar)
        card.addView(col)
        bubbleColumn.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        activeBubbles.add(card)
        bubbleExpiry[card] = System.currentTimeMillis() + BUBBLE_LIFE_MS
        card.animate().alpha(1f).translationX(0f).setDuration(180).start()
        ensureBubbleTicker()
        fileLog("bubble add colChildren=${bubbleColumn.childCount} active=${activeBubbles.size} colW=${bubbleColumn.width} colVis=${bubbleColumn.visibility}")
    }

    /** 同时最多显示 MAX_BUBBLES 条，其余排队轮播，避免重叠 */
    private fun pumpBubbles() {
        if (!::bubbleColumn.isInitialized || fsHistoryOpen) return
        while (activeBubbles.size < MAX_BUBBLES && bubbleQueue.isNotEmpty()) {
            val (u, m) = bubbleQueue.removeFirst()
            addBubbleView(u, m)
        }
    }

    private fun ensureBubbleTicker() {
        if (bubbleTickerOn) return
        bubbleTickerOn = true
        handler.postDelayed(bubbleTicker, 150)
    }

    private val bubbleTicker = object : Runnable {
        override fun run() {
            bubbleTickerOn = false
            if (finishing) return
            val now = System.currentTimeMillis()
            if (!fsHistoryOpen) {
                val iter = activeBubbles.iterator()
                while (iter.hasNext()) {
                    val v = iter.next()
                    val exp = bubbleExpiry[v] ?: (now + BUBBLE_LIFE_MS)
                    if (now >= exp) {
                        iter.remove()
                        bubbleExpiry.remove(v)
                        // 5 秒到：平滑淡出并移除
                        v.animate().alpha(0f).translationX(dp(18).toFloat()).setDuration(260)
                            .withEndAction { bubbleColumn.removeView(v) }.start()
                    }
                }
                if (activeBubbles.size < MAX_BUBBLES) pumpBubbles()
            }
            if (activeBubbles.isNotEmpty() || bubbleQueue.isNotEmpty()) {
                bubbleTickerOn = true
                handler.postDelayed(this, 150)
            }
        }
    }

    private fun openFsHistory() {
        if (!::fsHistoryScrim.isInitialized || fsHistoryOpen) return
        fsHistoryOpen = true
        fileLog("fsHistory open size=${sessionComments.size}")
        hideSoftKeyboard()
        try {
            etFsComment.clearFocus()
        } catch (_: Exception) {
        }
        rebuildHistoryList()
        fsHistoryScrim.bringToFront()
        fsHistoryScrim.animate().cancel()
        fsHistoryScrim.alpha = 0f
        fsHistoryScrim.visibility = View.VISIBLE
        fsHistoryScrim.animate().alpha(1f).setDuration(160).start()
        fsHistoryScroll.post { fsHistoryScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun closeFsHistory() {
        if (!fsHistoryOpen) return
        fsHistoryOpen = false
        fsHistoryScrim.animate().cancel()
        fsHistoryScrim.animate().alpha(0f).setDuration(140).withEndAction {
            if (!fsHistoryOpen) fsHistoryScrim.visibility = View.GONE
        }.start()
        // 恢复气泡自动消失：给当前还在屏上的气泡重新计时 5 秒
        val now = System.currentTimeMillis()
        for (v in activeBubbles) bubbleExpiry[v] = now + BUBBLE_LIFE_MS
        ensureBubbleTicker()
    }

    private fun hideSoftKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(root.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun rebuildHistoryList() {
        if (!::fsHistoryList.isInitialized) return
        fsHistoryList.removeAllViews()
        updateFsHistoryBadge()
        if (sessionComments.isEmpty()) {
            fsHistoryList.addView(TextView(this).apply {
                text = "本次观影还没有评论，发一条试试吧"
                textSize = 13f
                setTextColor(0x77FFFFFF)
                gravity = Gravity.CENTER
                setPadding(0, dp(40), 0, dp(40))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
            return
        }
        for (c in sessionComments) {
            addHistoryRow(c.first, c.second, c.third, c.first == myName && myName.isNotEmpty())
        }
    }

    private fun addHistoryRow(username: String, message: String, ts: Long, mine: Boolean) {
        if (!::fsHistoryList.isInitialized) return
        val avatar = Avatars.circle(this, username, 24, roomUserList)
        val timeText = try {
            java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date(ts))
        } catch (_: Exception) {
            ""
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = if (mine) "$username（我）" else username
            textSize = 12f
            typeface = IosUi.semibold()
            setTextColor(if (mine) 0xFFB9B3FF.toInt() else 0xFFD9D4FF.toInt())
        })
        head.addView(TextView(this).apply {
            text = "  $timeText"
            textSize = 10.5f
            setTextColor(0x66FFFFFF)
        })
        val msgTv = TextView(this).apply {
            text = message
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = AppUi.rounded(
                this@PlayerActivity,
                if (mine) 0xFF4B44C9.toInt() else 0xFF262530.toInt(), 14
            )
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(8) }
        }
        col.addView(head)
        col.addView(msgTv, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(8), 0, dp(2))
        }
        row.addView(avatar)
        row.addView(col)
        fsHistoryList.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun sendFsComment() {
        val text = etFsComment.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (room.isEmpty()) {
            toast("当前是独立播放，先加入房间才能发评论")
            return
        }
        val sender = PlayBridge.syncSendChat
        if (sender == null) {
            toast("房间连接已断开，请返回主页重新进入房间")
            return
        }
        val me = myName.ifEmpty { "我" }
        rememberOwnChat(text)
        sender.invoke(text)
        etFsComment.setText("")
        PlayBridge.chatHistory.add(me to text)
        addChatBubble(me, text, true)
        appendSessionComment(me, text, true)
        // 发完自动收起输入条与键盘，回到干净的播放器界面
        closeFsCommentComposer()
    }

    private fun clearBubbles() {
        bubbleQueue.clear()
        activeBubbles.clear()
        bubbleExpiry.clear()
        bubbleTickerOn = false
        handler.removeCallbacks(bubbleTicker)
        if (::bubbleColumn.isInitialized) {
            for (i in bubbleColumn.childCount - 1 downTo 0) {
                val v = bubbleColumn.getChildAt(i)
                v.animate().cancel()
                bubbleColumn.removeViewAt(i)
            }
        }
    }

    private fun updateFsCommentBarVisibility() {
        if (!::fsCommentBar.isInitialized) return
        val showInFullscreen = !lastOrientationPortrait && !inPip && room.isNotEmpty()
        // 评论按钮在底栏中间（紧挨前进10s），常显
        if (!showInFullscreen) {
            if (fsComposerOpen) {
                fsComposerOpen = false
                hideSoftKeyboard()
                try { etFsComment.clearFocus() } catch (_: Exception) {}
            }
            if (fsHistoryOpen) closeFsHistory()
        }
        // 输入条默认收起，只有点底栏「评论」按钮才展开（不长期悬浮在画面上）
        fsCommentBar.visibility = if (showInFullscreen && fsComposerOpen) View.VISIBLE else View.GONE
        refreshUserAvatars()
    }

    /** 底栏评论按钮：展开/收起半屏评论输入条 */
    private fun toggleFsCommentComposer() {
        fileLog("commentBtn click open=$fsComposerOpen portrait=$lastOrientationPortrait room=$room")
        if (room.isEmpty()) {
            toast("当前是独立播放，先加入房间才能发评论")
            return
        }
        if (inPip) return
        if (lastOrientationPortrait) {
            // 竖屏：评论按钮在底栏，点击直接聚焦下方聊天输入框
            toggleRoomPanel()
            return
        }
        if (fsComposerOpen) {
            closeFsCommentComposer()
        } else {
            openFsCommentComposer()
        }
    }

    private fun setComposerRowsHidden(hidden: Boolean) {
        if (::seekRow.isInitialized) seekRow.visibility = if (hidden) View.GONE else View.VISIBLE
        if (::btnRow.isInitialized) btnRow.visibility = if (hidden) View.GONE else View.VISIBLE
    }

    private fun openFsCommentComposer() {
        if (!::fsCommentBar.isInitialized || lastOrientationPortrait || inPip) return
        fileLog("openComposer room=$room")
        fsComposerOpen = true
        // 输入评论时只留评论条，隐藏进度条与按钮排，避免半屏键盘下控件挤在画面顶端
        setComposerRowsHidden(true)
        fsCommentBar.visibility = View.VISIBLE
        showControls(autoHide = false)
        etFsComment.requestFocus()
        etFsComment.postDelayed({
            if (!fsComposerOpen) return@postDelayed
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(etFsComment, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        }, 80)
    }

    private fun closeFsCommentComposer() {
        if (!fsComposerOpen) return
        fsComposerOpen = false
        hideSoftKeyboard()
        try {
            etFsComment.clearFocus()
        } catch (_: Exception) {
        }
        if (::fsCommentBar.isInitialized) fsCommentBar.visibility = View.GONE
        setComposerRowsHidden(false)
        showControls(autoHide = !pauseFlag)
    }

    /** 退出全屏 / 结束观影会话：清空气泡缓存、排队与历史评论状态 */
    private fun clearCommentOverlay() {
        clearBubbles()
        fsHistoryOpen = false
        if (fsComposerOpen) {
            fsComposerOpen = false
            hideSoftKeyboard()
            try { etFsComment.clearFocus() } catch (_: Exception) {}
        }
        if (::fsCommentBar.isInitialized) fsCommentBar.visibility = View.GONE
        setComposerRowsHidden(false)
        if (::fsHistoryScrim.isInitialized) {
            fsHistoryScrim.animate().cancel()
            fsHistoryScrim.visibility = View.GONE
        }
        sessionComments.clear()
        updateFsHistoryBadge()
    }

    // ==================== 房间分享链接 ====================
    private fun buildRoomInviteLink(): String {
        val r = room
        if (r.isEmpty()) return ""
        val sb = StringBuilder("bilisync://join?room=").append(URLEncoder.encode(r, "UTF-8"))
        val pin = LocalStore.roomPin(this, r)
        if (pin.length == 4) sb.append("&pin=").append(pin)
        val b = (res?.bvid?.ifEmpty { null } ?: bvid)?.takeIf { !it.startsWith("quark|") }
        if (b != null && b.isNotEmpty()) sb.append("&bvid=").append(b).append("&page=").append(pageIndex)
        return sb.toString()
    }

    /** 房间内生成并可复制的邀请链接（含二维码），好友点开即自动加入同一房间并同步播放 */
    private fun showRoomInviteDialog() {
        if (room.isEmpty()) {
            toast("当前是独立播放，先加入房间才能分享房间链接")
            return
        }
        val link = buildRoomInviteLink()
        val pin = LocalStore.roomPin(this, room)
        val passcode = if (pin.length == 4) "$room-$pin" else room
        val hasPin = pin.length == 4
        val sheet = IosSheet.create(this)
        sheet.maxHeightRatio = 0.58f
        sheet.largeTitle("分享房间", "好友点开链接即可加入并同步播放")

        // 口令 + 二维码合并为一张分组卡，间距/字体层级统一，整块口令可点击复制
        val mainCard = sheet.section()
        val passArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
            isClickable = true
            foreground = IosUi.ripple(this@PlayerActivity)
            setOnClickListener {
                copyTextToClipboard(passcode)
                toast("进房口令 $passcode 已复制")
            }
        }
        passArea.addView(Ios.tv(this, if (hasPin) "进房口令（点击复制）" else "房间码（点击复制）", Ios.Type.CAPTION, Ios.SECONDARY).apply {
            gravity = Gravity.CENTER
        })
        passArea.addView(Ios.tv(this, passcode, Ios.Type.VALUE, Ios.LABEL, 2).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.06f
            setPadding(0, dp(8), 0, dp(8))
        })
        mainCard.addView(passArea)
        mainCard.addView(Ios.hairline(this))
        try {
            val qr: Bitmap = BiliLogin.renderQrBitmap(link, 320)
            mainCard.addView(ImageView(this).apply {
                setImageBitmap(qr)
                layoutParams = LinearLayout.LayoutParams(dp(132), dp(132)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(12); bottomMargin = dp(12)
                }
            })
        } catch (_: Exception) {
        }

        sheet.gap(12)
        val actions = Ios.card(this)
        Ios.addRow(actions, Ios.cardTextButton(this, "复制邀请链接") {
            copyTextToClipboard(link)
            toast("房间邀请链接已复制，发给好友即可一起看")
        })
        Ios.addRow(actions, Ios.cardTextButton(this, "分享…") {
            try {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    val manual = if (hasPin) "进房口令 $passcode（手动输入填这一串即可）" else "房间码 $room"
                    putExtra(Intent.EXTRA_TEXT, "来 BiliSync 一起看 B 站吧！$manual，点开链接自动加入：$link")
                }
                startActivity(Intent.createChooser(share, "分享房间邀请链接"))
            } catch (_: Exception) {
            }
        })
        sheet.add(actions)
        sheet.footer(if (hasPin) "手动输入时填上面的进房口令即可，无需分开输两个码。"
                     else "好友点链接一键进入，或在 App 首页输入房间码 $room 加入。")
        sheet.show()
    }

    // ==================== 更换视频（房间内同步换源） ====================
    /** 底部「更换视频」半屏面板：输入 B 站链接 → 校验解析 → 成功则房间内所有成员同步换源 */
    private fun showSwitchSourceSheet() {
        if (!guardOwnerSwitch()) return
        fileLog("showSwitchSourceSheet room=$room cur=${res?.bvid}")
        val sheet = IosSheet.create(this)
        sheet.largeTitle(
            "更换视频",
            if (room.isEmpty()) "粘贴 B 站视频链接或 BV 号，解析成功后切换到新视频。"
            else "粘贴 B 站视频链接或 BV 号，解析成功后房间内所有成员同步切换。旧视频的评论与历史会被清空，解析失败不影响当前播放。"
        )
        val inputCard = sheet.section()
        val et = Ios.field(this, "bilibili.com/video/BV… 或 BV 号").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        Ios.addRow(inputCard, et, 0)

        val tvErr = Ios.tv(this, "", Ios.Type.CAPTION, Ios.RED).apply {
            visibility = View.GONE
            setPadding(dp(32), dp(8), dp(32), 0)
        }
        sheet.add(tvErr)
        fun showErr(msg: String) {
            if (msg.isEmpty()) { tvErr.visibility = View.GONE } else { tvErr.text = msg; tvErr.visibility = View.VISIBLE }
        }
        if (room.isNotEmpty()) sheet.footer("当前房间：$room")

        val quarkCard = sheet.section()
        Ios.addRow(quarkCard, Ios.row(this, "从夸克网盘选片", value = "会员满速", chevron = true) {
            sheet.dismiss()
            QuarkBrowserSheet.show(this@PlayerActivity, uiScope) { cookie, file, sub ->
                switchQuarkSourceInRoom(cookie, file, sub)
            }
        })

        var submit: () -> Unit = {}
        val btnGo = Ios.fillButton(this, "解析并切换") { submit() }
        sheet.addTop(20, btnGo)

        var parsing = false
        submit = {
            val raw = et.text?.toString()?.trim().orEmpty()
            if (parsing) {
                // 解析中，忽略重复点击
            } else if (raw.isEmpty()) {
                showErr("请先粘贴 B 站视频链接或 BV 号")
            } else if (!Regex("(?i)(BV[0-9A-Za-z]{10}|bilibili\\.com|b23\\.tv|bili2233\\.cn|acg\\.tv)").containsMatchIn(raw)) {
                showErr("链接无效或非 B 站链接")
            } else {
                showErr("")
                parsing = true
                btnGo.isEnabled = false
                btnGo.alpha = 0.5f
                btnGo.text = "解析中…"
                val cookie = BiliLogin.getCookie(this)
                val maxQn = BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this), BiliLogin.isVip(this))
                val wantQn = minOf(currentQn, maxQn)
                val wantPage = BiliParser.extractPage(raw)
                uiScope.launch {
                    try {
                        val nr = withContext(Dispatchers.IO) { BiliParser.parse(raw, wantPage, wantQn, cookie, maxQn) }
                        parsing = false
                        btnGo.isEnabled = true
                        btnGo.alpha = 1f
                        btnGo.text = "解析并切换"
                        if (res?.bvid == nr.bvid && res?.cid == nr.cid) {
                            showErr("当前已经在播放这个视频了")
                            return@launch
                        }
                        sheet.dismiss()
                        switchSourceInRoom(nr, wantPage.coerceIn(1, nr.pages.size))
                    } catch (e: Exception) {
                        parsing = false
                        btnGo.isEnabled = true
                        btnGo.alpha = 1f
                        btnGo.text = "解析并切换"
                        fileLog("switchSource parse failed: ${e.message}")
                        showErr("链接无效或非 B 站链接（${e.message ?: "解析失败"}）")
                    }
                }
            }
        }
        btnGo.setOnClickListener { submit() }
        et.setOnEditorActionListener { _, _, _ -> submit(); true }
        sheet.show()
        et.postDelayed({
            try {
                et.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        }, 320)
    }

    /** 本机换源：清空评论气泡/历史 → 加载新片源 → 通过 Set.file 让房间内所有成员同步切换 */
    private fun switchSourceInRoom(nr: BiliParser.Result, pg: Int) {
        if (!guardOwnerSwitch()) return
        fileLog("switchSource bvid=${nr.bvid} cid=${nr.cid} page=$pg room=$room")
        // 换源过程：清空上一视频的评论气泡缓存与历史评论记录
        clearCommentOverlay()
        PlayBridge.result = nr
        PlayBridge.page = pg
        res = nr
        bvid = nr.bvid
        pageIndex = pg.coerceIn(1, nr.pages.size)
        firstGlobalApplied = false
        syncSyncedOnce = false
        suppressReport = false
        // applyResult 内检测到 fileId 变化 → syncSetFile 广播 Set.file；其他成员收到后 followRemoteFile
        applyResult(nr, autoPlay = true, startPosMs = 0L)
        if (isSyncOn()) reportLocal(true)
        toast(if (room.isEmpty()) "已更换视频" else "已更换视频并同步给房间成员")
    }

    /** 从夸克网盘选片换源：取会员直链 → 构造夸克片源 → 以发布者身份 applyResult（Set.file + 下发直链） */
    private fun switchQuarkSourceInRoom(cookie: String, file: QuarkParser.QuarkFile, sub: QuarkParser.QuarkFile? = null) {
        if (!guardOwnerSwitch()) return
        if (cookie.isEmpty()) return
        toast("正在获取夸克会员播放流：${file.name}" + if (sub != null) "（附带字幕）" else "")
        uiScope.launch {
            try {
                val link = withContext(Dispatchers.IO) { QuarkParser.getDownloadUrl(cookie, file.fid) }
                LocalStore.setQuarkCookie(this@PlayerActivity, cookie)
                val series = LocalStore.quarkSeries(this@PlayerActivity, file.fid)
                val pages = if (series != null && series.parts.size >= 2)
                    series.parts.mapIndexed { i, p -> BiliParser.Page(i.toLong() + 1, i + 1, p.name, 0) }
                else listOf(BiliParser.Page(0L, 1, file.name, link.durationSec))
                val title = if (series != null && series.parts.size >= 2) series.dirName else file.name
                val curPart = series?.parts?.firstOrNull { it.fid == file.fid }
                val r = BiliParser.Result(
                    bvid = "quark|${file.fid}", cid = 0L, title = title,
                    pages = pages,
                    playUrl = link.url, videoUrl = null, audioUrl = null, isDash = false,
                    quality = 0, acceptQuality = listOf(0), durationSec = link.durationSec,
                    sourceKind = "quark", sourceFid = file.fid,
                    httpCookie = link.cookie.ifEmpty { cookie }, httpReferrer = QuarkParser.REFERER, httpUserAgent = QuarkParser.UA,
                    subFid = curPart?.subFid ?: sub?.fid.orEmpty(), subName = curPart?.subName ?: sub?.name.orEmpty(),
                    quarkRes = link.resolution, quarkAvail = link.available
                )
                fileLog("switchQuarkSource fid=${file.fid} ${link.resolution} ${if (link.isHls) "会员HLS" else "原文件"} dur=${link.durationSec}" +
                    if (pages.size > 1) " · 共 ${pages.size} P" else "")
                val startPg = if (series != null && series.parts.size >= 2)
                    (series.parts.indexOfFirst { it.fid == file.fid } + 1).coerceAtLeast(1) else 1
                clearCommentOverlay()
                PlayBridge.result = r
                PlayBridge.page = startPg
                res = r
                bvid = r.bvid
                pageIndex = startPg
                firstGlobalApplied = false
                syncSyncedOnce = false
                                suppressReport = false
                applyResult(r, autoPlay = true, startPosMs = 0L)
                if (isSyncOn()) reportLocal(true)
                toast(if (room.isEmpty()) "已切换到夸克片源" else "已切换到夸克片源并同步给房间成员")
            } catch (e: Exception) {
                fileLog("switchQuarkSource 取链失败：${e.message}")
                toast("夸克取链失败：${e.message}")
            }
        }
    }

    private fun copyTextToClipboard(text: String) {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("BiliSync 房间邀请链接", text))
        } catch (_: Exception) {
        }
    }

    // ==================== mpv（libmpv 内核） ====================
    private val mpvObserver = object : MPVLib.EventObserver {
        override fun event(eventId: Int) {
            handler.post {
                when (eventId) {
                    MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> onFileLoaded()
                    MPVLib.MpvEvent.MPV_EVENT_END_FILE -> onFileEnded()
                }
            }
        }

        override fun eventProperty(property: String) {}

        override fun eventProperty(property: String, value: Long) {}

        override fun eventProperty(property: String, value: Boolean) {
            when (property) {
                "pause" -> pauseFlag = value
                "paused-for-cache" -> {
                    if (pausedForCache != value) {
                        pausedForCache = value
                        cachePauseAt = if (value) System.currentTimeMillis() else 0L
                        fileLog("mpv paused-for-cache=$value pos=${posMs / 1000.0}")
                    }
                }
                "eof-reached" -> eofReached = value
            }
        }

        override fun eventProperty(property: String, value: String) {
            if (property == "hwdec-current") hwdecCurrent = value
        }

        override fun eventProperty(property: String, value: Double) {
            when (property) {
                "time-pos" -> {
                    posMs = (value * 1000.0).toLong()
                    posAtClock = SystemClock.elapsedRealtime()
                    if (value > 0) lastPosAt = System.currentTimeMillis()
                }
                "duration" -> if (value > 0) durationMs = (value * 1000.0).toLong()
                "video-params/aspect" -> if (value > 0) videoAspect = value
                "video-params/w" -> videoW = value.toInt()
            }
        }
    }

    private val mpvLog = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            // 完整 mpv 日志（含 info/verbose）落盘，供定位黑屏/解码问题
            try {
                val f = java.io.File(filesDir, "mpv.log")
                if (f.exists() && f.length() > 400_000) f.delete()
                f.appendText("${System.currentTimeMillis()} [$level] $prefix: $text\n")
            } catch (_: Exception) {
            }
            if (level > MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN) return
            val line = "[$level] $prefix: $text"
            if (level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
                lastMpvError = line.take(240)
            }
            appendMpvLog(line)
        }
    }

    /** 诊断：dump 关键 mpv 属性（定位有声音无画面时用） */
    private fun dumpProps(tag: String) {
        try {
            val keys = arrayOf(
                "vo-configured", "current-vo", "video-format", "video-codec", "hwdec-current",
                "video-params/aspect", "video-params/w", "video-params/h", "width", "height",
                "track-list/count", "current-tracks/video/id", "current-tracks/audio/id",
                "decoder-video-format", "frame-drop-count", "display-fps", "estimated-vf-fps",
                "video-bitrate", "audio-bitrate", "paused-for-cache", "core-idle"
            )
            val sb = StringBuilder("diag[$tag]")
            for (k in keys) {
                val v = try {
                    MPVLib.getPropertyString(k)
                } catch (e: Exception) {
                    "EX"
                }
                sb.append(' ').append(k).append('=').append(v ?: "null")
            }
            fileLog(sb.toString())
        } catch (_: Exception) {
        }
    }

    private fun initMpv() {
        // CA 证书（mpv/ffmpeg 走 https 需要）
        val ca = java.io.File(filesDir, "cacert.pem")
        if (!ca.exists()) {
            try {
                assets.open("cacert.pem").use { i -> ca.outputStream().use { o -> i.copyTo(o) } }
            } catch (e: Exception) {
                fileLog("copy cacert failed: ${e.message}")
            }
        }
        val rr = try {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.refreshRate
        } catch (_: Exception) {
            60f
        }
        MpvView.hwdecDefault = if (uiPrefs?.getBoolean("hwdec_soft_only", false) == true) "no" else "mediacodec-copy"
        mpvView.initialize(filesDir.path, cacheDir.path, ca.path, rr)

        MPVLib.addObserver(mpvObserver)
        MPVLib.addLogObserver(mpvLog)
        val f = MPVLib.MpvFormat
        MPVLib.observeProperty("time-pos", f.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("duration", f.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("pause", f.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("paused-for-cache", f.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("eof-reached", f.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("video-params/aspect", f.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("video-params/w", f.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("hwdec-current", f.MPV_FORMAT_STRING)
        handler.post(ticker)
    }

    private fun mpvSeek(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        posMs = target
        MPVLib.command(arrayOf("seek", String.format(Locale.US, "%.3f", target / 1000.0), "absolute+exact"))
        lastPosAt = System.currentTimeMillis()
    }

    private fun setPaused(p: Boolean) {
        if (p) cancelAutoNext()
        pauseFlag = p
        MPVLib.setPropertyBoolean("pause", p)
    }

    private fun setSpeed(v: Float) {
        MPVLib.setPropertyDouble("speed", v.toDouble())
    }

    private fun effectiveDurationMs(): Long {
        val d = if (durationMs > 0) durationMs else videoDurationMs
        return if (d > 0) d else 1L
    }

    private fun updatePlayIcon() {
        btnPlay.updateIcon(if (!pauseFlag && fileLoaded) "pause" else "play", Color.WHITE)
    }

    private fun onFileLoaded() {
        fileLoaded = true
        loadedGen = loadGen
        recoverCount = 0
        eofReached = false
        pausedForCache = false
        errorMessage = null
        lastPosAt = System.currentTimeMillis()
        fileLoadedAt = System.currentTimeMillis()
        try {
            MPVLib.getPropertyDouble("duration")?.let { if (it > 0) durationMs = (it * 1000.0).toLong() }
            MPVLib.getPropertyDouble("video-params/aspect")?.let { if (it > 0) videoAspect = it }
        } catch (_: Exception) {
        }
        fileLog("mpv file-loaded dur=${durationMs}ms aspect=$videoAspect hwdec=$hwdecCurrent")
        // 内嵌字幕轨在文件加载后才可枚举：稍等百万分之一秒（demuxer 就绪）再刷新字幕面板条目
        handler.postDelayed({ if (!isFinishing && !isDestroyed) refreshEmbeddedSubs() }, 350L)
        // DASH 分轨：主文件加载后挂外挂音轨
        mpvView.onFileLoaded()
        dumpProps("loaded")
        // start 选项在 init 之后可能不生效：若期望从非 0 位置续播但实际从 0 开始，补一次 seek
        if (wantStartMs > 1500 && posMs < 800 && durationMs > wantStartMs) {
            fileLog("seek to wantStart=$wantStartMs after load (pos=$posMs)")
            mpvSeek(wantStartMs)
        }
        updatePlayIcon()
        res?.let { updateInfoUi(it) }
        showControls(autoHide = !pauseFlag)
    }

    // ==================== 自动连播下一集（只房主/独立播放；成员跟随房主 Set.file） ====================

    private fun cancelAutoNext() {
        autoNextToken++
        autoNextRunnable?.let { handler.removeCallbacks(it) }
        autoNextRunnable = null
    }

    private fun isOwnerOrSolo(): Boolean =
        room.isEmpty() || (myName.isNotEmpty() && PlayBridge.roomOwner == myName)

    /** 当前片源是否有下一集（B 站分 P / 合集 / 夸克整季分 P） */
    private fun nextEpisodePlan(r: BiliParser.Result): Pair<String, () -> Unit>? {
        if (r.isQuark) {
            val series = LocalStore.quarkSeries(this@PlayerActivity, r.sourceFid) ?: return null
            if (pageIndex < 1 || pageIndex >= series.parts.size) return null
            val next = pageIndex + 1
            return "第 $next P：${series.parts[next - 1].name}" to { switchPage(next) }
        }
        if (r.seasonEpisodes.isNotEmpty() && r.seasonIndex in 1 until r.seasonEpisodes.size) {
            val ep = r.seasonEpisodes[r.seasonIndex]
            return "第 ${ep.index} 集：${ep.title}" to { switchSeasonEpisode(r.seasonIndex + 1) }
        }
        if (r.pages.size > 1 && pageIndex in 1 until r.pages.size) {
            val next = pageIndex + 1
            return "P$next：${r.pages[next - 1].part}" to { switchPage(next) }
        }
        return null
    }

    /** 正常播完后：房主 4 秒后自动切下一集；倒计时期间暂停/拖动/切集/退出都会取消 */
    private fun scheduleAutoNext() {
        if (autoNextRunnable != null) return
        if (!isOwnerOrSolo()) return
        if (pauseFlag || globalPaused) return
        val r = res ?: return
        val plan = nextEpisodePlan(r) ?: return
        val token = ++autoNextToken
        toast("4 秒后自动播放：${plan.first}（暂停/拖动可取消）")
        val run = Runnable {
            autoNextRunnable = null
            if (token != autoNextToken || finishing || pauseFlag || globalPaused) return@Runnable
            fileLog("auto-next -> ${plan.first}")
            plan.second()
        }
        autoNextRunnable = run
        handler.postDelayed(run, 4000L)
    }

    private fun onFileEnded() {
        updatePlayIcon()
        if (finishing) return
        // 主动 stop 换源触发的旧文件 END_FILE：不是新片源失败，直接忽略
        if (System.currentTimeMillis() < ignoreEndFileUntil) return
        if (eofReached) {
            // 正常播完
            lastFileEndedAt = System.currentTimeMillis()
            showControls(autoHide = false)
            scheduleAutoNext()
            return
        }
        // 拖到片尾（seek 到时长附近）时 mpv 的 END_FILE 可能先于 eof-reached 属性到达：
        // 位置已在片尾 ±1.5s 内按「正常播完」处理。否则会走「播放中断 recover」→ 从片尾位置
        // 重新加载 → 立刻又 END_FILE → 无限 recover 循环，之后 mpv 内核僵死、切 P/换源全部失效
        //（用户实测：上一 P 播完没及时切 P，之后完全卡死）。
        val eofDur = if (videoDurationMs > 0) videoDurationMs else durationMs
        if (eofDur > 0 && posMs >= eofDur - 1500L) {
            eofReached = true
            lastFileEndedAt = System.currentTimeMillis()
            fileLog("end-of-file by pos=${posMs / 1000.0}（eof-reached 属性未置位），按正常播完处理")
            showControls(autoHide = false)
            scheduleAutoNext()
            return
        }
        val gen = loadGen
        if (fileLoaded) {
            // 播放中途被中断（网络断开/出错）：若进度不再推进则重新解析续播
            val at = posMs
            handler.postDelayed({
                if (!finishing && gen == loadGen && fileLoaded && posMs == at) {
                    fileLog("mpv playback aborted mid-way gen=$gen err=$lastMpvError")
                    recover("播放中断")
                }
            }, 1500)
            return
        }
        // 换源/首次加载时旧文件也会触发 END_FILE：延迟确认新文件是否真的加载成功
        handler.postDelayed({
            if (!finishing && gen == loadGen && loadedGen != gen && !loading) {
                fileLog("mpv load failed gen=$gen err=$lastMpvError")
                recover("加载失败")
            }
        }, 8000)
    }

    /** 解析当前 bvid + pageIndex，成功后播放并从 startPosMs 续播 */
    private fun loadSource(page: Int, startPosMs: Long, autoPlay: Boolean) {
        if (bvid.isEmpty()) {
            toast("没有可播放的视频")
            finish()
            return
        }
        // 夸克私有文件不能走 BiliParser.parse：等房主下发直链
        if (bvid.startsWith("quark|")) {
            followRemoteFile(bvid)
            return
        }
        if (loading) return
        setLoading(true)
        errorMessage = null
        fileLog("loadSource page=$page start=$startPosMs autoPlay=$autoPlay")
        val cookie = BiliLogin.getCookie(this)
        val maxQn = BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this), BiliLogin.isVip(this))
        val wantQn = minOf(currentQn, maxQn)
        uiScope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    BiliParser.parse(bvid, page, wantQn, cookie, maxQn)
                }
                setLoading(false)
                res = r
                bvid = r.bvid
                pageIndex = page.coerceIn(1, r.pages.size)
                applyResult(r, autoPlay, startPosMs)
            } catch (e: Exception) {
                setLoading(false)
                fileLog("loadSource failed bvid=$bvid page=$page qn=$wantQn: ${e.javaClass.simpleName}: ${e.message}")
                if (!isDestroyed) showError("解析/加载失败：${e.message}\n（点此重试）")
            }
        }
    }

    private fun showError(msg: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            errorMessage = msg
            tvBuffering.text = msg
            tvBuffering.visibility = View.VISIBLE
            tvBuffering.setOnClickListener {
                tvBuffering.setOnClickListener(null)
                errorMessage = null
                tvBuffering.visibility = View.GONE
                recoverCount = 0
                if (res != null) {
                    recover("手动重试")
                } else {
                    loadSource(pageIndex, 0L, true)
                }
            }
        }
    }

    private fun applyResult(r: BiliParser.Result, autoPlay: Boolean, startPosMs: Long, previewPause: Boolean = false) {
        cancelAutoNext()
        fileLog("applyResult title=${r.title} q=${r.quality} dash=${r.isDash} v=${r.videoUrl?.take(80)} a=${r.audioUrl?.take(80)} play=${r.playUrl.take(80)} start=$startPosMs autoPlay=$autoPlay probe=${BiliParser.lastProbeInfo.take(260)}")
        hideWaitHint()
        // 记录「加载前的 EOF 状态」（下方重置块会把 eofReached 清掉）：上一部片源播到片尾时，
        // mpv 内核大概率已僵死，加载前直接换新内核
        val priorEof = eofReached
        // 切换片源瞬间可能拿到上一个片源的旧进度（可能超出新视频时长导致 mpv 卡在缓冲）：越界则从 0 开始
        val startMs = if (r.durationSec > 0 && startPosMs >= r.durationSec * 1000L - 1000L) 0L else startPosMs.coerceAtLeast(0L)
        PlayBridge.lastApplyStartMs = startMs
        previewPaused = previewPause
        previewUserSeeked = false
        if (previewPause) previewMaxPosMs = startMs
        res = r
        loadSubtitlesFor(r)
        loadGen++
        fileLoaded = false
        eofReached = false
        pausedForCache = false
        errorMessage = null
        posMs = startMs
        wantStartMs = startMs
        loadStartAt = System.currentTimeMillis()
        fileLoadedAt = 0L
        cachePauseAt = 0L
        videoAspect = 0.0
        videoW = 0
        lastAppliedAspect = 0f
        lastPosAt = 0L
        lastMpvError = ""
        videoDurationMs = if (r.durationSec > 0) r.durationSec * 1000L else 0L
        durationMs = videoDurationMs
        val startSec = startMs / 1000.0
        val dash = r.isDash && !r.videoUrl.isNullOrEmpty()
        val ck = r.httpCookie.ifEmpty { null }
        val ref = r.httpReferrer.ifEmpty { null }
        val ua = r.httpUserAgent.ifEmpty { null }
        // 长时间播放后旧 DASH 流可能处于 reconnect=1 断流重连态（mpv 日志反复 curl retrying），
        // 若直接 loadfile replace，旧 demuxer 的重连会拖住新文件加载，表现为「切 P 长时间缓冲」。
        // 切源前显式 stop 清掉旧流与 pending，再加载新片源。
        // 注意：stop 会让 mpv 为旧文件补发 END_FILE，必须屏蔽这段窗口，否则 8 秒后会把
        // 「大文件（如 Remux 的 moov 头几十 MB、要下载几十秒才 file-loaded）还在读头」误判失败并 recover，
        // 每次 recover 又重新下载头部，形成永远卡在缓冲的循环。
        // EOF 后 mpv 内核大概率僵死（实测 loadfile 无任何响应，要等 3 次加载超时约 65s 才靠
        // 内核重建救回）：检测到「上一部片源刚播到片尾」时，直接换新内核加载，把 65s 卡死变成 1s
        if (priorEof || System.currentTimeMillis() - lastFileEndedAt < 60_000L) {
            fileLog("previous source ended at EOF -> rebuild mpv core before load")
            rebuildMpvCore()
        }
        ignoreEndFileUntil = System.currentTimeMillis() + 2000
        try { mpvView.stop() } catch (_: Exception) {}
        if (dash) {
            mpvView.play(r.videoUrl!!, r.audioUrl, startSec, paused = !autoPlay, speed = userSpeed.toDouble(),
                referrer = ref, userAgent = ua, cookie = ck)
        } else {
            mpvView.play(r.playUrl, null, startSec, paused = !autoPlay, speed = userSpeed.toDouble(),
                referrer = ref, userAgent = ua, cookie = ck)
        }
        pauseFlag = !autoPlay
        if (autoPlay) pausedByUser = false
        btnPlay.updateIcon(if (autoPlay) "pause" else "play", Color.WHITE)
        updateInfoUi(r)
        // 切视频（含夸克/无弹幕片源）一律先清空上一部视频的弹幕，避免旧弹幕残留无法关闭
        danmakuView.clearItems()
        danmakuView.timeOffsetMs = 0L
        danmakuCid = -1L
        danmakuTotal = -1
        danmakuMatchState = null
        danmakuMatchLabel = ""
        danmakuMatchWarn = ""
        if (r.isQuark) loadMatchedDanmaku(r) else loadDanmaku(r)
        showControls(autoHide = autoPlay)
        // 同步：片源变化（切 P / 换视频）→ Set.file；用户操作驱动的加载才上报
        val fileId = if (r.isQuark) "quark|${r.sourceFid}" else "bili|${r.bvid}|${r.cid}"
        // 记住本房间上次播放的片源：退出房间 / 重新进入时若服务器上没有可用片源，用它恢复播放
        if (room.isNotEmpty()) {
            try {
                LocalStore.setRoomSource(
                    this, room, r.bvid, pageIndex, r.title,
                    posMs = startMs.coerceAtLeast(0L),
                    durMs = if (r.durationSec > 0) r.durationSec * 1000L else 0L
                )
            } catch (_: Exception) {
            }
        }
        val fileChanged = fileId != PlayBridge.currentFileId
        if (fileChanged) {
            PlayBridge.currentFileId = fileId
            if (!r.isQuark && r.bvid.isNotBlank()) {
                try {
                    LocalStore.addHistory(this, LocalStore.HistoryEntry(
                        bvid = r.bvid, title = r.title, cover = r.cover, owner = r.owner,
                        durationSec = r.durationSec, ts = System.currentTimeMillis(),
                        room = room
                    ))
                } catch (_: Exception) {}
                refreshHistoryStrip()
            }
            firstGlobalApplied = false
            lastSourceSwitchAt = System.currentTimeMillis()
        }
        if (isSyncOn()) {
            val owner = PlayBridge.roomOwner
            // 只有本机明确是房主（或独立播放）才可发布；成员（含房主身份未确立/为空）只本地 adopt
            val iAmPublisher = room.isEmpty() || (owner.isNotEmpty() && owner == myName)
            // 夸克同一集换画质：fileId 不变但 URL/Cookie/档位变了，也要重新下发直链让成员跟到新流
            val republishQuark = r.isQuark && !suppressReport && iAmPublisher
            if (fileChanged || republishQuark) {
                val dl = PlayBridge.DirectLink(
                    fileId = fileId,
                    videoUrl = r.videoUrl,
                    audioUrl = r.audioUrl,
                    playUrl = r.playUrl,
                    isDash = r.isDash,
                    quality = r.quality,
                    durationSec = r.durationSec,
                    title = r.title,
                    sentAt = System.currentTimeMillis(),
                    cookie = r.httpCookie,
                    referrer = r.httpReferrer,
                    userAgent = r.httpUserAgent,
                    sourceKind = r.sourceKind,
                    // 夸克整季分 P 也要随直链下发，否则成员端只显示一集（对齐 iOS 修复）
                    pages = r.pages,
                    subFid = r.subFid.ifEmpty { null },
                    subName = r.subName.ifEmpty { null },
                    cover = r.cover,
                    resolution = r.quarkRes,
                    page = pageIndex,
                    quarkAvail = r.quarkAvail,
                    seasonTitle = r.seasonTitle.ifEmpty { null },
                    seasonEpisodes = r.seasonEpisodes.ifEmpty { null },
                    seasonIndex = r.seasonIndex
                )
                if (iAmPublisher) PlayBridge.lastPublishedLink = dl
                // 房主主动换源/换画质：先广播直链给成员缓存
                if (republishQuark || (fileChanged && !suppressReport && iAmPublisher)) {
                    PlayBridge.syncSendDirectLink?.invoke(dl)
                }
            }
            if (fileChanged) {
                // 换 P / 换源：登记切源时刻并清跨片源残留（成员同步按钮/起播位置只认新片源房主进度）
                PlayBridge.markSourceSwitch()
                // 新片源：内核重建机会重置（每部片源最多硬重建一次）
                mpvCoreRebuiltOnce = false
                // 房主：回广播 Set.file 让服务端用户表收敛到房主片源（换源不被旧片源否决）。
                // 成员：绝不广播 Set.file/直链（无权改房间片源），只本地 adoptFile 收敛自己的 fileIdentity。
                if (iAmPublisher) {
                    PlayBridge.syncSetFile?.invoke(fileId, r.durationSec.toDouble())
                } else {
                    PlayBridge.syncAdoptFile?.invoke(fileId, r.durationSec.toDouble())
                }
            }
        }
        val initialLoad = !entered
        entered = true
        if (isSyncOn() && !suppressReport && !initialLoad) reportLocal(startMs > 0L)
    }

    private fun updateInfoUi(r: BiliParser.Result) {
        val part = r.pages.getOrNull(pageIndex - 1)?.part.orEmpty()
        tvTitle.text = r.title
        val mode = if (r.isDash && !r.videoUrl.isNullOrEmpty()) "DASH 音视频" else "MP4 直链"
        val syncTag = if (room.isEmpty()) "" else " · 房间 $room"
        val dmCount = when {
            danmakuTotal > 0 -> " · 弹幕 $danmakuTotal 条"
            danmakuTotal == 0 -> " · 弹幕 0 条"
            else -> " · 弹幕加载中"
        }
        if (r.isQuark) {
            val resLabel = if (r.quarkRes.isEmpty()) "会员直链" else QuarkParser.resolutionLabel(r.quarkRes)
            val pgTag = if (r.pages.size > 1) {
                "P$pageIndex/${r.pages.size}" + (if (part.isNotEmpty()) " · $part" else "") + " · "
            } else ""
            tvSub.text = "${pgTag}夸克网盘 · 会员直链 · $resLabel$syncTag"
            tvQuality.text = if (r.quarkRes.isEmpty()) "夸克" else resLabel
            if (::tvParts.isInitialized) {
                tvParts.text = "P$pageIndex/${r.pages.size}"
                tvParts.visibility = if (r.pages.size > 1) View.VISIBLE else View.GONE
            }
        } else {
            val epTag = if (r.seasonEpisodes.isNotEmpty()) "第${r.seasonIndex}/${r.seasonEpisodes.size}集"
            else "P$pageIndex/${r.pages.size}"
            tvSub.text = epTag + (if (part.isNotEmpty()) " · $part" else "") +
                " · ${BiliParser.Quality.name(r.quality)} · $mode$dmCount$syncTag"
            tvQuality.text = BiliParser.Quality.name(r.quality)
            if (::tvParts.isInitialized) {
                val multi = r.pages.size > 1
                tvParts.text = "P$pageIndex/${r.pages.size}"
                tvParts.visibility = if (multi) View.VISIBLE else View.GONE
            }
        }
        btnDanmaku.alpha = if (danmakuOn) 1f else 0.35f
        btnResync.alpha = if (room.isNotEmpty() && isSyncOn()) 1f else 0.35f
        btnSpeed.text = "${PlayerUi.speedText(userSpeed)}x"
        btnSpeed.setTextColor(if (Math.abs(userSpeed - 1f) < 0.01f) Color.WHITE else AppUi.PRIMARY)
        if (::btnSubtitle.isInitialized) {
            btnSubtitle.text = if (subtitleLan.isEmpty()) "字幕" else "字幕·开"
            btnSubtitle.setTextColor(if (subtitleLan.isEmpty()) Color.WHITE else AppUi.PRIMARY)
        }
    }

    // ==================== 控制逻辑 ====================
    private fun togglePlayPause() {
        if (!fileLoaded) return
        val wasPreview = previewPaused
        if (!pauseFlag) {
            setPaused(true)
            pausedByUser = true
        } else {
            previewPaused = false
            previewUserSeeked = false
            if (eofReached) mpvSeek(0)
            setPaused(false)
            pausedByUser = false
        }
        lastLocalActionAt = System.currentTimeMillis()
        // 预览暂停后用户首次点播放：以当前位置接管房间进度（doSeek=true），之后正常跟随
        reportLocal(wasPreview)
        if (wasPreview && !pauseFlag) toast("开始播放（已对齐房间进度）")
        updatePlayIcon()
        updatePipActions()
        showControls(autoHide = !pauseFlag)
    }

    /** 成员（房间内非房主）：进度拖动/±10s 权限禁用，进度条只跟随房主（与 iOS memberReadOnly 同款） */
    private fun isMemberReadOnly(): Boolean {
        return isSyncOn() && PlayBridge.roomOwner.isNotEmpty() && PlayBridge.roomOwner != myName
    }

    private fun seekBy(deltaMs: Long) {
        cancelAutoNext()
        if (isMemberReadOnly()) {
            toast("进度跟随房主，成员不能拖动")
            return
        }
        val target = (posMs + deltaMs).coerceIn(0L, effectiveDurationMs())
        if (previewPaused) previewUserSeeked = true
        mpvSeek(target)
        danmakuView.setPosition(target)
        lastLocalActionAt = System.currentTimeMillis()
        reportLocal(true)
        showControls(autoHide = !pauseFlag)
    }

    /**
     * 手动进度同步：把本机播放进度直接对齐到房间当前进度。
     * 房间进度取最近一次收到的房间全局状态（PlayBridge.expectedRoomPosMs），
     * 会在播放中按经过的时间自动外推，因此点一下即可回到房间正在播的位置。
     */
    private fun syncProgressToRoom() {
        if (room.isEmpty() || !isSyncOn()) {
            toast("当前未参与房间同步（独立播放）")
            return
        }
        if (waitingForSource || !fileLoaded) {
            toast("片源还没加载好，稍后再试")
            return
        }
        val targetMs = PlayBridge.expectedRoomPosMs()
        if (targetMs <= 0L) {
            toast("房间还没有进度可对齐（房主还没开始播放）")
            return
        }
        val clamped = targetMs.coerceIn(0L, effectiveDurationMs())
        mpvSeek(clamped)
        danmakuView.setPosition(clamped)
        lastLocalActionAt = System.currentTimeMillis()
        chaseRateApplied = 0f
        chaseFailCount = 0
        chaseMutedUntil = 0L
        lastCatchUpJumpAt = 0L
        stableUntil = System.currentTimeMillis() + 800L
        setSpeed(userSpeed)
        firstGlobalApplied = true
        fileLog("manual resync to room pos=${clamped / 1000.0} local=${posMs / 1000.0}")
        reportLocal(false)
        toast("已对齐房间进度 ${fmt(clamped)}")
        showControls(autoHide = !pauseFlag)
    }

    private fun cycleSpeed() {
        val steps = SPEED_STEPS.split(",").map { it.toFloat() }
        val idx = steps.indexOfFirst { it > userSpeed + 0.01f }
        userSpeed = if (idx < 0) steps[0] else steps[idx]
        chaseRateApplied = 0f
        setSpeed(userSpeed)
        res?.let { updateInfoUi(it) }
        // 同步到房间：其他成员跟着切同一倍速（新成员加入时也会由房内成员补发一次）
        val sent = if (room.isNotEmpty()) {
            PlayBridge.syncSendSpeed?.invoke(userSpeed)
            true
        } else false
        toast("倍速 ${PlayerUi.speedText(userSpeed)}x" + if (sent) "（已同步房间）" else "")
        showControls(autoHide = !pauseFlag)
    }

    /** 房间其他成员切换了倍速：跟随设置 */
    private fun applyRemoteSpeed(sp: Float) {
        if (sp < 0.25f || sp > 4.0f) return
        if (Math.abs(sp - userSpeed) < 0.01f) return
        userSpeed = sp
        setSpeed(userSpeed)
        res?.let { updateInfoUi(it) }
        toast("房间倍速：${PlayerUi.speedText(userSpeed)}x")
    }

    private fun toggleDanmaku() {
        danmakuOn = !danmakuOn
        if (danmakuOn) {
            danmakuView.visibility = View.VISIBLE
        } else {
            // 关闭时一并清空已装载的弹幕，避免残留/切到无弹幕视频时旧弹幕继续飘
            danmakuView.clearItems()
            danmakuView.visibility = View.GONE
        }
        res?.let { updateInfoUi(it) }
        toast(if (danmakuOn) "弹幕已开启（范围 ${coverageLabel(danmakuCoverage)}）" else "弹幕已关闭")
        showControls(autoHide = !pauseFlag)
    }

    // ==================== 顶部右侧分P选集：右侧半透明悬浮框 ====================

    private fun togglePartsPanel() {
        if (partsOverlay != null) {
            hidePartsPanel()
        } else {
            showPartsPanel()
        }
    }

    private fun hidePartsPanel() {
        val v = partsOverlay ?: return
        partsOverlay = null
        try { (v.parent as? ViewGroup)?.removeView(v) } catch (_: Exception) {}
    }

    /** 右侧半透明悬浮框：可上下滑动查看全部分 P / 视频合集，当前集高亮，点击切换 */
    private fun showPartsPanel() {
        val r = res ?: return
        // 优先分P；仅单P且有 ugc_season 合集时展示合集选集
        val useSeason = r.pages.size <= 1 && r.seasonEpisodes.isNotEmpty()
        if (r.pages.size <= 1 && !useSeason) return
        hidePartsPanel()
        val dm = resources.displayMetrics
        val panelW = minOf(dp(290), dm.widthPixels - dp(64))
        val panelH = minOf(dp(440), dm.heightPixels - insetTopPx - dp(88))

        val overlay = FrameLayout(this)
        // 半透明遮罩：点空白关闭（不退出播放器）
        overlay.addView(View(this).apply {
            setBackgroundColor(0x59000000)
            isClickable = true
            setOnClickListener { hidePartsPanel() }
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 深色半透明底（约 76% 不透明）+ 细描边，可透出下方画面
            background = android.graphics.drawable.GradientDrawable().apply { setColor(AppUi.SHEET_BG); cornerRadius = dp(30).toFloat() }
            clipToOutline = true
            // 去掉面板投影（elevation）：浅色主题下投影发灰发脏，且与扁平 Clean 风格不一致
            elevation = 0f
            isClickable = true
        }

        // 标题行
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
        }
        val headText = if (useSeason) {
            val prefix = if (r.seasonTitle.isNotEmpty()) "${r.seasonTitle} " else "合集 "
            "$prefix${r.seasonIndex}/${r.seasonEpisodes.size}"
        } else "选集 $pageIndex/${r.pages.size}"
        head.addView(Ios.tv(this, headText, Ios.Type.BODY, Ios.LABEL, 2),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ios.tv(this, "关闭", Ios.Type.SUB, AppUi.TEXT2, 1).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            foreground = AppUi.rippleBorderless()
            setOnClickListener { hidePartsPanel() }
        })
        panel.addView(head)
        panel.addView(Ios.hairline(this@PlayerActivity))

        // 可上下滑动的分P列表：Clean UI 分组列表——整块卡片 + 发丝分隔线，
        // 去掉每行圆角灰块（浅色下像阴影/脏块），当前 P 仅用文字强调色凸显
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (useSeason) {
            r.seasonEpisodes.forEachIndexed { idx, ep ->
                if (idx > 0) list.addView(Ios.hairline(this@PlayerActivity, 52))
                val on = ep.bvid == r.bvid
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(Ios.Grid.ROW_H)
                    setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
                    isClickable = true
                    AppUi.pressable(this, 0)
                    setOnClickListener {
                        hidePartsPanel()
                        if (!on) switchSeasonEpisode(ep.index)
                    }
                }
                row.addView(Ios.tv(this, "${ep.index}", Ios.Type.CAPTION, if (on) AppUi.ACCENT else AppUi.TEXT2, 1).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.WRAP_CONTENT)
                })
                row.addView(Ios.tv(this, ep.title.ifBlank { ep.part.ifBlank { "第 ${ep.index} 集" } }, Ios.Type.BODY, AppUi.TEXT1).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(12)
                    }
                })
                if (ep.duration > 0) {
                    row.addView(Ios.tv(this, fmtHistDur(ep.duration), Ios.Type.CAPTION, AppUi.TEXT3).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                }
                if (on) {
                    row.addView(Ios.tv(this, "播放中", Ios.Type.CAPTION, Ios.BLUE, 1).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                }
                list.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }
        } else {
            r.pages.forEachIndexed { idx, p ->
                if (idx > 0) list.addView(Ios.hairline(this@PlayerActivity, 52))
                val on = p.page == pageIndex
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(Ios.Grid.ROW_H)
                    setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
                    isClickable = true
                    AppUi.pressable(this, 0)
                    setOnClickListener {
                        hidePartsPanel()
                        if (!on) switchPage(p.page)
                    }
                }
                row.addView(Ios.tv(this, "P${p.page}", Ios.Type.CAPTION, if (on) AppUi.ACCENT else AppUi.TEXT2, 1).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.WRAP_CONTENT)
                })
                row.addView(Ios.tv(this, p.part.ifBlank { "第 ${p.page} P" }, Ios.Type.BODY, AppUi.TEXT1).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(12)
                    }
                })
                if (p.duration > 0) {
                    row.addView(Ios.tv(this, fmtHistDur(p.duration), Ios.Type.CAPTION, AppUi.TEXT3).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                }
                if (on) {
                    row.addView(Ios.tv(this, "播放中", Ios.Type.CAPTION, Ios.BLUE, 1).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                }
                list.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }
        }
        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.addView(list, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        // 打开时滚动到当前集附近
        scroll.post {
            val cur = if (useSeason) r.seasonIndex else pageIndex
            val idx = (cur - 1).coerceIn(0, maxOf(0, list.childCount - 1))
            val target = list.getChildAt(idx)
            if (target != null) scroll.scrollTo(0, maxOf(0, target.top - dp(60)))
        }
        panel.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(10); bottomMargin = dp(2) }
            background = AppUi.rounded(this@PlayerActivity, AppUi.SURFACE3, 2)
        })
        panel.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        overlay.addView(panel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, panelH
        ).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(14)
        })
        overlay.isClickable = true
        partsOverlay = overlay
        root.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
    }

    // ==================== 字幕（B 站 CC/AI + 夸克外挂 + 内嵌字幕） ====================

    private fun setMpvSid(value: String) {
        try { MPVLib.setPropertyString("sid", value) } catch (_: Exception) {}
    }

    /** 调整字幕字号并持久化：本地叠加实时生效；mpv 内嵌字幕用 sub-scale 倍率实时生效（16sp=1.0） */
    private fun setSubtitleFontSize(sp: Float) {
        val v = sp.coerceIn(12f, 32f)
        subtitleFontSize = v
        uiPrefs?.edit()?.putFloat("subtitle_font_size", v)?.apply()
        MpvView.subtitleScale = (v / 16f).toDouble()
        if (::tvSubtitle.isInitialized) tvSubtitle.textSize = v
        try { MPVLib.setPropertyDouble("sub-scale", MpvView.subtitleScale) } catch (_: Exception) {}
    }

    /** 片源/分P 变化：重建可用字幕轨（B 站 CC/AI + 夸克同目录外挂 + 视频内嵌） */
    private fun loadSubtitlesFor(r: BiliParser.Result) {
        val key = "${r.bvid}|${r.cid}|${r.sourceKind}|${r.subFid}"
        if (key == subtitleKey) return
        subtitleKey = key
        subtitleTracks = emptyList()
        subtitleCues = emptyList()
        extSubFid = ""
        extSubName = ""
        extSubCues = emptyList()
        embeddedSubs = emptyList()
        subtitleLan = ""
        if (::tvSubtitle.isInitialized) tvSubtitle.visibility = View.GONE
        setMpvSid("no")
        if (r.isQuark) {
            if (r.subFid.isNotBlank()) {
                extSubFid = r.subFid
                extSubName = r.subName.ifBlank { "外挂字幕" }
                subtitleLan = "ext"
                fileLog("subtitle matched ext fid=${r.subFid} name=${r.subName}")
                loadExtSubtitleCues()
            }
            res?.let { updateInfoUi(it) }
            return
        }
        if (r.bvid.isBlank() || r.cid <= 0L) return
        subtitleLoading = true
        val cookie = BiliLogin.getCookie(this)
        uiScope.launch {
            val tracks = withContext(Dispatchers.IO) { BiliParser.fetchSubtitles(r.bvid, r.cid, cookie) }
            subtitleLoading = false
            if (subtitleKey != key) return@launch
            subtitleTracks = tracks
            val want = uiPrefs?.getString("subtitle_lan", "").orEmpty()
            if (want.isNotEmpty()) {
                val hit = tracks.firstOrNull { it.lan == want }
                if (hit != null) {
                    subtitleLan = want
                    loadSubtitleCues(hit)
                } else {
                    subtitleLan = ""
                    uiPrefs?.edit()?.putString("subtitle_lan", "")?.apply()
                    subtitleCues = emptyList()
                }
            }
            res?.let { updateInfoUi(it) }
        }
    }

    /** 下载并解析夸克同目录匹配到的外挂字幕（SRT/ASS/VTT），渲染走本地叠加层 */
    private fun loadExtSubtitleCues() {
        val fid = extSubFid
        if (fid.isBlank()) return
        val cacheKey = "ext:$fid"
        val cached = subtitleCueCache[cacheKey]
        if (cached != null) {
            extSubCues = cached
            updateSubtitleUi()
            res?.let { updateInfoUi(it) }
            return
        }
        subtitleLoading = true
        val cookie = res?.httpCookie?.takeIf { it.isNotBlank() } ?: LocalStore.quarkCookie(this)
        uiScope.launch {
            val cues = withContext(Dispatchers.IO) {
                try {
                    val text = QuarkParser.fetchSubtitleText(cookie, fid)
                    SubtitleParser.parse(text, extSubName)
                } catch (e: Exception) {
                    fileLog("ext subtitle load failed fid=$fid err=${e.message}")
                    emptyList()
                }
            }
            subtitleLoading = false
            if (extSubFid != fid) return@launch
            subtitleCueCache[cacheKey] = cues
            extSubCues = cues
            if (cues.isEmpty()) {
                if (subtitleLan == "ext") {
                    subtitleLan = ""
                    toast("外挂字幕加载失败或为空")
                }
            } else {
                fileLog("ext subtitle loaded fid=$fid cues=${cues.size}")
            }
            updateSubtitleUi()
            res?.let { updateInfoUi(it) }
        }
    }

    private fun loadSubtitleCues(t: BiliParser.SubtitleTrack) {
        val cached = subtitleCueCache[t.url]
        if (cached != null) {
            subtitleCues = cached
            updateSubtitleUi()
            res?.let { updateInfoUi(it) }
            return
        }
        subtitleLoading = true
        uiScope.launch {
            val cues = withContext(Dispatchers.IO) { BiliParser.fetchSubtitleCues(t.url) }
            subtitleLoading = false
            subtitleCueCache[t.url] = cues
            if (subtitleLan == t.lan) {
                subtitleCues = cues
                updateSubtitleUi()
                res?.let { updateInfoUi(it) }
            }
        }
    }

    /** 内嵌轨语言优先级：简体中文 > 其他中文 > 繁体 > 英文 > 日文 > 其他 */
    private fun subLangRank(label: String): Int {
        val l = label.lowercase()
        return when {
            l.contains("chs") || l.contains("simplified") || l.contains("zh-cn") || l.contains("zh_cn") ||
                l.contains("简体") || (l.contains("sc") && (l.contains("chinese") || l.contains("zh"))) -> 0
            l.contains("cht") || l.contains("traditional") || l.contains("zh-tw") || l.contains("繁体") -> 10
            l.contains("chi") || l.contains("chinese") || l.contains("中文") || l.contains("zh") -> 5
            l.contains("eng") || l.contains("english") || l.contains("英文") -> 20
            l.contains("jpn") || l.contains("japanese") || l.contains("日文") || l.contains("日语") -> 30
            else -> 40
        }
    }

    /** ISO-639 语言代码 -> 中文名（mpv 的 mov_text 内嵌轨通常只有 lang/codec，没有 title） */
    private fun subLangName(code: String): String = when (code.lowercase().trim()) {
        "chi", "zho", "zh", "chs", "cht" -> "中文"
        "eng", "en" -> "英文"
        "jpn", "ja" -> "日文"
        "kor", "ko" -> "韩文"
        "und", "" -> "未知语言"
        else -> code
    }

    /** 读取 mpv 当前文件的内嵌字幕轨（track-list/n/... 标量属性展开），供字幕面板选择 */
    private fun refreshEmbeddedSubs() {
        val list = ArrayList<EmbeddedSub>()
        try {
            val n = MPVLib.getPropertyInt("track-list/count") ?: 0
            for (i in 0 until n) {
                val type = MPVLib.getPropertyString("track-list/$i/type") ?: continue
                if (type != "sub") continue
                val ext = MPVLib.getPropertyBoolean("track-list/$i/external") ?: false
                if (ext) continue
                val id = MPVLib.getPropertyInt("track-list/$i/id") ?: continue
                val title = MPVLib.getPropertyString("track-list/$i/title").orEmpty()
                val lang = MPVLib.getPropertyString("track-list/$i/lang").orEmpty()
                val codec = MPVLib.getPropertyString("track-list/$i/codec").orEmpty()
                // 优先用轨道自带标题（能区分 SweetSub chs / Disney+ jpn 等）；
                // 没有标题时把 lang 代码翻成中文名，避免一堆看不懂的 chi · mov_text
                val label = when {
                    title.isNotBlank() -> title
                    lang.isNotBlank() -> subLangName(lang)
                    else -> "字幕 $id"
                }
                list.add(EmbeddedSub(id, label))
            }
        } catch (_: Exception) {
        }
        // 同语言多条轨道加序号区分（如 中文 1 / 中文 2 / 中文 3），便于逐条试选简繁
        val countByLabel = HashMap<String, Int>()
        val seenByLabel = HashMap<String, Int>()
        for (s in list) countByLabel[s.label] = (countByLabel[s.label] ?: 0) + 1
        val labeled = list.map { s ->
            val total = countByLabel[s.label] ?: 1
            val display = if (total > 1) {
                val idx = (seenByLabel[s.label] ?: 0) + 1
                seenByLabel[s.label] = idx
                "${s.label} $idx"
            } else s.label
            EmbeddedSub(s.id, display)
        }.sortedBy { subLangRank(it.label) }
        embeddedSubs = labeled
        fileLog("embedded subtitles count=${labeled.size} " + labeled.joinToString { "${it.id}:${it.label}" })
        // 没有 B 站字幕、没有网盘外挂字幕、且用户未选字幕时，自动启用第一条简体中文内嵌轨，
        // 避免默认落在繁体/日文/英文轨上（表现为一堆看不懂的字幕或乱码）
        if (subtitleLan.isEmpty() && subtitleTracks.isEmpty() && extSubFid.isEmpty() &&
            labeled.isNotEmpty() && subLangRank(labeled[0].label) == 0) {
            selectSubtitle("emb:${labeled[0].id}")
            return
        }
        if (subtitleLan.startsWith("emb:")) {
            val id = subtitleLan.removePrefix("emb:").toIntOrNull()
            if (id == null || labeled.none { it.id == id }) {
                subtitleLan = ""
                setMpvSid("no")
            }
        }
        updateSubtitleUi()
        res?.let { updateInfoUi(it) }
    }

    private fun currentSubEntries(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        subtitleTracks.forEach {
            val doc = if (it.lanDoc.isNotBlank()) it.lanDoc else it.lan
            out.add(it.lan to "B站 · $doc")
        }
        if (extSubFid.isNotBlank()) {
            var nm = extSubName
            for (ext in listOf(".srt", ".ass", ".ssa", ".vtt")) {
                if (nm.lowercase().endsWith(ext)) { nm = nm.dropLast(ext.length); break }
            }
            if (nm.length > 26) nm = nm.take(26) + "…"
            out.add("ext" to "网盘外挂 · $nm")
        }
        embeddedSubs.forEach { out.add("emb:${it.id}" to "内嵌 · ${it.label}") }
        return out
    }

    private fun activeSubtitleCues(): List<BiliParser.SubtitleCue> = when {
        subtitleLan == "ext" -> extSubCues
        subtitleLan.startsWith("emb:") -> emptyList()
        else -> subtitleCues
    }

    private fun selectSubtitle(key: String) {
        val prev = subtitleLan
        val isBiliKey = key.isEmpty() || subtitleTracks.any { it.lan == key }
        // 只持久化 B 站语言偏好；网盘外挂/内嵌为片源级临时选择，不覆盖偏好
        if (isBiliKey && prev != "ext" && !prev.startsWith("emb:") && res?.isQuark != true) {
            uiPrefs?.edit()?.putString("subtitle_lan", key)?.apply()
        }
        subtitleLan = key
        when {
            key.isEmpty() -> {
                subtitleCues = emptyList()
                extSubCues = emptyList()
                if (::tvSubtitle.isInitialized) tvSubtitle.visibility = View.GONE
                setMpvSid("no")
            }
            key == "ext" -> {
                subtitleCues = emptyList()
                setMpvSid("no")
                if (extSubCues.isEmpty()) loadExtSubtitleCues() else updateSubtitleUi()
            }
            key.startsWith("emb:") -> {
                subtitleCues = emptyList()
                extSubCues = emptyList()
                if (::tvSubtitle.isInitialized) tvSubtitle.visibility = View.GONE
                val id = key.removePrefix("emb:").toIntOrNull()
                if (id != null) setMpvSid(id.toString()) else setMpvSid("no")
            }
            else -> {
                setMpvSid("no")
                extSubCues = emptyList()
                val t = subtitleTracks.firstOrNull { it.lan == key }
                if (t != null) loadSubtitleCues(t) else {
                    subtitleCues = emptyList()
                    if (::tvSubtitle.isInitialized) tvSubtitle.visibility = View.GONE
                }
            }
        }
        res?.let { updateInfoUi(it) }
        val label = currentSubEntries().firstOrNull { it.first == key }?.second ?: key
        toast(if (key.isEmpty()) "字幕已关闭" else "字幕：$label")
    }

    /** 底部「字幕」按钮：字幕轨选择（关闭 / B 站 CC·AI / 网盘外挂 / 内嵌字幕）+ 字号调节。
     *  全屏态走 M3 Side Sheets 右侧悬浮小窗（与弹幕控件共用同一 IosFloatPanel 单浮层栈，绝不叠加）：
     *  横屏贴右侧栏、竖屏底部 sheet，右上角圆形 X 关闭，字阶统一引用 Ios.Type / Ios.Grid。 */
    private fun showSubtitlePanel() {
        val entries = currentSubEntries()
        val p = danmakuFloatPanel()

        // 字号调节（单行紧凑布局）：字号 · A− [滑杆] A+ · 16sp，12~32sp 实时生效
        fun chip(label: String) = Ios.tv(this, label, Ios.Type.SUB, IosFloatPanel.TEXT, 2).apply {
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = GradientDrawable().apply {
                setColor(IosFloatPanel.BAR_BG)
                cornerRadius = Ios.dpf(this@PlayerActivity, IosFloatPanel.RADIUS_CTRL).toFloat()
            }
        }
        val tvLabel = Ios.tv(this, "字号", Ios.Type.BODY, IosFloatPanel.SUB, 2)
        val btnMinus = chip("A−")
        val btnPlus = chip("A+")
        val sbFont = p.cleanSeekBar().apply { max = 20 } // progress 0..20 → 12..32sp
        val tvSize = Ios.tv(this, "${subtitleFontSize.toInt()}sp", Ios.Type.SUB, IosFloatPanel.SELECTED_BG, 2).apply {
            gravity = Gravity.CENTER
        }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        val fontRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(Ios.Grid.ROW_H)
            setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
            addView(tvLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
            addView(btnMinus)
            addView(sbFont, lp.apply { leftMargin = dp(10); rightMargin = dp(10) })
            addView(btnPlus)
            addView(tvSize, LinearLayout.LayoutParams(dp(46), ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
        }

        fun refreshSize() {
            sbFont.progress = (subtitleFontSize.toInt() - 12).coerceIn(0, 20)
            tvSize.text = "${subtitleFontSize.toInt()}sp"
        }
        refreshSize()
        btnMinus.setOnClickListener { setSubtitleFontSize(subtitleFontSize - 2); refreshSize() }
        btnPlus.setOnClickListener { setSubtitleFontSize(subtitleFontSize + 2); refreshSize() }
        sbFont.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                setSubtitleFontSize((12 + progress).toFloat())
                tvSize.text = "${12 + progress}sp"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        p.showPage("字幕") {
            val fontCard = card()
            fontCard.addView(fontRow)
            body.addView(fontCard)
            if (entries.isEmpty()) {
                body.addView(Ios.tv(this@PlayerActivity,
                    "该视频暂无字幕（B 站 CC / 网盘外挂 / 内嵌字幕均未找到）；字号对已有字幕生效",
                    Ios.Type.CAPTION, IosFloatPanel.SUB).apply {
                    setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
                })
            } else {
                body.addView(Ios.tv(this@PlayerActivity, "字幕轨",
                    Ios.Type.CAPTION, IosFloatPanel.SUB).apply {
                    setPadding(dp(Ios.Grid.PAD_X + 4), dp(12), dp(Ios.Grid.PAD_X), dp(4))
                })
                val trackCard = card()
                val labels = ArrayList<String>().apply { add("关闭"); entries.forEach { add(it.second) } }
                val curIdx = if (subtitleLan.isEmpty()) 0 else (entries.indexOfFirst { it.first == subtitleLan } + 1).coerceAtLeast(0)
                labels.forEachIndexed { i, label ->
                    val trailing = if (i == curIdx)
                        Ios.tv(this@PlayerActivity, "✓", Ios.Type.BODY, IosFloatPanel.SELECTED_BG, 2)
                    else null
                    val row = row(label, trailing = trailing) {
                        p.dismiss()
                        if (i == 0) selectSubtitle("") else entries.getOrNull(i - 1)?.let { selectSubtitle(it.first) }
                    }
                    addRow(trackCard, row)
                }
                body.addView(trackCard)
            }
        }
    }

    /** 按当前播放进度二分查找字幕文本并刷新叠加层 */
    private fun updateSubtitleUi() {
        if (!::tvSubtitle.isInitialized) return
        val cues = activeSubtitleCues()
        if (subtitleLan.isEmpty() || cues.isEmpty()) {
            if (tvSubtitle.visibility != View.GONE) tvSubtitle.visibility = View.GONE
            return
        }
        val baseMs = if (seekingByUser) (seekBar.progress / 1000.0 * effectiveDurationMs()).toLong() else posMs
        val sec = baseMs / 1000.0
        var lo = 0
        var hi = cues.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (cues[mid].from <= sec) { idx = mid; lo = mid + 1 } else hi = mid - 1
        }
        var text = ""
        if (idx >= 0) {
            val lines = ArrayList<String>()
            var i = idx
            while (i >= 0 && i >= idx - 4) {
                val c = cues[i]
                if (c.from <= sec && sec <= c.to && c.content.isNotBlank()) {
                    if (!lines.contains(c.content)) lines.add(0, c.content)
                }
                if (c.from < sec - 3.0) break
                i--
            }
            text = lines.joinToString("\n")
        }
        if (text.isEmpty()) {
            if (tvSubtitle.visibility != View.GONE) tvSubtitle.visibility = View.GONE
        } else {
            if (tvSubtitle.text.toString() != text) tvSubtitle.text = text
            if (tvSubtitle.visibility != View.VISIBLE) tvSubtitle.visibility = View.VISIBLE
        }
    }

    /** 换源/切P仅房主可用：必须明确本机就是房主（roomOwner == myName）才放行。
     *  房主身份未确立（roomOwner 为空，例如成员刚进房 OWNER 广播未到）一律按成员处理，
     *  绝不因为「房主未知」就默认人人可换源。 */
    private fun guardOwnerSwitch(): Boolean {
        if (room.isEmpty()) return true
        if (myName.isNotEmpty() && PlayBridge.roomOwner == myName) return true
        toast(if (PlayBridge.roomOwner.isEmpty()) "只有房主可以更换视频/切换分P（正在确认房主身份）" else "只有房主可以更换视频/切换分P")
        return false
    }

    private fun switchPage(target: Int) {
        cancelAutoNext()
        val r = res ?: return
        if (r.isQuark) {
            fileLog("switchPage(quark) target=$target cur=$pageIndex pages=${r.pages.size} loading=$loading " +
                "owner=${PlayBridge.roomOwner} my=$myName room=$room")
        }
        if (!guardOwnerSwitch()) return
        // 夸克整季分 P：目标 P → 该集 fid → 取链 → 本地起播 + 同步 downlink（走现成换源管道，协议零新增）
        if (r.isQuark) {
            if (loading) {
                toast("上一次切换还在取直链，稍等…")
                return
            }
            val series = LocalStore.quarkSeries(this@PlayerActivity, r.sourceFid)
            if (series == null || series.parts.size < 2) {
                fileLog("switchQuarkPart no series for fid=${r.sourceFid}")
                toast("分集映射已失效，请重新在夸克选择该目录")
                return
            }
            if (target < 1 || target > series.parts.size) {
                toast(if (target < 1) "已经是第一 P" else "已经是最后一 P")
                return
            }
            val part = series.parts[target - 1]
            if (part.fid == r.sourceFid) {
                toast("当前已是 ${part.name}")
                return
            }
            val ck = r.httpCookie.ifEmpty { LocalStore.quarkCookie(this@PlayerActivity) }
            if (ck.isEmpty()) {
                toast("夸克 Cookie 为空，无法切换分 P")
                return
            }
            // 沿用当前画质档位（如 4K），没有则默认最高 4K
            val prefer = r.quarkRes.ifEmpty { "4k" }
            setLoading(true)
            toast("正在切换到 ${part.name}…")
            uiScope.launch {
                try {
                    val link = withContext(Dispatchers.IO) { QuarkParser.getDownloadUrl(ck, part.fid, prefer) }
                    val pages = series.parts.mapIndexed { i, p -> BiliParser.Page(i.toLong() + 1, i + 1, p.name, 0) }
                    val nr = BiliParser.Result(
                        bvid = "quark|${part.fid}", cid = 0L, title = series.dirName,
                        pages = pages,
                        playUrl = link.url, videoUrl = null, audioUrl = null, isDash = false,
                        quality = 0, acceptQuality = listOf(0), durationSec = link.durationSec,
                        sourceKind = "quark", sourceFid = part.fid,
                        httpCookie = link.cookie.ifEmpty { ck }, httpReferrer = QuarkParser.REFERER, httpUserAgent = QuarkParser.UA,
                        subFid = part.subFid, subName = part.subName,
                        quarkRes = link.resolution, quarkAvail = link.available
                    )
                    setLoading(false)
                    res = nr
                    bvid = nr.bvid
                    pageIndex = target
                    PlayBridge.result = nr
                    PlayBridge.page = target
                    firstGlobalApplied = false
                    syncSyncedOnce = false
                    suppressReport = false
                    clearCommentOverlay()
                    fileLog("switchQuarkPart P$target ${part.name} fid=${part.fid} ${link.resolution} avail=${link.available} pages=${pages.size}")
                    applyResult(nr, autoPlay = true, startPosMs = 0L)
                    if (isSyncOn()) reportLocal(true)
                } catch (e: Exception) {
                    setLoading(false)
                    fileLog("switchQuarkPart P$target failed: ${e.message}")
                    toast("切换到 ${part.name} 失败：${e.message}")
                }
            }
            return
        }
        if (target < 1 || target > r.pages.size) {
            toast(if (target < 1) "已经是第一 P" else "已经是最后一 P")
            return
        }
        if (target == pageIndex && !loading) return
        if (loading) return
        val page = r.pages[target - 1]
        val pages = r.pages
        val title = r.title
        val cover = r.cover
        val owner = r.owner
        val bvid0 = r.bvid
        val cookie = BiliLogin.getCookie(this)
        val maxQn = BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this), BiliLogin.isVip(this))
        val wantQn = minOf(currentQn, maxQn)
        val gen = loadGen
        pendingSwitchPage = target
        setLoading(true)
        toast("正在切换到 P$target…")
        uiScope.launch {
            try {
                // 优先用已有 pages 元数据只请求 playurl；失败再退回完整 parse 一次
                val nr = withContext(Dispatchers.IO) {
                    try {
                        BiliParser.parsePage(bvid0, page, pages, title, wantQn, cookie, maxQn, cover, owner)
                    } catch (e: Exception) {
                        BiliParser.parse(bvid0, target, wantQn, cookie, maxQn)
                    }
                }
                setLoading(false)
                pendingSwitchPage = 0
                // 看门狗/其他换源可能已抢先推进 loadGen，丢弃迟到的旧切 P 回包，避免覆盖当前片源
                if (gen != loadGen || finishing) {
                    fileLog("switchPage P$target stale drop gen=$gen cur=$loadGen")
                    return@launch
                }
                pageIndex = target.coerceIn(1, nr.pages.size)
                res = nr
                bvid = nr.bvid
                PlayBridge.result = nr
                PlayBridge.page = pageIndex
                applyResult(nr, autoPlay = true, startPosMs = 0L)
            } catch (e: Exception) {
                setLoading(false)
                pendingSwitchPage = 0
                fileLog("switchPage P$target failed: ${e.javaClass.simpleName}: ${e.message}")
                if (gen == loadGen && !finishing) toast("切换 P$target 失败：${e.message ?: "解析失败"}，请重试")
            }
        }
    }

    /** 切换视频合集（ugc_season）某一集：每集是独立 BV 号，须完整 parse，随换源链路同步房间 */
    private fun switchSeasonEpisode(target: Int) {
        cancelAutoNext()
        val r = res ?: return
        val ep = r.seasonEpisodes.getOrNull(target - 1) ?: return
        if (loading) return
        val cookie = BiliLogin.getCookie(this)
        val maxQn = BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this), BiliLogin.isVip(this))
        val wantQn = minOf(currentQn, maxQn)
        val gen = loadGen
        setLoading(true)
        toast("正在切换到第 ${ep.index} 集…")
        uiScope.launch {
            try {
                val nr = withContext(Dispatchers.IO) {
                    BiliParser.parse(ep.bvid, 1, wantQn, cookie, maxQn)
                }
                setLoading(false)
                if (gen != loadGen || finishing) {
                    fileLog("switchSeasonEpisode idx=$target stale drop gen=$gen cur=$loadGen")
                    return@launch
                }
                res = nr
                bvid = nr.bvid
                pageIndex = 1
                PlayBridge.result = nr
                PlayBridge.page = pageIndex
                applyResult(nr, autoPlay = true, startPosMs = 0L)
            } catch (e: Exception) {
                setLoading(false)
                fileLog("switchSeasonEpisode idx=$target bvid=${ep.bvid} failed: ${e.javaClass.simpleName}: ${e.message}")
                if (gen == loadGen && !finishing) toast("切换第 ${ep.index} 集失败：${e.message ?: "解析失败"}，请重试")
            }
        }
    }

    private fun isQuarkOwnerOrSolo(): Boolean =
        room.isEmpty() || (myName.isNotEmpty() && PlayBridge.roomOwner == myName)

    /** 夸克片源画质面板：列出该文件已就绪的会员转码档（4K/2K/1080P/720P/480P/360P）+ 原文件兜底 */
    private fun showQuarkQualityPicker() {
        val r = res ?: return
        val avail = (if (r.quarkAvail.isNotEmpty()) r.quarkAvail else listOf("4k", "2k", "super", "high", "normal", "low", "raw"))
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
            .sortedBy { QuarkParser.resolutionRank(it) }
            .let { list -> if (list.contains("raw")) list else list + "raw" }
        val opts = avail.map { key ->
            key to (if (key == "raw") "原文件（源码流）" else QuarkParser.resolutionLabel(key))
        }
        val curKey = r.quarkRes.lowercase()
        val curIdx = opts.indexOfFirst { it.first == curKey }.coerceAtLeast(0)
        val canPick = isQuarkOwnerOrSolo()
        IosPicker.show(
            this, "夸克画质", opts.map { it.second }, curIdx,
            footer = "夸克会员转码流：4K / 2K / 1080P / 720P / 480P / 360P；「原文件」为源码流。" +
                if (canPick) "" else "\n当前为成员端，夸克画质由房主统一控制。"
        ) { which ->
            val pick = opts[which].first
            if (!canPick) {
                toast("只有房主可以切换夸克画质")
            } else if (pick != curKey) {
                switchQuarkQuality(pick)
            }
        }
    }

    /** 夸克同集换画质：用 prefer 重新取链（会下发新的 Video-Auth，必须同步更新 Cookie） */
    private fun switchQuarkQuality(prefer: String) {
        val r = res ?: return
        if (!r.isQuark || r.sourceFid.isEmpty()) return
        if (!isQuarkOwnerOrSolo()) {
            toast("只有房主可以切换夸克画质")
            return
        }
        if (loading) {
            toast("上一次切换还在进行，稍等…")
            return
        }
        val ck = r.httpCookie.ifEmpty { LocalStore.quarkCookie(this) }
        if (ck.isEmpty()) {
            toast("夸克 Cookie 为空，无法切换画质")
            return
        }
        val keepPos = posMs
        val wasPlaying = !pauseFlag && !pausedByUser
        setLoading(true)
        toast("正在切换到 ${if (prefer == "raw") "原文件（源码流）" else QuarkParser.resolutionLabel(prefer)}…")
        uiScope.launch {
            try {
                val link = withContext(Dispatchers.IO) { QuarkParser.getDownloadUrl(ck, r.sourceFid, prefer) }
                val nr = r.copy(
                    playUrl = link.url,
                    httpCookie = link.cookie.ifEmpty { r.httpCookie },
                    durationSec = if (link.durationSec > 0) link.durationSec else r.durationSec,
                    quarkRes = link.resolution,
                    quarkAvail = (r.quarkAvail + link.available + "raw").distinct()
                        .sortedBy { QuarkParser.resolutionRank(it) }
                )
                                    setLoading(false)
                    res = nr
                    bvid = nr.bvid
                    PlayBridge.result = nr
                    PlayBridge.page = pageIndex
                    suppressReport = false
                fileLog("switchQuarkQuality prefer=$prefer got=${link.resolution} avail=${link.available} " +
                    "pos=$keepPos playing=$wasPlaying pages=${nr.pages.size}")
                applyResult(nr, autoPlay = wasPlaying, startPosMs = keepPos)
                if (isSyncOn()) reportLocal(keepPos > 0L)
                if (link.resolution.equals(prefer, true)) {
                    toast(if (link.resolution == "raw") "已切到原文件（源码流）"
                    else "已切到 ${QuarkParser.resolutionLabel(link.resolution)}")
                } else {
                    toast("${QuarkParser.resolutionLabel(prefer)} 暂未就绪，实际使用 ${QuarkParser.resolutionLabel(link.resolution)}")
                }
            } catch (e: Exception) {
                setLoading(false)
                fileLog("switchQuarkQuality prefer=$prefer failed: ${e.message}")
                toast("夸克画质切换失败：${e.message}")
            }
        }
    }

    private fun showQualityPicker() {
        val cur = res
        if (cur != null && cur.isQuark) {
            showQuarkQualityPicker()
            return
        }
        val logged = BiliLogin.isLoggedIn(this)
        val vip = BiliLogin.isVip(this)
        val maxQn = BiliParser.Quality.maxQn(logged, vip)
        val opts = BiliParser.Quality.options(logged, vip).filter { it.first <= maxQn }
        val curIdx = opts.indexOfFirst { it.first == currentQn }.coerceAtLeast(0)
        IosPicker.show(
            this, "画质", opts.map { it.second }, curIdx,
            footer = "未登录最高 720P；普通账号最高 1080P；大会员解锁 1080P+ / 4K。"
        ) { which ->
            val qn = opts[which].first
            if (qn != currentQn) {
                currentQn = qn
                val pos = posMs
                val playing = !pauseFlag
                loadSource(pageIndex, startPosMs = pos, autoPlay = playing || !pausedByUser)
            }
        }
    }

    private fun showMoreMenu() {
        val syncOn = isSyncOn()
        val canPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        val actions = arrayListOf<IosActionSheet.Action>()
        if (canPip) actions.add(IosActionSheet.Action("小窗播放（画中画）") { enterPipMode(auto = false) })
        actions.add(IosActionSheet.Action("重新解析当前视频") {
            recoverCount = 0
            loadSource(pageIndex, startPosMs = posMs, autoPlay = true)
        })
        actions.add(IosActionSheet.Action("解码 · ${decodeLabel(hwdecCurrent)}") {
            MPVLib.command(arrayOf("cycle-values", "hwdec", "no", "mediacodec-copy", "mediacodec-copy,no"))
            toast("解码已切换（软解最稳，硬解异常时可手动切回）")
        })
        actions.add(IosActionSheet.Action(
            if (room.isEmpty()) "同步观看 · 未加入房间"
            else if (syncOn) "同步观看 · 开" else "同步观看 · 关"
        ) {
            if (room.isEmpty()) {
                toast("当前是独立播放（未加入房间）")
            } else {
                val on = PlayBridge.syncToggle?.invoke() ?: !syncOn
                if (on) {
                    firstGlobalApplied = false
                    toast("已开启同步观看")
                } else {
                    toast("已切换为独立播放")
                }
            }
        })
        actions.add(IosActionSheet.Action(if (room.isEmpty()) "分享房间 · 先加入房间" else "分享房间链接") { showRoomInviteDialog() })
        IosActionSheet.show(this, title = res?.title ?: "播放器", actions = actions)
    }

    // ==================== 弹幕覆盖范围 ====================
    private fun decodeLabel(cur: String): String = when {
        cur.isEmpty() -> "…"
        cur == "no" -> "软解（最稳）"
        cur.contains("copy") -> "硬解·拷贝"
        else -> "硬解·直出"
    }

    private fun coverageLabel(f: Float): String = when {
        f >= 0.99f -> "全屏（100%）"
        f >= 0.45f -> "半屏（50%）"
        else -> "顶部一条（20%）"
    }

    /** 覆盖区域短标签（20% / 50% / 全屏） */
    private fun coverageShort(f: Float): String = when {
        f >= 0.99f -> "全屏"
        f >= 0.45f -> "50%"
        else -> "20%"
    }

    /**
     * 底栏弹幕按钮直接弹出的「弹幕设置」面板：
     * 覆盖区域 20% / 50% / 全屏、不遮挡底部字幕、弹幕开关、本视频弹幕总数。
     */
    /**
     * 弹幕设置 Bottom Sheet —— Material Design 3 规范重构（仅布局，业务逻辑不变）：
     *  Typography(sp)：主标题 20 Medium/OnSurface · 分组标题 14 Regular/OnSurfaceVariant ·
     *                  选项标签 16 Regular/OnSurface · 辅助说明 12 Regular/OnSurfaceVariant
     *  8dp 网格：所有左侧文字严格左对齐、距弹窗左边缘 16dp；分组标题→内容 8dp；分组间 24dp；
     *            选项行高统一 56dp（无障碍热区）
     *  控件：分段按钮/开关垂直居中、右边缘距弹窗右 16dp；滑块占满剩余宽度、左右 16dp
     *  平板(sw600dp)：maxWidthDp 限制最大宽度并水平居中，不拉伸全屏
     */
    /** 获取唯一弹幕右侧悬浮框（单实例，页内替换，绝不叠加） */
    private fun danmakuFloatPanel(): IosFloatPanel {
        if (dmPanel == null) dmPanel = IosFloatPanel.create(this)
        return dmPanel!!
    }

    /** 参考图一：弹幕入口，右侧悬浮 Clean UI 框，按内容包高并垂直居中 */
    private fun showDanmakuPanel() {
        val p = danmakuFloatPanel()
        val sw = p.cleanSwitch(danmakuOn)
        sw.onChanged = { on -> if (on != danmakuOn) toggleDanmaku() }

        val status = when {
            danmakuTotal > 0 -> danmakuMatchLabel.ifBlank { "已加载 $danmakuTotal 条弹幕" }
            danmakuMatchLabel.isNotBlank() -> danmakuMatchLabel
            danmakuTotal == 0 -> "未找到匹配，请尝试手动搜索"
            else -> "弹幕匹配中…"
        }

        p.showPage("弹幕") {
            val card = card()
            addRow(card, row("启用弹幕", titleSize = Ios.Type.TITLE, trailing = sw))
            addRow(card, row("搜索弹幕", leadingGlyph = "search", chevron = true) { showDanmakuSearchSheet() })
            addRow(card, row("显示设置", leadingGlyph = "settings", chevron = true) { showDanmakuDisplaySheet() })
            body.addView(card)
            body.addView(Ios.tv(this@PlayerActivity, status, Ios.Type.SUB, IosFloatPanel.SUB).apply {
                setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
            })
            if (danmakuMatchWarn.isNotEmpty()) {
                body.addView(Ios.tv(this@PlayerActivity, danmakuMatchWarn, Ios.Type.CAPTION, 0xFFFF9800.toInt()).apply {
                    setPadding(dp(Ios.Grid.PAD_X), 0, dp(Ios.Grid.PAD_X), dp(8))
                })
            }
        }
    }

    /** 显示设置：Clean UI 右侧悬浮框，单卡 + 发丝分隔线，紧凑有序、统一字阶 */
    private fun showDanmakuDisplaySheet() {
        val p = danmakuFloatPanel()
        var refreshing = false
        val covOpts = floatArrayOf(0.2f, 0.5f, 1.0f)
        val covSeg = p.segmented(listOf("20%", "50%", "全屏"), 160)
        val reserveSw = p.cleanSwitch(danmakuBottomReserve)
        val showSw = p.cleanSwitch(danmakuOn)
        val fontOpts = floatArrayOf(0.8f, 1.0f, 1.3f, 1.55f)
        val fontSeg = p.segmented(listOf("小", "标准", "大", "特大"), 200)
        fun spToScale(sp: Int) = (sp / 14f).coerceIn(0.65f, 2.0f)
        fun scaleToSp(s: Float) = Math.round(s * 14f).coerceIn(10, 30)
        val tvSp = Ios.tv(this, "", Ios.Type.SUB, IosFloatPanel.SUB)
        val sbFont = p.cleanSeekBar().apply { max = 20 }
        // 弹幕外观：不透明度滑杆 / 滚动速度 / 描边 / 按类型隐藏
        val tvOp = Ios.tv(this, "", Ios.Type.SUB, IosFloatPanel.SUB)
        val sbOp = p.cleanSeekBar().apply { max = 70 }
        val speedOpts = longArrayOf(11000L, 8000L, 5500L)
        val speedSeg = p.segmented(listOf("慢", "标准", "快"), 160)
        val strokeOpts = floatArrayOf(0f, 0.05f, 0.10f, 0.18f)
        val strokeSeg = p.segmented(listOf("无", "细", "标准", "粗"), 200)
        val hideScrollSw = p.cleanSwitch(danmakuHideScroll)
        val hideTopSw = p.cleanSwitch(danmakuHideTop)
        val hideBottomSw = p.cleanSwitch(danmakuHideBottom)
        val offsetSec = danmakuMatchState?.offsetSec ?: 0
        val hasMatch = danmakuMatchState != null
        val tvOff = Ios.tv(this, "${if (offsetSec > 0) "+" else ""}${offsetSec}s", Ios.Type.SUB, IosFloatPanel.SUB)
        val sbOff = p.cleanSeekBar().apply { max = 40; progress = offsetSec + 20 }

        fun sliderRow(label: String, valueTv: TextView, bar: SeekBar): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dp(Ios.Grid.ROW_H)
                setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
                val head = LinearLayout(this@PlayerActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                head.addView(Ios.tv(this@PlayerActivity, label, Ios.Type.BODY, IosFloatPanel.TEXT),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                head.addView(valueTv)
                addView(head)
                addView(bar, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) })
            }

        p.showPage("显示设置") {
            val card = card()
            addRow(card, row("弹幕范围", trailing = covSeg))
            addRow(card, row("避让底部字幕", subtitle = "弹幕不会压住底部字幕", trailing = reserveSw))
            addRow(card, row("字号", trailing = fontSeg))
            addRow(card, sliderRow("精细调节", tvSp, sbFont))
            addRow(card, sliderRow("不透明度", tvOp, sbOp))
            addRow(card, row("滚动速度", trailing = speedSeg))
            addRow(card, row("描边", trailing = strokeSeg))
            addRow(card, row("隐藏滚动弹幕", trailing = hideScrollSw))
            addRow(card, row("隐藏顶部弹幕", trailing = hideTopSw))
            addRow(card, row("隐藏底部弹幕", trailing = hideBottomSw))
            if (hasMatch) addRow(card, sliderRow("弹幕时间偏移", tvOff, sbOff))
            addRow(card, row("显示弹幕", trailing = showSw))
            body.addView(card)
        }

        fun refresh() {
            refreshing = true
            val covIdx = covOpts.indexOfFirst { Math.abs(it - danmakuCoverage) < 0.05f }
            if (covIdx >= 0) covSeg.select(covIdx, fire = false)
            val fontIdx = fontOpts.indexOfFirst { Math.abs(it - danmakuFontScale) < 0.08f }
            if (fontIdx >= 0) fontSeg.select(fontIdx, fire = false)
            val sp = scaleToSp(danmakuFontScale)
            sbFont.progress = (sp - 10).coerceIn(0, 20)
            tvSp.text = "${10 + sbFont.progress}sp"
            reserveSw.setChecked(danmakuBottomReserve)
            showSw.setChecked(danmakuOn)
            val opP = (Math.round((danmakuOpacity - 0.3f) / 0.01f)).coerceIn(0, 70)
            sbOp.progress = opP
            tvOp.text = "${opP + 30}%"
            val spIdx = speedOpts.indexOfFirst { Math.abs(it - danmakuScrollMs) < 300L }
            if (spIdx >= 0) speedSeg.select(spIdx, fire = false)
            val stIdx = strokeOpts.indexOfFirst { Math.abs(it - danmakuStroke) < 0.01f }
            if (stIdx >= 0) strokeSeg.select(stIdx, fire = false)
            hideScrollSw.setChecked(danmakuHideScroll)
            hideTopSw.setChecked(danmakuHideTop)
            hideBottomSw.setChecked(danmakuHideBottom)
            refreshing = false
        }
        covSeg.onSelect = { idx -> if (!refreshing) { setDanmakuCoverage(covOpts[idx]); refresh() } }
        fontSeg.onSelect = { idx -> if (!refreshing) { setDanmakuFontScale(fontOpts[idx]); refresh() } }
        speedSeg.onSelect = { idx -> if (!refreshing) { setDanmakuScrollMs(speedOpts[idx]); refresh() } }
        strokeSeg.onSelect = { idx -> if (!refreshing) { setDanmakuStroke(strokeOpts[idx]); refresh() } }
        hideScrollSw.onChanged = { on -> if (!refreshing && on != danmakuHideScroll) { setDanmakuHideTypes(on, danmakuHideTop, danmakuHideBottom); refresh() } }
        hideTopSw.onChanged = { on -> if (!refreshing && on != danmakuHideTop) { setDanmakuHideTypes(danmakuHideScroll, on, danmakuHideBottom); refresh() } }
        hideBottomSw.onChanged = { on -> if (!refreshing && on != danmakuHideBottom) { setDanmakuHideTypes(danmakuHideScroll, danmakuHideTop, on); refresh() } }
        sbOp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvOp.text = "${progress + 30}%"
                if (!fromUser || refreshing) return
                setDanmakuOpacity(0.3f + progress * 0.01f)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {
                if (!danmakuOn) { danmakuOn = true; danmakuView.visibility = View.VISIBLE; showSw.setChecked(true) }
            }
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        reserveSw.onChanged = { on -> if (!refreshing && on != danmakuBottomReserve) { toggleDanmakuBottomReserve(); refresh() } }
        showSw.onChanged = { on -> if (!refreshing && on != danmakuOn) { toggleDanmaku(); refresh() } }
        sbFont.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sp = 10 + progress
                tvSp.text = "${sp}sp"
                if (!fromUser || refreshing) return
                danmakuFontScale = spToScale(sp)
                danmakuView.setFontScale(danmakuFontScale)
                if (!danmakuOn) { danmakuOn = true; danmakuView.visibility = View.VISIBLE; showSw.setChecked(true) }
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {
                if (!danmakuOn) { danmakuOn = true; danmakuView.visibility = View.VISIBLE; showSw.setChecked(true) }
            }
            override fun onStopTrackingTouch(bar: SeekBar?) {
                val sp = 10 + (bar?.progress ?: 0)
                uiPrefs?.edit()?.putFloat("danmaku_font_scale", danmakuFontScale)?.apply()
                res?.let { updateInfoUi(it) }
                toast("弹幕字号：${sp}sp")
                showControls(autoHide = !pauseFlag)
            }
        })
        if (hasMatch) sbOff.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sec = progress - 20
                tvOff.text = "${if (sec > 0) "+" else ""}${sec}s"
                if (!fromUser || refreshing) return
                applyOffsetNow(sec)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                val sec = (bar?.progress ?: 20) - 20
                val st = danmakuMatchState
                val r = res
                if (st != null && r != null) {
                    val part = r.pages.getOrNull(pageIndex - 1)?.part.orEmpty()
                    LocalStore.setDanmakuMatchState(this@PlayerActivity, r.title, pageIndex, part,
                        st.copy(offsetSec = sec))
                }
                toast("弹幕时间偏移：${if (sec > 0) "+" else ""}${sec}s")
                showControls(autoHide = !pauseFlag)
            }
        })
        refresh()
    }

    /** 修改时间偏移：用已缓存的原始弹幕立即重算时间轴，不重新联网 */
    private fun applyOffsetNow(sec: Int) {
        val st = danmakuMatchState ?: return
        danmakuMatchState = st.copy(offsetSec = sec)
        danmakuView.timeOffsetMs = sec * 1000L
        danmakuView.reprocess()
        danmakuView.setPosition(posMs)
    }

    /**
     * 搜索弹幕（参考图二）：搜索框、弹幕源标签 pills、作品结果卡片。
     * 与弹幕入口/显示设置共用同一个右侧悬浮框，点进下一级旧页立即退出。
     */
    private fun showDanmakuSearchSheet(initialKeyword: String = "") {
        val p = danmakuFloatPanel()
        val r = res
        val suggested = initialKeyword.ifBlank {
            val t = r?.title.orEmpty().trim()
            val cleaned = DanmakuMatch.cleanKeyword(t)
            if (cleaned.length >= 2) cleaned
            else DanmakuMatch.cleanKeyword(r?.pages?.getOrNull(pageIndex - 1)?.part.orEmpty())
        }
        // 文件名 S01E01 的 E 集号（供选集页自动定位）
        val targetEp = DanmakuMatch.extractEpisodeNo(r?.title.orEmpty()) ?: -1

        // 搜索框（圆角输入框 + 放大镜），8dp 网格 + 48dp 点击区
        val searchCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(IosFloatPanel.BAR_BG)
                cornerRadius = Ios.dpf(this@PlayerActivity, IosFloatPanel.RADIUS_CARD).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(IosFloatPanel.TOUCH)
            ).apply { leftMargin = dp(Ios.Grid.PAD_X); rightMargin = dp(Ios.Grid.PAD_X) }
        }
        val et = EditText(this).apply {
            setText(suggested)
            setTextColor(Ios.LABEL)
            setHintTextColor(Ios.TERTIARY)
            hint = "输入片名融合搜索弹幕"
            textSize = Ios.Type.BODY
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(Ios.Grid.PAD_X), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        val btnGo = ImageView(this).apply {
            setImageDrawable(GlyphDrawable("search", Ios.SUBTITLE, dp(22).toFloat()))
            layoutParams = LinearLayout.LayoutParams(dp(IosFloatPanel.TOUCH), dp(IosFloatPanel.TOUCH))
            isClickable = true
            foreground = IosUi.ripple(this@PlayerActivity)
        }
        searchCard.addView(et)
        searchCard.addView(btnGo)

        // 源筛选 pills：「全部（融合）」+ 各启用源，默认全部融合搜；选中某源则只看该源
        val sources = DanmakuMatch.enabledSources(this)
        var selectedId: String? = null // null = 融合搜索全部
        val pillRow = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val pillWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(Ios.Grid.PAD_X), 0, dp(Ios.Grid.PAD_X), 0)
        }
        pillRow.addView(pillWrap)
        val resultHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        p.showPage("搜索弹幕") {
            body.addView(searchCard)
            body.addView(pillRow)
            body.addView(resultHost)
        }

        fun runSearch() {
            val kw = et.text.toString().trim()
            if (kw.isEmpty()) { toast("请输入片名"); return }
            val only = sources.firstOrNull { it.id == selectedId }
            doDanmakuFusedSearch(kw, sources, only, targetEp, resultHost)
        }
        fun redrawPills() {
            pillWrap.removeAllViews()
            pillWrap.addView(p.pill("全部", selectedId == null) {
                selectedId = null; redrawPills(); runSearch()
            })
            sources.forEach { s ->
                pillWrap.addView(p.pill(s.name, selectedId == s.id) {
                    selectedId = s.id; redrawPills(); runSearch()
                })
            }
        }
        btnGo.setOnClickListener { runSearch() }
        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { runSearch(); true } else false
        }
        redrawPills()
        if (suggested.length >= 2) et.post { runSearch() }
        // 夸克 Emby 命名里片名常在上层目录、文件名只有 S01E101：后台沿目录链取真片名回填并重搜
        if (initialKeyword.isBlank() && r?.isQuark == true && !r.sourceFid.isNullOrEmpty()) {
            val ck = r.httpCookie.ifEmpty { LocalStore.quarkCookie(this@PlayerActivity) }
            val fid = r.sourceFid
            uiScope.launch {
                val contextName = withContext(Dispatchers.IO) {
                    try { DanmakuMatch.cleanKeyword(QuarkParser.showContext(ck, fid)) } catch (_: Exception) { "" }
                }
                if (contextName.length < 2) return@launch
                if (et.text.toString().trim() != suggested) return@launch // 用户已手动改词，不覆盖
                if (contextName == suggested) return@launch
                et.setText(contextName)
                runSearch()
            }
        }
    }

    /** 融合搜索：并行搜全部启用源，每条右对齐标来源，精确命中优先 + 正片源优先 + UGC 降权；可按源筛选 */
    private fun doDanmakuFusedSearch(
        keyword: String,
        sources: List<DanmakuMatch.Source>,
        only: DanmakuMatch.Source?,
        targetEp: Int,
        host: LinearLayout
    ) {
        host.removeAllViews()
        host.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(Ios.Grid.PAD_X), dp(16), dp(Ios.Grid.PAD_X), dp(16))
            addView(ProgressBar(this@PlayerActivity).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(8) }
            })
            addView(Ios.tv(this@PlayerActivity, "正在融合搜索…", Ios.Type.SUB, IosFloatPanel.SUB))
        })
        val query = DanmakuMatch.cleanKeyword(keyword).ifEmpty { keyword }
        val active = if (only != null) listOf(only) else sources
        val seq = ++dmSearchSeq
        uiScope.launch {
            val pairs = withContext(Dispatchers.IO) {
                active.map { s ->
                    async { try { s to DanmakuMatch.search(this@PlayerActivity, s, query) } catch (_: Exception) { s to emptyList() } }
                }.awaitAll()
            }
            if (seq != dmSearchSeq) return@launch
            host.removeAllViews()
            val p = danmakuFloatPanel()
            val ugc = DanmakuManifest.isClipOrUgc(query)
            fun score(e: DanmakuMatch.SearchHit): Int {
                val t = e.title
                var sc = 0
                if (t.equals(query, ignoreCase = true)) sc += 100
                else if (t.contains(query, ignoreCase = true)) sc += 60
                else sc += (DanmakuMatch.similarity(t, query) * 50).toInt()
                // 正片源优先：御坂/B站番剧/爱腾人人 > 普通 UP 投稿
                when (e.kind) {
                    "custom", "bili_season", "iqiyi", "tencent", "youku", "renren" -> sc += 20
                }
                if (DanmakuManifest.isClipOrUgc(t)) sc -= 80
                if (ugc) sc -= 10
                return sc
            }
            val merged = pairs.flatMap { (s, hits) -> hits.map { it to s } }
                .distinctBy { (h, _) -> h.sourceId + "|" + h.animeId + "|" + h.title }
                .sortedByDescending { (h, _) -> score(h) }
                .take(30)
            if (merged.isEmpty()) {
                host.addView(Ios.tv(this@PlayerActivity, "未找到匹配 · 请修改关键词或切换弹幕源重试",
                    Ios.Type.SUB, IosFloatPanel.SUB).apply {
                    setPadding(dp(Ios.Grid.PAD_X), dp(16), dp(Ios.Grid.PAD_X), dp(16))
                })
                p.relayout()
                return@launch
            }
            val card = p.card()
            merged.forEach { (hit, src) ->
                val srcTag = when (hit.sourceId) {
                    "misaka", "dandanplay" -> "御坂弹幕服务"
                    "bili" -> "BiliBili"
                    else -> hit.sourceName
                }
                val sub = listOfNotNull(srcTag, hit.subtitle.takeIf { it.isNotBlank() && !it.contains(srcTag) }).joinToString(" · ")
                p.addRow(card, p.row(hit.title, subtitle = sub, chevron = true) {
                    showDanmakuEpisodesSheet(src, hit, targetEp)
                })
            }
            host.addView(card)
            p.relayout()
        }
    }

    /**
     * 具体剧集（参考图三）：搜索框 + 源标签 + 返回行「← 作品」+ 分集卡片列表。
     * 与搜索弹幕共用同一个右侧悬浮框，点下一级旧页立即退出。
     */
    private fun showDanmakuEpisodesSheet(source: DanmakuMatch.Source, hit: DanmakuMatch.SearchHit, targetEp: Int = -1) {
        val p = danmakuFloatPanel()

        val searchCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(IosFloatPanel.BAR_BG)
                cornerRadius = Ios.dpf(this@PlayerActivity, IosFloatPanel.RADIUS_CARD).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(IosFloatPanel.TOUCH)
            ).apply { leftMargin = dp(Ios.Grid.PAD_X); rightMargin = dp(Ios.Grid.PAD_X) }
        }
        val et = EditText(this).apply {
            setText(hit.title)
            setTextColor(Ios.LABEL)
            textSize = Ios.Type.BODY
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(Ios.Grid.PAD_X), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        val btnGo = ImageView(this).apply {
            setImageDrawable(GlyphDrawable("search", Ios.SUBTITLE, dp(22).toFloat()))
            layoutParams = LinearLayout.LayoutParams(dp(IosFloatPanel.TOUCH), dp(IosFloatPanel.TOUCH))
            isClickable = true
            foreground = IosUi.ripple(this@PlayerActivity)
        }
        searchCard.addView(et); searchCard.addView(btnGo)

        val sources = DanmakuMatch.enabledSources(this)
        val pillRow = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val pillWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(Ios.Grid.PAD_X), 0, dp(Ios.Grid.PAD_X), 0)
        }
        pillRow.addView(pillWrap)
        sources.forEach { s ->
            pillWrap.addView(p.pill(s.name, s.id == source.id) {
                showDanmakuSearchSheet(et.text.toString().trim())
            })
        }

        // 返回行「返回作品」（back 图标已表达返回，文字不再重复箭头）
        val backRow = p.row("返回 ${hit.title}", leadingGlyph = "back") {
            showDanmakuSearchSheet()
        }

        val epHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        epHost.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(Ios.Grid.PAD_X), dp(8), dp(Ios.Grid.PAD_X), dp(8))
            addView(ProgressBar(this@PlayerActivity).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(8) }
            })
            addView(Ios.tv(this@PlayerActivity, "加载分集…", Ios.Type.SUB, IosFloatPanel.SUB))
        })

        p.showPage("选择剧集") {
            body.addView(searchCard)
            body.addView(pillRow)
            body.addView(backRow)
            body.addView(epHost)
        }

        btnGo.setOnClickListener {
            val kw = et.text.toString().trim()
            if (kw.isEmpty()) return@setOnClickListener
            showDanmakuSearchSheet(kw)
        }
        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { btnGo.performClick(); true } else false
        }

        uiScope.launch {
            val eps = withContext(Dispatchers.IO) { DanmakuMatch.episodes(this@PlayerActivity, source, hit) }
            epHost.removeAllViews()
            if (eps.isEmpty()) {
                epHost.addView(Ios.tv(this@PlayerActivity, "暂无分集 · 试试切换弹幕源重新搜索",
                    Ios.Type.SUB, IosFloatPanel.SUB).apply {
                    setPadding(dp(Ios.Grid.PAD_X), dp(16), dp(Ios.Grid.PAD_X), dp(16))
                })
                p.relayout()
                return@launch
            }
            val card = p.card()
            eps.forEach { ep ->
                p.addRow(card, p.row(ep.title) {
                    p.dismiss()
                    uiScope.launch {
                        val items = withContext(Dispatchers.IO) {
                            DanmakuMatch.comments(this@PlayerActivity, source, hit, ep)
                        }
                        if (items.isEmpty()) {
                            toast("这一集暂无弹幕")
                        } else {
                            val st = LocalStore.DanmakuMatchState(
                                sourceId = source.id, animeId = hit.animeId, animeTitle = hit.title,
                                episodeId = ep.episodeId, episodeTitle = ep.title, offsetSec = 0
                            )
                            val r = res
                            if (r != null) {
                                val part = r.pages.getOrNull(pageIndex - 1)?.part.orEmpty()
                                LocalStore.setDanmakuMatchState(this@PlayerActivity, r.title, pageIndex, part, st)
                            }
                            applyMatchedItems(items, st, "${source.name} · ${ep.title} · ${items.size} 条")
                            toast("已加载：${hit.title} · ${ep.title}（${items.size} 条）")
                        }
                    }
                })
            }
            epHost.addView(card)
            p.relayout()
        }
    }

    private fun setDanmakuCoverage(frac: Float) {
        danmakuCoverage = frac
        danmakuView.setCoverage(frac)
        uiPrefs?.edit()?.putFloat("danmaku_coverage", frac)?.apply()
        if (!danmakuOn) {
            danmakuOn = true
            danmakuView.visibility = View.VISIBLE
        }
        res?.let { updateInfoUi(it) }
        toast("弹幕覆盖区域：${coverageLabel(frac)}")
        showControls(autoHide = !pauseFlag)
    }

    private fun toggleDanmakuBottomReserve() {
        danmakuBottomReserve = !danmakuBottomReserve
        danmakuView.setBottomReserve(if (danmakuBottomReserve) BOTTOM_RESERVE_FRAC else 0f)
        uiPrefs?.edit()?.putBoolean("danmaku_bottom_reserve", danmakuBottomReserve)?.apply()
        if (!danmakuOn) {
            danmakuOn = true
            danmakuView.visibility = View.VISIBLE
        }
        toast(if (danmakuBottomReserve) "已开启字幕避让：弹幕不再压住底部字幕" else "已关闭字幕避让：弹幕可铺到画面底部")
        showControls(autoHide = !pauseFlag)
    }

    private fun fontLabel(scale: Float): String = when {
        scale < 0.9f -> "小"
        scale < 1.15f -> "标准"
        scale < 1.45f -> "大"
        else -> "特大"
    }

    private fun setDanmakuFontScale(scale: Float) {
        danmakuFontScale = scale
        danmakuView.setFontScale(scale)
        uiPrefs?.edit()?.putFloat("danmaku_font_scale", scale)?.apply()
        if (!danmakuOn) {
            danmakuOn = true
            danmakuView.visibility = View.VISIBLE
        }
        res?.let { updateInfoUi(it) }
        toast("弹幕字体：${fontLabel(scale)}")
        showControls(autoHide = !pauseFlag)
    }

    private fun setDanmakuOpacity(v: Float) {
        danmakuOpacity = v.coerceIn(0.3f, 1f)
        danmakuView.setOpacity(danmakuOpacity)
        uiPrefs?.edit()?.putFloat("danmaku_opacity", danmakuOpacity)?.apply()
        if (!danmakuOn) { danmakuOn = true; danmakuView.visibility = View.VISIBLE }
    }

    private fun setDanmakuScrollMs(ms: Long) {
        danmakuScrollMs = ms.coerceIn(3000L, 15000L)
        danmakuView.setScrollMs(danmakuScrollMs)
        uiPrefs?.edit()?.putLong("danmaku_scroll_ms", danmakuScrollMs)?.apply()
    }

    private fun setDanmakuStroke(f: Float) {
        danmakuStroke = f
        danmakuView.setStrokeFactor(f)
        uiPrefs?.edit()?.putFloat("danmaku_stroke", f)?.apply()
    }

    private fun setDanmakuHideTypes(scroll: Boolean, top: Boolean, bottom: Boolean) {
        danmakuHideScroll = scroll; danmakuHideTop = top; danmakuHideBottom = bottom
        danmakuView.setHideTypes(scroll, top, bottom)
        if (!danmakuOn) { danmakuOn = true; danmakuView.visibility = View.VISIBLE }
        uiPrefs?.edit()?.putBoolean("danmaku_hide_scroll", scroll)?.putBoolean("danmaku_hide_top", top)?.putBoolean("danmaku_hide_bottom", bottom)?.apply()
    }

    // ==================== 房间同步（对照 syncplay/client.py） ====================
    private fun isSyncOn(): Boolean =
        room.isNotEmpty() && (PlayBridge.syncEnabledQuery?.invoke() ?: true)

    private fun reportLocal(doSeek: Boolean) {
        if (!isSyncOn()) return
        // 成员永不广播 doSeek=true（SyncWe 式权限模型）：成员本地播放/拖动只影响自己。
        // 否则成员会把房主拽到自己的位置、房主再拉回来，全房来回跳（日志实锤）。
        val seek = doSeek && PlayBridge.roomOwner.isNotEmpty() && PlayBridge.roomOwner == myName
        fileLog("sync report doSeek=$seek pos=${posMs / 1000.0} paused=$pauseFlag")
        PlayBridge.syncReportLocal?.invoke(seek)
    }

    /**
     * 房主收到新成员「已对齐进度、请求启播」信令：
     * 由房主统一启播并上报播放态（paused=false），成员跟随房主起播，
     * 从而避免「房主不启播、成员和房主各自点暂停互相打架」。
     * 仅在房主本人、片源已加载、当前处于暂停态时响应，并做 1.5s 节流。
     */
    private fun onRequestOwnerPlay() {
        if (!isSyncOn() || !fileLoaded || waitingForSource) return
        if (myName.isEmpty() || PlayBridge.roomOwner != myName) return
        if (!pauseFlag) return
        val now = System.currentTimeMillis()
        if (now - lastOwnerAutoPlayAt < 1500L) return
        lastOwnerAutoPlayAt = now
        pausedByUser = false
        setPaused(false)
        reportLocal(false)
        updatePlayIcon()
        updatePipActions()
        showControls(autoHide = true)
        toast("有新成员进房，已自动开始播放")
        fileLog("owner autoplay on member request pos=${posMs / 1000.0}")
    }

    /** 本地状态：paused 用 mpv pause 标志（缓冲时不误判为暂停） */
    private fun localStateForSync(): SyncplayClient.LocalState? {
        if (!isSyncOn()) return null
        // 小窗关闭/退出等主动停播窗口：不再上报任何播放态（修「pip closed 后整段 paused=true」污染房间暂停态）
        if (suppressReport) return null
        // 等待房主选片期间没有片源，不上报播放状态（避免把房间进度拉到 0）
        if (waitingForSource) return null
        // 预览暂停等待用户点播放：不上报 playstate，避免把房间其他人暂停或进度拉回
        if (previewPaused) return null
        // 缓冲/加载中不上报旧位置：否则其他成员会把缓冲前冻结的进度当成房间进度进而被不断往回拉
        if (pausedForCache || loading) return null
        // P0 上报卫生：Syncplay 服务端房间进度取所有成员 min(position)，报 0/近 0 会把全房拖到 0，
        // 其他端再按 0 纠偏＝归零。本机还没有有效位置时，退回房主最近进度；连房主进度都没有就只发 ping。
        if (posMs <= 500L) {
            val fb = PlayBridge.expectedOwnerPosMs()
            return if (fb > 500L) SyncplayClient.LocalState(fb / 1000.0, pauseFlag) else null
        }
        return SyncplayClient.LocalState(posMs / 1000.0, pauseFlag)
    }

    /**
     * 对照 client.py#updateGlobalState 与 _changePlayerStateAccordingToGlobalState：
     *   未暂停时 position += messageAge；doSeek 且不是自己发起 → 直接 seek；
     *   diff > 4s 回退；落后 >5s 持续 3.25s 快进；diff > 1.5s 用 0.95x 慢放追赶，追平恢复。
     *   暂停/继续状态变化 → 跟随。
     */
    /**
     * 成员=纯跟随房主（SyncWe 式权限模型，大扫除版，与 iOS 同款）：
     *  · 位置纠偏只处理 setBy==roomOwner 的状态；无主占位无视
     *  · 暂停/复播标志跟随任意非自己回显的房间 playstate（任何成员都能暂停房间，不能只认房主 setBy）
     *  · 房主拖动(doSeek)立即跟随（穿透缓冲）；暂停/复播无条件跟随；位置纠偏双向跟随房主
     *  · 本机是房主时：只跟随成员的暂停/复播标志（成员位置不参与基准，pos≈0 占位不会掐停房主）
     *  · 之前叠的切源窗口/sync-hold/缓冲风暴/nosetby/接近豁免/倍速追赶等守卫全部删除——
     *    它们层层叠加互相打架，正是「同步失效」的根源
     */
    private fun applyGlobalState(position: Double, paused: Boolean, doSeek: Boolean, setBy: String?, messageAge: Double) {
        if (!isSyncOn() || !fileLoaded) return
        // ① 自己的回显忽略（服务器会把本机 State 原样广播回发送者）
        if (setBy != null && setBy == myName) return
        val now = System.currentTimeMillis()
        val isOwner = myName.isNotEmpty() && PlayBridge.roomOwner == myName

        // ② 本机是房主：房间基准由本机维护，只跟随成员的暂停/复播标志
        if (isOwner) {
            if (paused && !pauseFlag) {
                setPaused(true)
                toast("${setBy ?: "成员"} 暂停了播放")
            } else if (!paused && pauseFlag) {
                setPaused(false)
                toast("继续播放")
            }
            globalPaused = paused
            updatePlayIcon()
            return
        }

        // ③ 本机是成员：房主未确立（刚进房/独立播放）先不处理，等 OWNER 广播后自动开始跟随
        if (PlayBridge.roomOwner.isEmpty()) return

        // ③-a 非房主来源的房间 playstate（例如其他成员 二桥 暂停/复播）：
        //   Syncplay 的 playstate 是「房间级」权威，任何成员暂停都会把房间置 paused=true（setBy=该成员）；
        //   旧实现直接 return 忽略 → 本机继续播并上报 paused=false，把服务端房间态顶回播放中，
        //   暂停方再发 paused=true……全房 paused 每 0.5s 乒乓（日志实锤：二桥 paused@400.57 ↔ 三更 playing@406）。
        //   所以暂停/复播标志跟随任意非自己回显的来源；位置纠偏 / doSeek 仍只认房主，防止成员互拽进度。
        if (setBy != PlayBridge.roomOwner) {
            val t = position + if (!paused) messageAge else 0.0
            val tMs = (t * 1000.0).toLong().coerceAtLeast(0L)
            if (paused && !pauseFlag) {
                // 暂停前偏差过大（如暂停期间本机仍在播）先对齐房间位置再停，避免恢复后差几秒
                if (t > 1.0 && Math.abs(posMs - tMs) > 2500L) {
                    mpvSeek(tMs)
                    danmakuView.setPosition(tMs)
                    stableUntil = now + 800L
                }
                setPaused(true)
                toast("${setBy ?: "成员"} 暂停了播放")
                globalPaused = true
                globalPosMs = tMs
                updatePlayIcon()
            } else if (!paused && pauseFlag) {
                setPaused(false)
                if (t > 1.0 && Math.abs(posMs - tMs) > 2000L) {
                    mpvSeek(tMs)
                    danmakuView.setPosition(tMs)
                    stableUntil = now + 800L
                }
                toast("继续播放")
                globalPaused = false
                globalPosMs = tMs
                updatePlayIcon()
            }
            return
        }

        // 进房预览暂停：本地保持暂停，只把进度对齐到房主当前进度；不上报、不跟随暂停态变化
        if (previewPaused) {
            val target = position + if (!paused) messageAge else 0.0
            val targetMs = (target * 1000.0).toLong().coerceIn(0L, effectiveDurationMs())
            // 按房主当前进度对齐（到达这里的状态必来自房主）
            if (!previewUserSeeked) {
                if (Math.abs(posMs - targetMs) > 300L) {
                    mpvSeek(targetMs)
                    danmakuView.setPosition(targetMs)
                }
            }
            firstGlobalApplied = true
            syncSyncedOnce = true
            // 进度条已对齐房主：房主正在播放时自动跟随起播；房主暂停时保持预览暂停并请求房主启播
            if (!paused) {
                previewPaused = false
                previewUserSeeked = false
                pausedByUser = false
                globalPaused = false
                setPaused(false)
                reportLocal(false)
                updatePlayIcon()
                updatePipActions()
                showControls(autoHide = true)
                toast("已对齐房间进度，开始播放")
                fileLog("preview autoplay after align pos=${posMs / 1000.0}")
            } else {
                globalPaused = true
                val n = System.currentTimeMillis()
                if (n - lastReqOwnerPlayAt >= 2500L) {
                    lastReqOwnerPlayAt = n
                    PlayBridge.syncSendRequestOwnerPlay?.invoke()
                    fileLog("preview request owner play pos=${posMs / 1000.0}")
                }
            }
            return
        }

        var target = position
        if (!paused) target += messageAge
        val targetMs = (target * 1000.0).toLong().coerceAtLeast(0L)
        val localSec = posMs / 1000.0
        firstGlobalApplied = true
        syncSyncedOnce = true

        // 房主显式拖动：穿透缓冲/操作保护立即跟随
        if (doSeek) {
            restoreChaseSpeed()
            mpvSeek(targetMs)
            danmakuView.setPosition(targetMs)
            if (paused && !pauseFlag) setPaused(true)
            if (!paused && pauseFlag) setPaused(false)
            globalPaused = paused
            lastCorrectSeekAt = now
            stableUntil = now + 800L       // seek 稳定期：刚跳完不急着再次纠偏
            chaseFailCount = 0
            chaseMutedUntil = 0L
            toast("房主调整了播放进度")
            fileLog("owner seek -> follow target=%.1f local=%.2f".format(target, localSec))
            updatePlayIcon()
            globalPosMs = targetMs
            return
        }

        // 房主暂停：无条件穿透缓冲跟随——若被 pausedForCache 挡住，暂停命令会在成员缓冲期
        // 被吞掉，成员把暂停期间的内容播完才停（抢跑数秒），两边停不同位置=不同步。
        // 位置只镜像不 seek（房主 paused@0 不会把成员拽回开头）。
        if (paused) {
            if (!pauseFlag) {
                // 暂停前若本机位置与房间差异过大（如暂停命令被缓冲/延迟），先对齐再停，
                // 否则会停在和房主差几秒的位置，恢复后整段错位
                if (target > 1.0 && Math.abs(posMs - targetMs) > 2500L) {
                    mpvSeek(targetMs)
                    danmakuView.setPosition(targetMs)
                    stableUntil = now + 800L
                }
                setPaused(true)
                toast("${setBy ?: "房主"} 暂停了播放")
            }
            globalPaused = true
            updatePlayIcon()
            globalPosMs = targetMs
            return
        }

        // 房主复播：无条件穿透跟随
        if (pauseFlag) {
            setPaused(false)
            // 恢复瞬间对齐：暂停期间双方进度可能错开，差 >2s 直接整跳；
            // 不能只靠后面的 0.95x 慢追（5s 差距要追 ~100s，日志实锤恢复后一直领先 5s）
            if (target > 1.0 && Math.abs(posMs - targetMs) > 2000L) {
                mpvSeek(targetMs)
                danmakuView.setPosition(targetMs)
                stableUntil = now + 800L
            }
            toast("继续播放")
        }
        globalPaused = false

        // 本机缓冲/加载中：不做位置纠偏与倍速追赶（seek 会打断缓冲造成恶性循环）；
        // 暂停/复播命令已在上方穿透
        if (pausedForCache || loading) {
            wasBuffering = true
            globalPosMs = targetMs
            return
        }
        if (wasBuffering) {
            wasBuffering = false
            stableUntil = now + 1200L      // 缓冲结束 → 1.2s 稳定期
        }

        // 用户刚按过播放键：0.6s 内不纠偏，避免点播放瞬间被拉扯
        if (now - lastLocalActionAt < 600) {
            globalPosMs = targetMs
            return
        }
        // 追赶熔断中：暂停/复播已跟随，忽略进度纠偏
        if (now < chaseMutedUntil) {
            if (Math.abs(target - localSec) > 0.5) globalPosMs = targetMs
            updatePlayIcon()
            return
        }
        // 缓冲结束/seek 后的稳定期：忽略进度纠偏
        if (now < stableUntil) {
            if (Math.abs(target - localSec) > 0.5) globalPosMs = targetMs
            updatePlayIcon()
            return
        }

        // 位置纠偏（SyncWe 式两级）：小偏差用倍速微调（不打断播放），大偏差才整跳。
        // 向后整跳带 +4s 落点补偿：弱网/iDroid 上 seek+缓冲要 10s+，期间房主继续前进，
        // 照「房主当前位置」跳是移动靶永远追不平——这是「房主播放快、成员一直落后」的根源。
        val diff = localSec - target
        val tol = if (res?.isQuark == true) 0.7 else 1.2
        when {
            diff >= 5.0 -> {
                restoreChaseSpeed()
                mpvSeek(targetMs)
                danmakuView.setPosition(targetMs)
                lastCorrectSeekAt = now
                noteCatchUpJump(now)
                fileLog("follow owner jump-back pos=%.1f local=%.2f".format(target, localSec))
            }
            diff <= -8.0 -> {
                restoreChaseSpeed()
                val landAt = targetMs + 4000L
                mpvSeek(landAt)
                danmakuView.setPosition(landAt)
                lastCorrectSeekAt = now
                noteCatchUpJump(now)
                fileLog("follow owner jump-ahead pos=%.1f local=%.2f".format(landAt / 1000.0, localSec))
            }
            diff <= -tol -> setChaseSpeed(1.06f)
            diff >= tol -> setChaseSpeed(0.95f)
            else -> {
                restoreChaseSpeed()
                if (Math.abs(diff) < 0.5) chaseFailCount = 0
            }
        }
        globalPosMs = targetMs
        updatePlayIcon()
    }

    /** 每次整跳后给 3s 稳定期；连续 3 次仍未稳定 → 熔断 45 秒（暂停/复播不受影响） */
    private fun noteCatchUpJump(now: Long) {
        // 只统计「连续」追赶：两次整跳间隔超过 10s 说明已稳定过，重新计数
        if (now - lastCatchUpJumpAt > 10_000L) chaseFailCount = 0
        lastCatchUpJumpAt = now
        stableUntil = now + 3000L
        chaseFailCount++
        if (chaseFailCount >= 3) {
            chaseFailCount = 0
            chaseMutedUntil = now + 45_000L
            restoreChaseSpeed()
            fileLog("catch-up muted 45s after 3 unstable jumps")
            toast("连续 3 次追赶不稳定，暂停自动追赶 45 秒")
        }
    }

    /** 纠偏倍速微调：只在倍率变化时写播放器；恢复时回到用户设定的倍速（0 = 未在追赶） */
    private fun setChaseSpeed(factor: Float) {
        val r = userSpeed * factor
        if (Math.abs(chaseRateApplied - r) > 0.001f) {
            chaseRateApplied = r
            setSpeed(r)
        }
    }

    private fun restoreChaseSpeed() {
        if (chaseRateApplied != 0f) {
            chaseRateApplied = 0f
            setSpeed(userSpeed)
        }
    }

    /**
     * 重进房间恢复上次片源：进入房间以「等待片源」连接后，若服务器 List 快照里没有任何成员在播
     * （例如之前只有本机在房间、退出重进后服务器房间已空），用本房间上次播放的 bvid 恢复播放，
     * applyResult 里的 fileChanged 会自动 Set.file 把片源重新发布到房间。
     */
    private fun restoreSourceAfterRejoin(b: String, pg: Int) {
        if (!waitingForSource || loading) return
        if (b.isEmpty()) return
        // 续播上次进度：优先用本房间保存的播放位置（避免重进房间进度被重置为 0）
        val src = try { LocalStore.roomSource(this, room) } catch (_: Exception) { null }
        val savedPos = src?.posMs ?: 0L
        val savedDur = src?.durMs ?: 0L
        val resumeMs = if (savedPos > 1000L && (savedDur <= 0L || savedPos < savedDur - 10_000L)) savedPos else 0L
        fileLog("restoreSourceAfterRejoin bvid=$b page=$pg savedPos=$savedPos dur=$savedDur resume=$resumeMs")
        // 夸克私有文件：本机持有房主夸克登录 Cookie 时，用本机 Cookie 重新取链并以发布者身份重播，
        // applyResult 会自动 Set.file + 下发 DirectLink，让房主自己与房间成员都能恢复播放；
        // 否则（纯成员无 Cookie）才等房主下发直链（不能去 BiliParser.parse quark|fid）
        if (b.startsWith("quark|")) {
            restoreQuarkAsPublisher(b, resumeMs)
            return
        }
        toast(if (resumeMs > 0) "房间暂无在线片源，从上次进度 ${fmt(resumeMs)} 恢复播放…" else "房间暂无在线片源，恢复上次播放…")
        bvid = b
        pageIndex = pg.coerceAtLeast(1)
        suppressReport = false
        loadSource(pageIndex, startPosMs = resumeMs, autoPlay = true)
    }

    /**
     * 夸克房间重进恢复：房主本机存有上次填的夸克登录 Cookie，直接用它重新取会员 HLS 链接并
     * 以发布者身份 applyResult（→ Set.file + 下发 DirectLink），既恢复自己播放，也让房间成员重新拿到链接。
     * 取链失败或本机无登录态时回退到「等房主下发直链」。
     */
    private fun restoreQuarkAsPublisher(fileId: String, resumeMs: Long, fallbackWait: Boolean = true) {
        // 只有房主（或独立播放）可用本机夸克账号重新取链并「重新发布」给房间；成员只能等房主下发直链
        if (room.isNotEmpty() && PlayBridge.roomOwner != myName) {
            toast("等待房主下发夸克播放链接…")
            return
        }
        val fid = fileId.removePrefix("quark|")
        val cookie = LocalStore.quarkCookie(this)
        if (fid.isEmpty() || !QuarkParser.hasLoginFields(cookie)) {
            if (fallbackWait) {
                toast("等待房主下发夸克播放链接…")
                followRemoteFile(fileId)
            }
            return
        }
        val savedTitle = try { LocalStore.roomSource(this, room)?.title } catch (_: Exception) { null }
        toast("正在用本机夸克账号重新取链…")
        uiScope.launch {
            try {
                val link = withContext(Dispatchers.IO) { QuarkParser.getDownloadUrl(cookie, fid) }
                // 整季分 P 恢复：把本地映射的完整 pages 一并还原，避免重进房间后退化成单 P
                val series = LocalStore.quarkSeries(this@PlayerActivity, fid)
                val multi = series != null && series.parts.size >= 2
                val pages = if (multi)
                    series!!.parts.mapIndexed { i, p -> BiliParser.Page(i.toLong() + 1, i + 1, p.name, 0) }
                else listOf(BiliParser.Page(0L, 1, "", link.durationSec))
                val curPart = series?.parts?.firstOrNull { it.fid == fid }
                val curPg = if (multi) (series!!.parts.indexOfFirst { it.fid == fid } + 1).coerceAtLeast(1) else 1
                val r = BiliParser.Result(
                    bvid = fileId, cid = 0L,
                    title = if (multi) series!!.dirName
                    else savedTitle?.takeIf { it.isNotBlank() && !it.startsWith("quark|") } ?: "夸克视频",
                    pages = pages,
                    playUrl = link.url, videoUrl = null, audioUrl = null, isDash = false,
                    quality = 0, acceptQuality = listOf(0), durationSec = link.durationSec,
                    sourceKind = "quark", sourceFid = fid,
                    httpCookie = link.cookie.ifEmpty { cookie }, httpReferrer = QuarkParser.REFERER, httpUserAgent = QuarkParser.UA,
                    subFid = curPart?.subFid.orEmpty(), subName = curPart?.subName.orEmpty(),
                    quarkRes = link.resolution, quarkAvail = link.available
                )
                fileLog("restoreQuarkAsPublisher ok fid=$fid ${link.resolution} ${if (link.isHls) "会员HLS" else "原文件"} dur=${link.durationSec} pages=${pages.size} P$curPg")
                res = r
                bvid = fileId
                pageIndex = curPg
                PlayBridge.result = r
                PlayBridge.page = curPg
                suppressReport = false
                applyResult(r, autoPlay = true, startPosMs = resumeMs)
                toast("已用本机夸克账号恢复播放，并重新下发链接给房间成员")
            } catch (e: Exception) {
                fileLog("restoreQuarkAsPublisher 取链失败：${e.message}")
                if (fallbackWait) {
                    toast("本机夸克取链失败，等待房主下发链接…")
                    followRemoteFile(fileId)
                } else {
                    toast("等待房主下发夸克播放链接…")
                }
            }
        }
    }

    /** 周期性/退出时把本房间当前播放进度落盘到本地 */
    private fun saveRoomProgress(force: Boolean = false) {
        if (room.isEmpty()) return
        val cur = res ?: return
        if (cur.bvid.isBlank()) return
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressSaveAt < 5000L) return
        lastProgressSaveAt = now
        try {
            LocalStore.setRoomPos(this, room, posMs.coerceAtLeast(0L), effectiveDurationMs())
        } catch (_: Exception) {
        }
    }

    /** 收到房主代取的直链：缓存；若正在等待该片源的直链，立即用直链跟随 */
    private fun onRemoteDirectLink(dl: PlayBridge.DirectLink) {
        // 只保留 sentAt 更新的直链：晚到的旧片源直链不得覆盖新片源直链
        val prevLink = PlayBridge.directLink
        if (prevLink == null || dl.sentAt >= prevLink.sentAt) PlayBridge.directLink = dl
        fileLog("onRemoteDirectLink fileId=${dl.fileId} dash=${dl.isDash} q=${dl.quality} res=${dl.resolution} page=${dl.page} " +
            "v=${dl.videoUrl?.take(70)} a=${dl.audioUrl?.take(70)} p=${dl.playUrl.take(70)}")
        // 夸克私有文件成员无法各自解析，必须接受房主下发的直链（不受「代取链下发」开关限制）
        if (dl.sourceKind == "quark") {
            // 等待态或跟随态都接受；即便 followRemoteFile 等待超时清了 followingFile，
            // 只要本机还没在播这条片源，晚到的房主直链也要能起播
            if (dl.fileId != PlayBridge.currentFileId && (waitingForSource || dl.fileId == followingFile)) {
                followingFile = dl.fileId
                applyRemoteDirectLink(dl, dl.fileId)
            } else if (dl.fileId == PlayBridge.currentFileId && dl.sentAt > appliedRemoteLinkSentAt &&
                dl.playUrl.isNotEmpty() && dl.playUrl != res?.playUrl) {
                // 房主同一集换了画质/重新取链：fileId 不变，但直链已更新，按新链续播当前位置
                applyRemoteDirectLink(dl, dl.fileId, sameFileReload = true)
            }
        } else if (dl.fileId == followingFile && LocalStore.shareDirectLink(this)) {
            applyRemoteDirectLink(dl, dl.fileId)
        }
    }

    /** 直接用房主下发的直链跟随起播（跳过 BiliParser.parse，免 412 / PCDN / 各自探测卡顿） */
    private fun applyRemoteDirectLink(dl: PlayBridge.DirectLink, fileId: String, sameFileReload: Boolean = false) {
        if (fileId == PlayBridge.currentFileId && !sameFileReload) return
        val parts = fileId.split("|")
        val isQuark = dl.sourceKind == "quark" || fileId.startsWith("quark|")
        val fid = if (isQuark) fileId.removePrefix("quark|") else ""
        val nb = parts.getOrNull(1).orEmpty()
        val cid = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        // 分P元数据：优先直链带回来的完整 pages，其次沿用本机同片源已有 pages，最后才退化单P
        val oldRes = res
        val sameOld = oldRes != null && oldRes.pages.isNotEmpty() &&
            (if (isQuark) oldRes.sourceFid == fid || oldRes.bvid == fileId else oldRes.bvid == nb)
        val pages: List<BiliParser.Page> = when {
            !dl.pages.isNullOrEmpty() -> dl.pages
            sameOld -> oldRes!!.pages
            isQuark -> listOf(BiliParser.Page(0L, 1, "", dl.durationSec))
            else -> listOf(BiliParser.Page(cid, 1, dl.title, dl.durationSec))
        }
        val hitPg = if (isQuark) dl.page.coerceIn(1, pages.size) else (pages.firstOrNull { it.cid == cid }?.page ?: 1)
        val r = BiliParser.Result(
            bvid = if (isQuark) fileId else nb, cid = cid, title = dl.title.ifEmpty { fileId },
            pages = pages,
            playUrl = dl.playUrl, videoUrl = dl.videoUrl, audioUrl = dl.audioUrl,
            isDash = !isQuark && dl.isDash && !dl.videoUrl.isNullOrEmpty(),
            quality = dl.quality, acceptQuality = listOf(dl.quality),
            cover = (dl.cover ?: "").ifEmpty { if (sameOld) oldRes!!.cover else "" },
            owner = if (sameOld) oldRes!!.owner else "",
            durationSec = dl.durationSec,
            sourceKind = if (isQuark) "quark" else "bili", sourceFid = fid,
            httpCookie = dl.cookie, httpReferrer = dl.referrer, httpUserAgent = dl.userAgent,
            subFid = dl.subFid.orEmpty(), subName = dl.subName.orEmpty(),
            quarkRes = if (isQuark) dl.resolution else "",
            quarkAvail = if (isQuark) (dl.quarkAvail ?: emptyList()) else emptyList(),
            seasonTitle = dl.seasonTitle.orEmpty(),
            seasonEpisodes = dl.seasonEpisodes.orEmpty(),
            seasonIndex = dl.seasonIndex
        )
        res = r
        bvid = if (isQuark) fileId else nb
        pageIndex = hitPg.coerceIn(1, pages.size)
        appliedRemoteLinkSentAt = dl.sentAt
        PlayBridge.result = r
        PlayBridge.page = pageIndex
        clearCommentOverlay()
        if (!sameFileReload) firstGlobalApplied = false
        suppressReport = true
        val wasWaiting = !sameFileReload && waitingForSource
        // 切 P / 换源跟随（本机已有片源在播）：起播只认房主进度，不用房间最长进度/旧集残留。
        // 进房首次跟随（oldRes==null 或 waitingForSource）保持 expectedRoomPosMs 不动，避免影响进房对齐。
        val isPartSwitch = oldRes != null && !wasWaiting
        val rawStartMs = when {
            sameFileReload -> posMs
            isPartSwitch -> {
                PlayBridge.markSourceSwitch()
                PlayBridge.expectedOwnerPosMs()
            }
            else -> PlayBridge.expectedRoomPosMs()
        }
        val followStartMs = if (r.durationSec > 0 && rawStartMs >= r.durationSec * 1000L - 1000L) 0L else rawStartMs
        val autoPlay = if (sameFileReload) (!pauseFlag && !pausedByUser) else !wasWaiting
        fileLog("followRemoteFile via direct link startPos=$followStartMs preview=$wasWaiting sameFile=$sameFileReload res=${dl.resolution}")
        applyResult(r, autoPlay = autoPlay, startPosMs = followStartMs, previewPause = wasWaiting)
        suppressReport = false
        try {
            LocalStore.upsertRoom(
                this@PlayerActivity,
                LocalStore.RoomEntry(room, r.title, r.bvid, 1, System.currentTimeMillis())
            )
        } catch (_: Exception) {
        }
        if (sameFileReload) {
            toast("房主已切换画质：${if (dl.resolution == "raw") "原文件" else QuarkParser.resolutionLabel(dl.resolution)}")
        } else {
            toast(if (wasWaiting) "已跟随房主直链：${r.title}" else "已跟随房主直链")
        }
        if (followingFile == fileId) followingFile = ""
    }

    /** 跟随房间其他成员（房主）切源：bili|cid 或 quark|fid；fromList=true 表示来自 List 全量快照 */
    private fun followRemoteFile(fileId: String, fromList: Boolean = false) {
        val isQuark = fileId.startsWith("quark|")
        if (!fileId.startsWith("bili|") && !isQuark) return
        if (fileId == PlayBridge.currentFileId || fileId == followingFile) return
        // 刚换源(主动发布或跟随)后 4 秒内：忽略 List 快照里其他成员尚未刷新过来的旧片源，
        // 避免新旧片源来回跳；Set.file 主动切换（fromList=false）立即接受
        if (fromList && PlayBridge.currentFileId.isNotEmpty() &&
            System.currentTimeMillis() - lastSourceSwitchAt < 4000L) {
            fileLog("ignore stale list file during switch window: $fileId cur=${PlayBridge.currentFileId}")
            return
        }
        val parts = fileId.split("|")
        val nb = parts.getOrNull(1).orEmpty()
        val cid = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        if (nb.isEmpty()) return
        followingFile = fileId
        if (isQuark) {
            // 夸克私有文件成员无法各自解析（拿不到房主账号 Cookie），只能等房主直链下发
            val cached = PlayBridge.directLink
            if (cached != null && cached.fileId == fileId && cached.fresh()) {
                applyRemoteDirectLink(cached, fileId)
                return
            }
            val selfCookie = LocalStore.quarkCookie(this)
            val canSelfRestore = QuarkParser.hasLoginFields(selfCookie)
            uiScope.launch {
                for (i in 0..49) {
                    kotlinx.coroutines.delay(100)
                    val dl = PlayBridge.directLink
                    if (dl != null && dl.fileId == fileId && dl.fresh()) {
                        applyRemoteDirectLink(dl, fileId)
                        return@launch
                    }
                    if (followingFile != fileId) return@launch
                    // 房主重进且房间 List 仍残留该片源时不会有别的成员下发直链：等 1.5s 后用本机 Cookie 自取链并重新发布
                    if (i == 14 && canSelfRestore) {
                        restoreQuarkAsPublisher(fileId, PlayBridge.expectedRoomPosMs(), fallbackWait = false)
                        return@launch
                    }
                }
                if (followingFile == fileId) {
                    // 不立刻清空 followingFile：晚到的房主直链由 onRemoteDirectLink 兜底起播
                    toast("等待房主下发夸克播放链接…（需房主在线且片源已开始播放）")
                }
            }
            return
        }
        // 优先用房主已解析并探测可达的直链，免各自解析（成员卡顿主因）
        val cached = PlayBridge.directLink
        if (LocalStore.shareDirectLink(this) && cached != null && cached.fileId == fileId && cached.fresh()) {
            applyRemoteDirectLink(cached, fileId)
            return
        }
        // 房主直链分片可能稍晚于 Set.file 到达（尤其新成员补发场景）：短暂等待 ~600ms 让直链先就位
        if (LocalStore.shareDirectLink(this)) {
            uiScope.launch {
                for (i in 0..5) {
                    kotlinx.coroutines.delay(100)
                    val dl = PlayBridge.directLink
                    if (dl != null && dl.fileId == fileId && dl.fresh()) {
                        applyRemoteDirectLink(dl, fileId)
                        return@launch
                    }
                    if (followingFile != fileId) return@launch
                }
                followRemoteFileParse(fileId, nb, cid)
            }
            return
        }
        followRemoteFileParse(fileId, nb, cid)
    }

    /** 无房主直链可用时：各自解析（兼容旧版房主 / 直链过期 / 关闭代取链） */
    private fun followRemoteFileParse(fileId: String, nb: String, cid: Long) {
        if (fileId == PlayBridge.currentFileId || followingFile != fileId) return
        toast("房主切换了片源，正在跟随…")
        val cookie = BiliLogin.getCookie(this)
        val maxQn = BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this), BiliLogin.isVip(this))
        val wantQn = minOf(currentQn, maxQn)
        uiScope.launch {
            try {
                val oldRes = res
                var r: BiliParser.Result
                var pg = 1
                val reuse = if (cid != 0L && oldRes != null && oldRes.bvid == nb && oldRes.pages.isNotEmpty())
                    oldRes.pages.firstOrNull { it.cid == cid } else null
                if (reuse != null) {
                    // 本机已有同视频完整 pages：直接按 cid 切到对应分P，只请求 playurl（更快更稳）
                    pg = reuse.page
                    r = withContext(Dispatchers.IO) {
                        BiliParser.parsePage(nb, reuse, oldRes!!.pages, oldRes.title, wantQn, cookie, maxQn, oldRes.cover, oldRes.owner)
                    }
                } else {
                    r = withContext(Dispatchers.IO) { BiliParser.parse(nb, 1, wantQn, cookie, maxQn) }
                    if (cid != 0L && r.cid != cid) {
                        val hit = r.pages.firstOrNull { it.cid == cid }
                        if (hit != null) {
                            pg = hit.page
                            val rr = r
                            r = withContext(Dispatchers.IO) {
                                BiliParser.parsePage(nb, hit, rr.pages, rr.title, wantQn, cookie, maxQn, rr.cover, rr.owner)
                            }
                        }
                    }
                }
                res = r
                bvid = r.bvid
                pageIndex = pg.coerceIn(1, r.pages.size)
                PlayBridge.result = r
                PlayBridge.page = pageIndex
                // 跟随换源：同样清空上一视频的评论气泡与历史记录
                clearCommentOverlay()
                firstGlobalApplied = false
                suppressReport = true
                val wasWaiting = waitingForSource
                // 成员跟随时直接从房间当前进度起播（房主还没播时是 0）：
                // 不再「先从 0 加载 → 首次同步对齐再 absolute+exact seek」，避免丢弃已缓冲数据、
                // 重新向 CDN 发起中段 range 请求造成进房必卡一段。
                // 切 P / 换源跟随（本机已有片源在播）只认房主进度，避免旧集残留进度套到新集；
                // 进房首次跟随（oldRes==null 或 waitingForSource）仍用 expectedRoomPosMs 不动。
                val isPartSwitch = oldRes != null && !wasWaiting
                val rawStartMs = if (isPartSwitch) {
                    PlayBridge.markSourceSwitch()
                    PlayBridge.expectedOwnerPosMs()
                } else PlayBridge.expectedRoomPosMs()
                val followStartMs = if (r.durationSec > 0 && rawStartMs >= r.durationSec * 1000L - 1000L) 0L else rawStartMs
                if (followStartMs > 0L) fileLog("followRemoteFile startPos=$followStartMs preview=$wasWaiting")
                applyResult(r, autoPlay = !wasWaiting, startPosMs = followStartMs, previewPause = wasWaiting)
                suppressReport = false
                // 跟随房主片源后同步刷新首页「我的房间」标题
                try {
                    LocalStore.upsertRoom(
                        this@PlayerActivity,
                        LocalStore.RoomEntry(room, r.title, r.bvid, pageIndex, System.currentTimeMillis())
                    )
                } catch (_: Exception) {
                }
                toast(if (wasWaiting) "已跟随房主片源：${r.title}" else "已跟随房主片源")
            } catch (e: Exception) {
                suppressReport = false
                toast("跟随失败：${e.message}")
            } finally {
                if (followingFile == fileId) followingFile = ""
            }
        }
    }

    /** 退出播放界面：停止播放并回到上一级 */
    private fun startPlaybackKeep() {
        try {
            val i = Intent(this, PlaybackKeepService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
        } catch (e: Exception) {
            fileLog("startPlaybackKeep failed: ${e.message}")
        }
    }

    private fun stopPlaybackKeep() {
        try { stopService(Intent(this, PlaybackKeepService::class.java)) } catch (_: Exception) {}
    }

    private fun exitPlayer() {
        if (finishing) return
        // 房主退出 = 解散房间：先二次确认（可关），确认后广播 DESTROY 并立即销毁
        val owner = PlayBridge.roomOwner
        val amOwner = owner.isNotEmpty() && owner == myName && room.isNotEmpty()
        if (amOwner && LocalStore.ownerExitConfirm(this)) {
            IosAlert.show(
                this, "解散房间？",
                "你是房主，退出会立即销毁房间并让所有成员退出，之后无法再用该房间码重建。",
                positive = "解散房间", negative = "取消", destructive = true,
                onPositive = { doExitPlayerAsOwner() }
            )
            return
        }
        if (amOwner) doExitPlayerAsOwner() else doExitPlayer()
    }

    private var ownerExitPending = false
    private fun doExitPlayerAsOwner() {
        if (ownerExitPending) return
        ownerExitPending = true
        // 断连前广播房间销毁，成员收到后立即退房并标记销毁
        PlayBridge.syncSendRoomDestroy?.invoke(room)
        if (room.isNotEmpty()) LocalStore.destroyRoomNow(this, room)
        // DESTROY 是进 sendQueue 由 syncplay-tx 线程异步写出的；若立刻 doExitPlayer→leaveRoomFromPlayer→stop()，
        // stop() 会 sendQueue.clear() 把 DESTROY 清掉（成员收不到→房间不销毁）。
        // 延迟 250ms 让 TX 线程把 DESTROY 写进 socket 后再真正退出。
        handler.postDelayed({ doExitPlayer() }, 350)
    }

    private fun doExitPlayer() {
        if (finishing) return
        finishing = true
        cancelAutoNext()
        stopPlaybackKeep()
        // 退出前记下当前进度（重进房间续播）
        saveRoomProgress(force = true)
        // 退出房间：断开同步连接（否则同步线程持续上报 State 保活，服务器与房主端会一直显示本机在线）
        try {
            PlayBridge.playerOnLeaveRoom?.invoke()
        } catch (_: Exception) {
        }
        stopDanmakuFrames()
        // 结束观影会话：清空气泡缓存与历史评论状态
        clearCommentOverlay()
        try {
            synchronized(PlayBridge.chatHistory) { PlayBridge.chatHistory.clear() }
        } catch (_: Exception) {
        }
        handler.removeCallbacksAndMessages(null)
        try {
            mpvView.stop()
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && inPip) {
            finishAndRemoveTask()
            return
        }
        finish()
    }

    // ==================== 容错续播 ====================
    private fun recover(reason: String, targetPage: Int = 0) {
        val now = System.currentTimeMillis()
        if (now - lastRecoverAt < 1500) return
        lastRecoverAt = now
        recoverCount++
        val maxRecover = if (res?.isQuark == true) 5 else 3
        if (recoverCount > maxRecover) {
            // 普通重试耗尽前，先硬重建一次 mpv 内核：片尾反复 recover 后内核可能僵死
            //（loadfile 无任何响应、永远不 file-loaded，日志表现为 load timeout 循环），
            // 重建后再给一轮完整重试；仍失败才真正放弃。
            if (!mpvCoreRebuiltOnce) {
                mpvCoreRebuiltOnce = true
                recoverCount = 0
                fileLog("recover escalate: rebuild mpv core then retry")
                rebuildMpvCore()
            } else {
                fileLog("recover give up: $reason")
                showError("播放出错（$reason）\n（点此重试）")
                return
            }
        }
        val pos = posMs
        Log.d(TAG, "recover #$recoverCount reason=$reason pos=$pos")
        // 夸克私有文件不能走 BiliParser.parse：房主用本地 Cookie 重新取直链，成员提示房主重发
        if (res?.isQuark == true) {
            val cur = res ?: return
            val ck = LocalStore.quarkCookie(this)
            if (ck.isNotEmpty()) {
                uiScope.launch {
                    try {
                        val link = withContext(Dispatchers.IO) { QuarkParser.getDownloadUrl(ck, cur.sourceFid) }
                        val r = cur.copy(playUrl = link.url,
                            durationSec = if (link.durationSec > 0) link.durationSec else cur.durationSec,
                            httpCookie = link.cookie.ifEmpty { ck },
                            httpReferrer = QuarkParser.REFERER, httpUserAgent = QuarkParser.UA)
                        fileLog("recover: 夸克重新取链成功 ${link.resolution} ${if (link.isHls) "HLS" else "raw"}")
                        applyResult(r, autoPlay = true, startPosMs = pos)
                    } catch (e: Exception) {
                        fileLog("recover: 夸克重新取链失败 ${e.message}")
                        showError("夸克直链失效：${e.message}\n（点此重试）")
                    }
                }
            } else {
                showError("夸克播放链接失效，请房主重新下发\n（点此重试）")
            }
            return
        }
        // 房主下发的直链可能已过期/签名失效：清掉坏链，回退各自解析重新取链
        if (PlayBridge.directLink?.fileId == PlayBridge.currentFileId) {
            PlayBridge.directLink = null
            fileLog("recover: clear stale direct link, fallback to self parse")
        }
        // 切 P 解析卡住被看门狗打断时按目标 P 重解析，避免退回旧 P
        val page = if (targetPage > 0) targetPage else pageIndex
        val startPos = if (targetPage > 0) 0L else pos
        loadSource(page, startPosMs = startPos, autoPlay = true)
    }

    // ==================== 弹幕 ====================
    private fun loadDanmaku(r: BiliParser.Result) {
        if (danmakuCid == r.cid && danmakuView.itemCount > 0) return
        val cidChanged = danmakuCid != r.cid
        danmakuCid = r.cid
        if (cidChanged) danmakuTotal = -1
        danmakuView.clearItems()
        val cookie = BiliLogin.getCookie(this)
        uiScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { BiliDanmaku.fetch(r.cid, cookie) }
                if (danmakuCid == r.cid) {
                    danmakuTotal = items.size
                    danmakuMatchWarn = ""
                    danmakuView.setItems(items)
                    danmakuView.setPosition(posMs)
                    res?.let { if (it.cid == r.cid) updateInfoUi(it) }
                    fileLog("danmaku loaded cid=${r.cid} count=${items.size}")
                }
            } catch (e: Exception) {
                if (danmakuCid == r.cid) {
                    danmakuTotal = 0
                    res?.let { if (it.cid == r.cid) updateInfoUi(it) }
                }
                Log.d(TAG, "danmaku load failed: ${e.message}")
            }
        }
    }

    /** 夸克影视：按片名/集号自动匹配弹幕（缓存优先，否则各源自动匹配并择优） */
    private fun loadMatchedDanmaku(r: BiliParser.Result) {
        val title = r.title
        val pagePart = r.pages.getOrNull(pageIndex - 1)?.part.orEmpty()
        val key = "$title|$pageIndex|$pagePart"
        danmakuMatchKey = key
        val duration = r.durationSec
        val pg = pageIndex
        uiScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    // 夸克片源：与手动搜索页一致，沿父目录链找真片名当搜索词，避免 title 是
                    // 「夸克视频」/季目录/带噪声文件名时搜不出作品（缓存 key 仍用原 title）
                    var keywordOverride: String? = null
                    if (r.isQuark && !r.sourceFid.isNullOrEmpty()) {
                        val ck = r.httpCookie.ifEmpty { LocalStore.quarkCookie(this@PlayerActivity) }
                        val ctx = try {
                            DanmakuMatch.cleanKeyword(QuarkParser.showContext(ck, r.sourceFid))
                        } catch (_: Exception) { "" }
                        if (ctx.length >= 2) keywordOverride = ctx
                    }
                    DanmakuMatch.autoMatch(this@PlayerActivity, title, pagePart, pg, duration, keywordOverride)
                }
                if (danmakuMatchKey != key) return@launch
                if (result != null) {
                    applyMatchedItems(result.items, result.state, "${result.sourceName} · ${result.items.size} 条")
                    val warn = if (result.fromCache) null else DanmakuMatch.episodeMismatch(
                        pg, pagePart, title, result.state.episodeTitle)
                    danmakuMatchWarn = warn ?: ""
                    if (warn != null) toast(warn)
                } else {
                    danmakuMatchState = null
                    danmakuMatchLabel = "未找到匹配，请尝试手动搜索"
                    danmakuMatchWarn = ""
                    danmakuTotal = 0
                    res?.let { updateInfoUi(it) }
                }
            } catch (e: Exception) {
                if (danmakuMatchKey == key) {
                    danmakuMatchState = null
                    danmakuMatchLabel = "未找到匹配，请尝试手动搜索"
                    danmakuTotal = 0
                    res?.let { updateInfoUi(it) }
                }
                Log.d(TAG, "matched danmaku load failed: ${e.message}")
            }
        }
    }

    /** 把匹配到的弹幕应用到渲染层，并记住匹配状态与时间偏移 */
    private fun applyMatchedItems(raw: List<BiliDanmaku.Item>, st: LocalStore.DanmakuMatchState? = null, label: String? = null) {
        val offset = st?.offsetSec ?: 0
        danmakuMatchState = st
        danmakuMatchLabel = label ?: (st?.let { "${it.animeTitle} · ${it.episodeTitle}" } ?: "")
        danmakuMatchWarn = ""
        danmakuTotal = raw.size
        danmakuView.timeOffsetMs = offset * 1000L
        danmakuView.setItems(raw)
        danmakuView.setPosition(posMs)
        res?.let { updateInfoUi(it) }
        fileLog("danmaku matched count=${raw.size} offset=$offset label=$danmakuMatchLabel")
    }

    private var danmakuMatchKey: String = ""

    private val ticker = object : Runnable {
        override fun run() {
            val dur = effectiveDurationMs()
            if (!seekingByUser && fileLoaded) {
                seekBar.progress = ((posMs.toDouble() / dur) * 1000.0).toInt().coerceIn(0, 1000)
                tvTimeCur.text = fmt(posMs)
                tvTimeTotal.text = fmt(dur)
            } else {
                tvTimeCur.text = fmt(posMs)
                tvTimeTotal.text = fmt(dur)
            }
            // 画面比例跟随视频
            if (videoAspect > 0.0 && Math.abs(videoAspect - lastAppliedAspect) > 0.01) {
                lastAppliedAspect = videoAspect.toFloat()
                if (lastAppliedAspect > 0.2f) videoWrap.aspectRatio = lastAppliedAspect
            }
            updateBufferingUi()
            updateSubtitleUi()
            // 每 5 秒把本房间播放进度写到本地：退出/重进房间后可续播，不会重置进度条
            saveRoomProgress()
            val isQuark = res?.isQuark == true
            // 夸克私有文件多为 4K 大码率：首帧解码/取链更慢，且 v2/play 的部分转码是单文件 MP4，
            // moov 头可能高达几十 MB（Remux 4 小时片可达 90MB），读完头部才能 file-loaded，
            // 兜底阈值放到 120s，避免正在读头就被误判超时反复 recover（表现为切源后一直缓冲）。
            val loadTimeoutMs = if (isQuark) 120_000L else 22_000L
            val stallTimeoutMs = if (isQuark) 25_000L else 12_000L
            val cacheTimeoutMs = if (isQuark) 15_000L else 6_000L
            val blackTimeoutMs = if (isQuark) 10_000L else 3_000L
            // 切 P / 换源解析看门狗：长时间播放后 B 站风控/网络抖动可能让 parsePage/parse 卡住，
            // 一旦 loading 永久为 true，所有后续切 P 与 ticker 自愈都会被屏蔽（「长时间缓冲无法切换」）。
            // 超时强制解锁并自增 loadGen 作废在途回包，再触发 recover 重新解析，打破死锁。
            val parseWatchdogMs = if (isQuark) 40_000L else 20_000L
            if (loading && loadingStartAt > 0 && System.currentTimeMillis() - loadingStartAt > parseWatchdogMs) {
                val targetPage = pendingSwitchPage
                pendingSwitchPage = 0
                fileLog("parse watchdog fired after ${System.currentTimeMillis() - loadingStartAt}ms, targetPage=$targetPage, force unlock + recover")
                setLoading(false)
                loadGen++
                toast("切换/解析超时，正在重新加载…")
                recover("解析超时", targetPage = targetPage)
            }
            // 加载超时（仍未 file-loaded）：重新解析换节点
            if (!fileLoaded && !loading && loadStartAt > 0 &&
                System.currentTimeMillis() - loadStartAt > loadTimeoutMs
            ) {
                loadStartAt = System.currentTimeMillis()
                fileLog("load timeout, recover")
                recover("加载超时")
            }
            // 播放中画面无推进 → 重解析续播
            if (fileLoaded && !pauseFlag && !eofReached && lastPosAt > 0 &&
                System.currentTimeMillis() - lastPosAt > stallTimeoutMs
            ) {
                lastPosAt = System.currentTimeMillis()
                fileLog("stall detected pos=$posMs, recover")
                recover("画面卡住")
            }
            // 长时间缓冲（持续等数据）→ 重新解析换可用节点，而不是无限「缓冲中」
            if (pausedForCache && !pauseFlag && !eofReached && cachePauseAt > 0 &&
                System.currentTimeMillis() - cachePauseAt > cacheTimeoutMs
            ) {
                cachePauseAt = System.currentTimeMillis()
                fileLog("buffering too long (paused-for-cache), recover")
                recover("缓冲超时")
            }
            // 黑屏兜底：已 file-loaded 但仍没有有效视频画面（aspect 与解码宽高都为 0，
            // 常见于选到的 CDN 节点连不上视频流/只有音频）→ 立刻重解析（解析层会探测换可达节点）。
            // 4K 非标准 SAR 片 aspect 可能为 null，但 video-params/w 有值，说明画面已出，不能误杀。
            if (fileLoaded && !pauseFlag && !eofReached && fileLoadedAt > 0 &&
                System.currentTimeMillis() - fileLoadedAt > blackTimeoutMs
            ) {
                if (videoAspect > 0.0 || videoW > 0) {
                    blackRetries = 0
                } else if (hwdecCurrent.startsWith("mediacodec")) {
                    // 硬解仍无画面参数：记住该机型只能用软解，立即回退软解重试
                    fileLog("black screen with hwdec=$hwdecCurrent -> fallback soft decode")
                    uiPrefs?.edit()?.putBoolean("hwdec_soft_only", true)?.apply()
                    try {
                        MPVLib.setPropertyString("hwdec", "no")
                    } catch (_: Exception) {
                    }
                    hwdecCurrent = "no"
                    fileLoadedAt = System.currentTimeMillis()
                    recover("硬解无画面，切软解")
                } else if (blackRetries < 2) {
                    blackRetries++
                    fileLoadedAt = System.currentTimeMillis()
                    fileLog("black screen: no video params after load, retry=$blackRetries recover")
                    recover("无画面")
                }
            }
            handler.postDelayed(this, 300)
        }
    }

    private var bufferingVisible = false
    private var bufferingText = ""

    private fun updateBufferingUi() {
        val err = errorMessage
        if (err != null) {
            if (bufferingText != err) {
                tvBuffering.text = err
                bufferingText = err
            }
            tvBuffering.visibility = if (inPip) View.GONE else View.VISIBLE
            bufferingVisible = true
            return
        }
        val show = !inPip && (!fileLoaded || pausedForCache)
        if (show) {
            if (bufferingText != "缓冲中…") {
                tvBuffering.text = "缓冲中…"
                bufferingText = "缓冲中…"
            }
            tvBuffering.visibility = View.VISIBLE
            bufferingVisible = true
        } else if (bufferingVisible || tvBuffering.visibility != View.GONE) {
            // 之前漏置 bufferingVisible=true，导致加载时显示的「缓冲中…」永远不消失
            tvBuffering.visibility = View.GONE
            bufferingVisible = false
        }
    }

    // ==================== 弹幕帧驱动 ====================
    private val choreographer = Choreographer.getInstance()
    private var frameCallbackPosted = false

    private val danmakuFrame: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (danmakuOn && fileLoaded && !inPip) {
                danmakuView.setPosition(currentPlaybackPositionMs())
            }
            if (frameCallbackPosted) choreographer.postFrameCallback(this)
        }
    }

    private fun startDanmakuFrames() {
        if (frameCallbackPosted) return
        frameCallbackPosted = true
        choreographer.postFrameCallback(danmakuFrame)
    }

    private fun stopDanmakuFrames() {
        if (!frameCallbackPosted) return
        frameCallbackPosted = false
        choreographer.removeFrameCallback(danmakuFrame)
    }

    /** 当前播放进度（毫秒）：mpv time-pos 逐帧上报 + 本帧时钟插值，弹幕移动才平滑 */
    private fun currentPlaybackPositionMs(): Long {
        val base = posMs
        if (pauseFlag || pausedForCache || eofReached) return base
        val at = posAtClock
        if (at == 0L) return base
        val dt = (SystemClock.elapsedRealtime() - at).coerceIn(0L, 400L)
        return base + (dt * userSpeed).toLong()
    }

    override fun onResume() {
        super.onResume()
        // 首页房间页改了昵称后回到播放页：同步新昵称，保证自己的聊天/成员标记不串名
        val nn = PlayBridge.nickname.ifEmpty { LocalStore.nickname(this) }
        if (nn.isNotEmpty() && nn != myName) {
            myName = nn
            try {
                if (::chipUsers.isInitialized) refreshRoomUi()
            } catch (_: Exception) {
            }
        }
        startDanmakuFrames()
    }

    override fun onPause() {
        stopDanmakuFrames()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // 小窗（画中画）被关闭/划掉：自动停止播放并结束本次播放（展开回全屏不会走 onStop）
        if (inPip && !finishing) {
            fileLog("pip closed -> auto stop playback")
            inPip = false
            // P0：停报窗口。停播后不再上报 paused=true（之前停播过程仍每秒广播 paused=true，
            // 其他端会以为房间暂停、抑制起播），退出房间的断连由 doExitPlayer 完成
            suppressReport = true
            exitPlayer()
        }
    }

    // ==================== 控件显隐 ====================
    private val hideRunnable = Runnable { hideControls() }

    /** 字幕贴底：控制栏显示时上移避让，隐藏时贴视频底部。
     *  竖屏视频区只有 16:9（约 180dp），固定 118dp 会把字幕顶到画面中间，必须随控件显隐动态设。 */
    private fun updateSubtitleMargin() {
        if (!::tvSubtitle.isInitialized) return
        val lp = tvSubtitle.layoutParams as? FrameLayout.LayoutParams ?: return
        val margin = dp(if (controlsVisible) 96 else 20)
        if (lp.bottomMargin != margin) {
            lp.bottomMargin = margin
            tvSubtitle.layoutParams = lp
        }
    }

    private fun showControls(autoHide: Boolean = true) {
        if (inPip || finishing || screenLocked) return
        controlsVisible = true
        updateSubtitleMargin()
        controls.animate().cancel()
        controls.visibility = View.VISIBLE
        controls.animate().alpha(1f).setDuration(140).start()
        handler.removeCallbacks(hideRunnable)
        if (autoHide && fileLoaded && !pauseFlag) handler.postDelayed(hideRunnable, 3600)
    }

    private fun hideControls() {
        if (inPip || finishing || screenLocked) return
        // 面板/浮层打开期间冻结自动隐藏（修复间歇性触控失灵：控制层在指尖下消失）
        if (partsOverlay != null || fsHistoryOpen) {
            handler.removeCallbacks(hideRunnable)
            handler.postDelayed(hideRunnable, 3600)
            return
        }
        // 正在输入评论时点画面：先收起输入条与键盘
        if (fsComposerOpen) {
            fsComposerOpen = false
            hideSoftKeyboard()
            try { etFsComment.clearFocus() } catch (_: Exception) {}
            if (::fsCommentBar.isInitialized) fsCommentBar.visibility = View.GONE
            setComposerRowsHidden(false)
        }
        controlsVisible = false
        updateSubtitleMargin()
        controls.animate().cancel()
        controls.animate().alpha(0f).setDuration(180).withEndAction {
            if (!controlsVisible) controls.visibility = View.GONE
        }.start()
    }

    /** 锁定态下点一下屏幕才短暂显示解锁按钮，几秒后自动隐藏，避免常亮挡画面 */

    private val hideLockPillRunnable = Runnable {
        if (!screenLocked) return@Runnable
        lockPill.animate().cancel()
        lockPill.animate().alpha(0f).setDuration(200).withEndAction {
            if (screenLocked) lockPill.visibility = View.GONE
        }.start()
    }

    private fun peekLockPill() {
        handler.removeCallbacks(hideLockPillRunnable)
        lockPill.animate().cancel()
        lockPill.visibility = View.VISIBLE
        lockPill.alpha = 1f
        lockPill.bringToFront()
        handler.postDelayed(hideLockPillRunnable, 3000L)
    }

    private fun toggleControls() {
        if (screenLocked) {
            // 锁定期间点画面只短暂显示中央解锁按钮，不弹出控件、不触发其他播放操作
            peekLockPill()
            return
        }
        if (controlsVisible) hideControls() else showControls()
    }

    /** 锁定 / 解锁屏幕：锁定后隐藏全部控件，解锁按钮默认隐藏，点一下屏幕才短暂显示 */
    private fun setScreenLocked(lock: Boolean) {
        if (screenLocked == lock) return
        screenLocked = lock
        if (lock) {
            handler.removeCallbacks(hideRunnable)
            handler.removeCallbacks(hideLockPillRunnable)
            controls.animate().cancel()
            controls.visibility = View.GONE
            controlsVisible = false
            lockPill.animate().cancel()
            lockPill.visibility = View.GONE
        } else {
            handler.removeCallbacks(hideLockPillRunnable)
            lockPill.animate().cancel()
            lockPill.visibility = View.GONE
            showControls(autoHide = !pauseFlag)
        }
    }

    // ==================== 小窗（画中画） ====================
    /** 显式广播给静态 PipToggleReceiver：PiP/后台下点击 reliably 送达，不受动态注册时机影响 */
    private fun pipTogglePendingIntent(): PendingIntent {
        val i = Intent(PIP_ACTION_TOGGLE).setComponent(
            android.content.ComponentName(this, PipToggleReceiver::class.java))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return PendingIntent.getBroadcast(this, 0, i, flags)
    }

    /** 自绘大号实心圆形播放/暂停图标：填满 RemoteAction 槽位，比系统小图标醒目、易点 */
    private fun pipIconBitmap(paused: Boolean): Bitmap {
        val s = 144
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val r = s / 2f
        val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xD9000000.toInt()
            style = android.graphics.Paint.Style.FILL
        }
        val fg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.FILL
        }
        c.drawCircle(r, r, r - 4f, bg)
        if (paused) {
            // 播放三角（居中偏右一点视觉平衡）
            val path = android.graphics.Path()
            path.moveTo(s * 0.36f, s * 0.27f)
            path.lineTo(s * 0.74f, s * 0.50f)
            path.lineTo(s * 0.36f, s * 0.73f)
            path.close()
            c.drawPath(path, fg)
        } else {
            // 暂停双竖条
            val bw = s * 0.13f
            val bh = s * 0.44f
            val l = s * 0.31f
            val rr = s * 0.56f
            val top = (s - bh) / 2f
            c.drawRoundRect(l, top, l + bw, top + bh, 6f, 6f, fg)
            c.drawRoundRect(rr, top, rr + bw, top + bh, 6f, 6f, fg)
        }
        return bmp
    }

    /** 构建小窗控制区：大号暂停/播放按钮（图标随 pauseFlag 切换） */
    private fun pipPlayPauseAction(): RemoteAction {
        val paused = pauseFlag || !fileLoaded
        val icon = Icon.createWithBitmap(pipIconBitmap(paused))
        return RemoteAction(
            icon,
            if (paused) "播放" else "暂停",
            if (paused) "继续播放" else "暂停播放",
            pipTogglePendingIntent()
        )
    }

    /** 进入小窗后刷新按钮图标（播放/暂停切换时调用） */
    private fun updatePipActions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !inPip) return
        try {
            setPictureInPictureParams(PictureInPictureParams.Builder()
                .setActions(listOf(pipPlayPauseAction()))
                .build())
        } catch (_: Exception) {}
    }

    private fun enterPipMode(auto: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            if (!auto) toast("当前设备不支持小窗播放")
            return
        }
        try {
            val ar = if (videoAspect in 0.5..2.39) {
                Rational((videoAspect * 1000).toInt(), 1000)
            } else {
                val w = videoWrap.width
                val h = videoWrap.height
                if (w > 0 && h > 0 && w.toFloat() / h <= 2.39f && w.toFloat() / h >= 1f / 2.39f) {
                    Rational(w, h)
                } else Rational(16, 9)
            }
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(ar)
                .setActions(listOf(pipPlayPauseAction()))
                .build()
            val ok = enterPictureInPictureMode(params)
            if (!ok && !auto) toast("小窗启动失败，请检查系统设置")
        } catch (e: Exception) {
            if (!auto) toast("小窗启动失败：${e.message}")
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (fileLoaded && !pauseFlag && !finishing) enterPipMode(auto = true)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            handler.removeCallbacks(hideRunnable)
            controls.animate().cancel()
            controls.visibility = View.GONE
            controlsVisible = false
            tvBuffering.visibility = View.GONE
            bufferingVisible = false
            applyOrientationLayout()
        } else {
            applyOrientationLayout()
            if (screenLocked) {
                controls.visibility = View.GONE
                controls.alpha = 1f
                controlsVisible = false
                handler.removeCallbacks(hideLockPillRunnable)
                lockPill.visibility = View.GONE
            } else {
                controls.visibility = View.VISIBLE
                controls.alpha = 1f
                showControls()
            }
        }
    }

    /** 播放器已存在时再次拉起（切源 / 另一房间 / 等待片源）：刷新内容 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nb = intent.getStringExtra(EXTRA_BVID).orEmpty()
        val np = intent.getIntExtra(EXTRA_PAGE, 1)
        val nq = intent.getIntExtra(EXTRA_QN, currentQn)
        val nr = LocalStore.normRoom(intent.getStringExtra("room") ?: "")
        val wantWaiting = intent.getBooleanExtra(EXTRA_WAITING, false) || (nb.isEmpty() && nr.isNotEmpty())
        fileLog("onNewIntent nb=$nb room=$nr cur=$bvid waiting=$wantWaiting")
        if (nr.isNotEmpty() || room.isEmpty()) {
            room = nr
            PlayBridge.room = nr
        }
        currentQn = nq
        firstGlobalApplied = false
        syncSyncedOnce = false
        lastCorrectSeekAt = 0L
        chaseRateApplied = 0f
        entered = false
        if (wantWaiting) {
            // 无片源进房：停掉当前播放，切到「等待房主选片」状态
            bvid = ""
            res = null
            PlayBridge.result = null
            PlayBridge.currentFileId = ""
            fileLoaded = false
            loadGen++
            setLoading(false)
            try { mpvView.stop() } catch (_: Exception) {}
            clearCommentOverlay()
            refreshRoomUi()
            showWaitHint()
            return
        }
        if (nb.isEmpty()) return
        val pend = PlayBridge.result
        refreshRoomUi()
        if (pend != null && pend.bvid == nb) {
            res = pend
            bvid = nb
            pageIndex = np.coerceAtLeast(1)
            suppressReport = true
            applyResult(pend, autoPlay = true, startPosMs = savedResumePos(nb, pageIndex))
            suppressReport = false
        } else if (nb.isNotEmpty()) {
            bvid = nb
            pageIndex = np.coerceAtLeast(1)
            loadSource(pageIndex, startPosMs = savedResumePos(nb, pageIndex), autoPlay = true)
        }
    }

    override fun onBackPressed() {
        if (fsHistoryOpen) {
            closeFsHistory()
            return
        }
        if (fsComposerOpen) {
            closeFsCommentComposer()
            return
        }
        if (!lastOrientationPortrait && !inPip) {
            toggleFullscreen()
            return
        }
        exitPlayer()
    }

    override fun onDestroy() {
        finishing = true
        uiScope.cancel()
        PlayBridge.pipToggle = null
        PlayBridge.playerOnRoomDestroyed = null
        clearBubbles()
        PlayBridge.playerLocalState = null
        PlayBridge.playerOnGlobalState = null
        PlayBridge.playerOnRemoteFile = null
        PlayBridge.playerOnRestoreSource = null
        PlayBridge.playerOnUsers = null
        PlayBridge.playerOnRoomOwner = null
        PlayBridge.playerOnChat = null
        PlayBridge.playerOnSpeed = null
        PlayBridge.playerOnOwnerWaiting = null
        PlayBridge.playerOnDirectLink = null
        PlayBridge.playerOnRequestOwnerPlay = null
        PlayBridge.currentFileId = ""
        handler.removeCallbacksAndMessages(null)
        try {
            MPVLib.removeObserver(mpvObserver)
            MPVLib.removeLogObserver(mpvLog)
        } catch (_: Exception) {
        }
        try {
            mpvView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // ==================== 辅助 ====================
    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 写入调试日志文件（部分机型 logcat 不可用），便于排查问题 */
    private fun fileLog(msg: String) {
        Log.d(TAG, msg)
        try {
            val f = java.io.File(filesDir, "player.log")
            if (f.exists() && f.length() > 200_000) f.delete()
            f.appendText("${System.currentTimeMillis()} $msg\n")
        } catch (_: Exception) {
        }
    }

    private fun appendMpvLog(line: String) {
        try {
            val f = java.io.File(filesDir, "player.log")
            if (f.exists() && f.length() > 200_000) f.delete()
            f.appendText("${System.currentTimeMillis()} mpv $line\n")
        } catch (_: Exception) {
        }
    }

    // ==================== 播放器下方历史播放记录条 ====================

    private fun fmtHistDur(sec: Int): String {
        if (sec <= 0) return "B站"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        return if (h > 0) "${h}h ${m}m" else "${maxOf(1, m)}m"
    }

    private fun refreshHistoryStrip() {
        if (!::historyRow.isInitialized) return
        // 只显示当前房间播放过的内容（房间隔绝；单人房间码为空时只显示单人历史）
        val items = try { LocalStore.history(this, room) } catch (_: Exception) { emptyList() }
        historyRow.removeAllViews()
        if (items.isEmpty()) {
            if (::historyStrip.isInitialized) historyStrip.visibility = View.GONE
            return
        }
        val cardW = dp(158)
        val cardH = dp(92)
        items.take(15).forEach { e ->
            val card = buildHistoryStripCard(e, cardW, cardH)
            historyRow.addView(card, LinearLayout.LayoutParams(cardW, cardH).apply { rightMargin = dp(10) })
        }
        if (::historyStrip.isInitialized) {
            historyStrip.visibility = if (isPortraitNow()) View.VISIBLE else View.GONE
        }
    }

    private fun buildHistoryStripCard(e: LocalStore.HistoryEntry, w: Int, h: Int): View {
        val card = FrameLayout(this).apply {
            background = AppUi.rounded(this@PlayerActivity, AppUi.SURFACE2, 12)
            AppUi.applyRoundClip(this, 12)
            isClickable = true
            AppUi.pressable(this, 12)
            setOnClickListener { switchToHistory(e) }
        }
        card.addView(ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(AppUi.SURFACE3)
        }.also { CoverLoader.load(this, e.cover, it) })
        card.addView(View(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0x22000000, 0xD9000000.toInt())
            )
        })
        card.addView(AppUi.tv(this, fmtHistDur(e.durationSec), 10f, Color.WHITE, bold = true).apply {
            background = AppUi.rounded(this@PlayerActivity, 0x99000000.toInt(), 6)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = dp(6); leftMargin = dp(6)
            }
        })
        card.addView(AppUi.tv(this, e.title, 12f, Color.WHITE, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(4), dp(8), dp(7))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            }
        })
        // 当前播放中的片源高亮描边
        if (e.bvid.isNotBlank() && e.bvid == res?.bvid) {
            card.background = AppUi.rounded(this@PlayerActivity, AppUi.SURFACE2, 12, AppUi.PRIMARY, 2)
        }
        return card
    }

    /** 点击历史卡片：解析该历史视频并切换播放（房间内则同步给所有成员） */
    private fun switchToHistory(e: LocalStore.HistoryEntry) {
        if (e.bvid.isBlank()) return
        if (res?.bvid == e.bvid) { toast("已经在播放这个视频了"); return }
        toast("正在切回历史视频：${e.title}")
        uiScope.launch {
            try {
                val cookie = BiliLogin.getCookie(this@PlayerActivity)
                val maxQn = BiliParser.Quality.maxQn(BiliLogin.isLoggedIn(this@PlayerActivity), BiliLogin.isVip(this@PlayerActivity))
                val wantQn = minOf(currentQn, maxQn)
                val nr = withContext(Dispatchers.IO) { BiliParser.parse(e.bvid, 1, wantQn, cookie, maxQn) }
                try {
                    LocalStore.addHistory(this@PlayerActivity, LocalStore.HistoryEntry(
                        bvid = nr.bvid, title = nr.title, cover = nr.cover, owner = nr.owner,
                        durationSec = nr.durationSec, ts = System.currentTimeMillis(),
                        room = room
                    ))
                } catch (_: Exception) {}
                refreshHistoryStrip()
                switchSourceInRoom(nr, 1)
            } catch (ex: Exception) {
                toast("切换失败：${ex.message}")
            }
        }
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
    }
}

/**
 * 同步播放保活前台服务（4.1 配套）：进房播放期间常驻。
 * 没有它时，切后台/锁屏/小窗几十秒后系统就会冻结进程——Syncplay 连接被掐断
 * （房主掉线 → 成员端全屋等待）、本机 mpv 停播。持有 PARTIAL_WAKE_LOCK + 高性能 WiFi 锁，
 * 退出房间时由 PlayerActivity 停止。
 */
class PlaybackKeepService : android.app.Service() {
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                android.app.NotificationChannel("playback_keep", "同步播放", android.app.NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n: android.app.Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(this, "playback_keep")
                .setContentTitle("BiliSync 正在同步播放")
                .setContentText("保持连接中，退出房间后自动结束")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(this)
                .setContentTitle("BiliSync 正在同步播放")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
        }
        startForeground(20251231, n)
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "bilisync:playback").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bilisync:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
