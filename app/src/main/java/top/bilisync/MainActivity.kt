package top.bilisync.clean

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.ScrollingMovementMethod
import android.util.Log
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.gson.Gson
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 两个页面：
 *  - PAGE_HOME（竖屏）：粘贴 B 站链接 / 邀请链接、填房间码、账号登录、成员、聊天、日志
 *  - PAGE_PLAYER（横屏全屏）：视频 + 弹幕 + 沉浸式控件条（顶部返回/标题/画质/设置，底部信息/进度/上一P/退10/播放/进10/下一P/倍速/弹幕）
 */
/** 进程内共享的 Syncplay 连接（深链可能新建 MainActivity 实例，避免同名双连接抢房间） */
internal object SyncplayHolder {
    @Volatile
    var client: SyncplayClient? = null
    /** 当前活跃的 MainActivity（多实例时只有它负责断开连接与清理桥） */
    @Volatile
    var owner: MainActivity? = null
}

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    // SupervisorJob：单个协程失败不影响其余；onDestroy 统一 cancel，避免销毁后 IO 回到主线程继续
    // 操作已销毁 Activity / PlayBridge / 新建脱离管理的 Syncplay 连接（内存泄漏 + 幽灵成员）
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var player: ExoPlayer? = null
    private var syncClient: SyncplayClient?
        get() = SyncplayHolder.client
        set(v) { SyncplayHolder.client = v }
    private var myName = "观众"
    private var applyingRemote = false
    private var manualSeek = false
    private var videoDurationMs = 1L
    private var pageIndex = 1
    private var currentResult: BiliParser.Result? = null
    private var currentQn = BiliParser.Quality.Q720
    private var currentRoom = ""
    private var loginQrJob: Job? = null
    private var inviteHandled = false

    // 页面 / 控件状态
    private var currentPage = PAGE_HOME
    private var danmakuOn = true
    private var danmakuCid = -1L
    private var danmakuLoopActive = false
    private var controlsVisible = true
    private var controlsLocked = false

    // 播放器状态
    private var syncEnabled = true
    private var userSpeed = 1.0f
    private var pausedByUser = false
    private var recoverFailures = 0
    private var lastRecoverAt = 0L
    private var bufferingSince = 0L
    private var lastRemoteApplyAt = 0L
    private var seekingByUser = false

    // 根布局
    private lateinit var rootFrame: FrameLayout
    private lateinit var contentRoot: LinearLayout
    private lateinit var playerRoot: FrameLayout

    // 播放页视图
    private lateinit var videoWrap: AspectFrameLayout
    private lateinit var videoView: TextureView
    private lateinit var danmakuView: DanmakuView
    private lateinit var videoPlaceholder: TextView
    private lateinit var tapLayer: View
    private lateinit var controlsLayer: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var btnPlayerBack: PlayerIconView
    private lateinit var btnPlayerMore: PlayerIconView
    private lateinit var btnPip: PlayerIconView
    private lateinit var btnLock: PlayerIconView
    private lateinit var tvPTitle: TextView
    private lateinit var tvPSub: TextView
    private lateinit var tvPInfoTitle: TextView
    private lateinit var tvPInfoSub: TextView
    private lateinit var tvTimeCur: TextView
    private lateinit var tvTimeTotal: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlay: PlayerIconView
    private lateinit var btnBack10: PlayerIconView
    private lateinit var btnFwd10: PlayerIconView
    private lateinit var btnPrevP: PlayerIconView
    private lateinit var btnNextP: PlayerIconView
    private lateinit var btnSpeed: TextView
    private lateinit var btnDanmaku: PlayerIconView
    private lateinit var tvQualityBadge: TextView

    // 首页（房间 / 片源）
    private lateinit var homeHost: FrameLayout
    private lateinit var roomsScroll: ScrollView
    private lateinit var sourcesScroll: ScrollView
    private var currentHomeTab = TAB_ROOMS
    private var homeTopInset = 0
    private lateinit var topNav: TopNav3
    private lateinit var navBackdrop: View
    private lateinit var meScroll: ScrollView
    private lateinit var roomsListContainer: LinearLayout
    private lateinit var etRoom: EditText
    private lateinit var btnJoinRoom: TextView
    private lateinit var tvNickname: TextView
    private lateinit var tvSyncServer: TextView
    private lateinit var tvShareLink: TextView
    private lateinit var etUrl: EditText
    private lateinit var btnParse: TextView
    private lateinit var qualitySeg: SegmentedControl
    private lateinit var qualitySegContainer: FrameLayout
    private lateinit var tvAccountTitle: TextView
    private lateinit var tvAccountSub: TextView
    private lateinit var tvQuarkTitle: TextView
    private lateinit var tvQuarkSub: TextView
    private lateinit var btnAccountAction: TextView
    private lateinit var tvInfo: TextView
    private lateinit var tvPage: TextView
    private lateinit var sourceResultBox: LinearLayout
    private lateinit var ivSourceCover: ImageView
    private lateinit var tvSourceTitle: TextView
    private lateinit var tvSourceMeta: TextView
    private lateinit var pagesRow: LinearLayout
    private lateinit var btnEnterPlayer: TextView
    private lateinit var historyGridLink: LinearLayout
    private lateinit var historyGridAll: LinearLayout
    private lateinit var sourcesLinkSection: LinearLayout
    private lateinit var sourcesHistorySection: LinearLayout
    private lateinit var chipLink: TextView
    private lateinit var chipHistory: TextView
    private var sourcesTab = 0
    private var bottomInset = 0
    private var lastRemoteFile = ""
    private var playingBvid = ""
    /** 房主昵称：创建者=自己，成员由 SYNCOWNER 广播得知 */
    private var roomOwnerName = ""
    private val isOwner: Boolean get() = roomOwnerName.isNotEmpty() && roomOwnerName == myName
    // 房间上次片源回退：进房后服务器 List 无人在播时用它恢复播放
    private var roomFallbackBvid = ""
    private var roomFallbackPage = 1
    private var roomFallbackTried = false

    // 聊天 / 成员弹层
    private var chatDialog: android.app.Dialog? = null
    private lateinit var chipUsers: FlowChipLayout
    private lateinit var tvHint: TextView
    private lateinit var chatContainer: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var etChat: EditText
    private lateinit var etNickname: EditText
    private lateinit var tvStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppUi.applyTheme(this)
        DanmakuManifest.loadInitial(this)
        applyHomeSystemUi()
        myName = currentNickname()
        // 处理上次未到期的房间销毁（5 分钟无人的空房间）
        LocalStore.processPendingDestroy(this)
        handler.post { armDestroyTimer() }
        // 同步桥：播放器（PlayerActivity）通过 PlayBridge 读取/上报房间同步状态
        PlayBridge.nickname = myName
        PlayBridge.syncEnabledQuery = { syncEnabled }
        PlayBridge.syncToggle = {
            toggleSyncMode()
            syncEnabled
        }
        // 播放页退出 = 退出房间：断开同步连接，房间成员列表立刻少掉本机
        PlayBridge.playerOnLeaveRoom = { leaveRoomFromPlayer() }
        buildUi()
        initPlayer()
        refreshAccountUi()
        log("就绪 · 开个房间或输入房间码加入；同步服务器 ${LocalStore.syncHost(this)}:${LocalStore.SYNC_PORT}")
        handleInviteIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        inviteHandled = false
        handleInviteIntent(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (currentPage == PAGE_PLAYER) applyPlayerSystemUi()
        else applyHomeSystemUi()
    }

    override fun onResume() {
        super.onResume()
        SyncplayHolder.owner = this
    }

    override fun onPause() {
        super.onPause()
        // 退到播放页/后台时，确保主页遗留 ExoPlayer 不会再出声
        stopLegacyPlayer()
    }

    private fun dp(v: Int) = IosUi.dp(this, v)

    // ============ 系统栏 ============
    private fun applyHomeSystemUi() {
        window.statusBarColor = AppUi.BG
        window.navigationBarColor = AppUi.BG
        window.decorView.systemUiVisibility = 0
    }

    private fun applyPlayerSystemUi() {
        window.statusBarColor = Color.BLACK
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    // ============ UI 构建 ============
    private fun buildUi() {
        rootFrame = FrameLayout(this).apply { setBackgroundColor(AppUi.BG) }

        homeHost = FrameLayout(this)
        rootFrame.addView(homeHost, MATCH_PARENT, MATCH_PARENT)
        buildHomeTabs()
        refreshQuarkRow()

        // ---- 播放页 ----
        playerRoot = buildPlayerPage()
        playerRoot.visibility = View.GONE
        rootFrame.addView(playerRoot, MATCH_PARENT, MATCH_PARENT)

        buildChatDialog()
        setContentView(rootFrame)

        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            applyHomeInsets(top, bottom)
            insets
        }
        rootFrame.post { rootFrame.requestApplyInsets() }
    }

    private fun applyHomeInsets(top: Int, bottom: Int) {
        homeTopInset = top
        if (::navBackdrop.isInitialized) {
            navBackdrop.layoutParams = (navBackdrop.layoutParams as FrameLayout.LayoutParams).apply {
                height = top + dp(74)
            }
        }
        // 顶部导航悬浮：页面顶部让出 状态栏 + 导航高度；底部无悬浮条
        if (::roomsScroll.isInitialized) roomsScroll.setPadding(0, top + dp(74), 0, dp(24) + bottom)
        if (::sourcesScroll.isInitialized) sourcesScroll.setPadding(0, top + dp(74), 0, dp(24) + bottom)
        if (::meScroll.isInitialized) meScroll.setPadding(0, top + dp(74), 0, dp(24) + bottom)
        if (::topNav.isInitialized) {
            val lp = topNav.layoutParams as? FrameLayout.LayoutParams ?: return
            val want = dp(10) + top
            if (lp.topMargin != want) {
                lp.topMargin = want
                topNav.layoutParams = lp
            }
        }
    }

    /**
     * 就地换肤：旧界面截图覆盖 → 应用新主题并原地重建视图 → 旧图淡出。
     * 不 recreate、不回主页、Tab 与滚动状态原地保留，过渡为 280ms 减速淡出。
     */
    private fun switchThemeAnimated(mode: Int) {
        LocalStore.setThemeMode(this, mode)
        val snap = try {
            val bmp = android.graphics.Bitmap.createBitmap(
                rootFrame.width.coerceAtLeast(1), rootFrame.height.coerceAtLeast(1),
                android.graphics.Bitmap.Config.ARGB_8888
            )
            rootFrame.draw(android.graphics.Canvas(bmp))
            bmp
        } catch (_: Exception) { null }
        AppUi.applyTheme(this)
        val savedSourcesTab = sourcesTab
        buildUi()
        // buildUi 重建了 qualitySegContainer 与账号卡片：必须补刷账号 UI（画质分段控件唯一的
        // addView 入口就在 refreshAccountUi 里），否则切主题后画质选择器整块空白、账号错显未登录
        refreshAccountUi()
        // buildSourcesPage 末尾固定 selectSourcesChip(0)，恢复切主题前的片源子 tab
        selectSourcesChip(savedSourcesTab)
        switchHomeTab(currentHomeTab)
        if (snap != null) {
            val content = findViewById<ViewGroup>(android.R.id.content)
            val overlay = ImageView(this).apply {
                setImageBitmap(snap)
                scaleType = ImageView.ScaleType.FIT_XY
                isClickable = false
            }
            content.addView(overlay, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
            overlay.animate().alpha(0f).setDuration(280)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .withEndAction { (overlay.parent as? ViewGroup)?.removeView(overlay) }
                .start()
        }
    }

    private fun buildHomeTabs() {
        roomsScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        // 显式设置列表内容为 WRAP_CONTENT 高度，保证超过一屏（5 个房间）时可正常滚动到底部
        roomsScroll.addView(buildRoomsPage(), FrameLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        homeHost.addView(roomsScroll, MATCH_PARENT, MATCH_PARENT)

        sourcesScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
        }
        sourcesScroll.addView(buildSourcesPage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        homeHost.addView(sourcesScroll, MATCH_PARENT, MATCH_PARENT)

        meScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
        }
        meScroll.addView(buildMePage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        homeHost.addView(meScroll, MATCH_PARENT, MATCH_PARENT)

        // 顶栏背景条（B 站式滚动遮罩）：滚动时从透明渐变为实色 AppUi.BG，
        // 盖住从悬浮胶囊导航底下穿过的内容，避免标题/文字与导航重叠。
        navBackdrop = View(this).apply {
            setBackgroundColor(AppUi.BG)
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, homeTopInset + dp(74)).apply {
                gravity = Gravity.TOP
            }
        }
        homeHost.addView(navBackdrop)
        // 三个页面滚动时统一按滚动距离渐显顶栏背景（滑到标题栏区域即变实色）
        val onScroll = View.OnScrollChangeListener { _, _, scrollY, _, _ ->
            val threshold = dp(24).toFloat()
            navBackdrop.alpha = (scrollY.toFloat() / threshold).coerceIn(0f, 1f)
        }
        roomsScroll.setOnScrollChangeListener(onScroll)
        sourcesScroll.setOnScrollChangeListener(onScroll)
        meScroll.setOnScrollChangeListener(onScroll)

        // 顶部胶囊三 Tab：放映 / 片源库 / 我的（设计图 §3）
        topNav = TopNav3(this, listOf("放映", "片源库", "我的")).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                leftMargin = dp(12)
                rightMargin = dp(12)
            }
            onTabSelected = { idx -> switchHomeTab(idx) }
        }
        homeHost.addView(topNav)
        topNav.select(TAB_ROOMS, notify = false)
    }

    private fun switchHomeTab(idx: Int) {
        currentHomeTab = idx
        if (!::roomsScroll.isInitialized) return
        roomsScroll.visibility = if (idx == TAB_ROOMS) View.VISIBLE else View.GONE
        sourcesScroll.visibility = if (idx == TAB_SOURCES) View.VISIBLE else View.GONE
        if (::meScroll.isInitialized) meScroll.visibility = if (idx == TAB_ME) View.VISIBLE else View.GONE
        // 新页淡入 + 8dp 上移（Apple 流体：短弹簧、从当前值起播），此前是硬切
        val shown: View? = when (idx) {
            TAB_ROOMS -> roomsScroll
            TAB_SOURCES -> sourcesScroll
            else -> if (::meScroll.isInitialized) meScroll else null
        }
        shown?.let {
            it.animate().cancel()
            it.alpha = 0f
            it.translationY = dp(8).toFloat()
            it.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(Ios.SPRING).start()
        }
        if (::topNav.isInitialized) topNav.select(idx, notify = false)
        if (idx == TAB_SOURCES) refreshHistory()
        if (idx == TAB_ME) checkForUpdates(manual = false)
    }

    /** 我的页：承载原设置面板全部条目（昵称/同步/代取链/房主确认/账号） */
    private fun buildMePage(): LinearLayout {
        // 统一左边缘：root 左右 dp(16)，卡片内边距交给各行自己的 dp(16) 缩进，
        // 分组标题/说明文字/分段控件统一缩进 dp(16)，全部文字左边缘落在同一条竖线上
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        val inset = dp(16)

        fun card(block: (LinearLayout) -> Unit): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 20)
                setPadding(0, dp(6), 0, dp(6))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(16)
                }
            }.also(block)

        fun label(t: String) = AppUi.tv(this, t, 13f, AppUi.TEXT2).apply {
            setPadding(inset, 0, 0, dp(8))
        }
        // 设置项字号统一放大一档：标题 15 / 副标题 12.5 / 值 14
        fun meRow(
            title: String,
            value: String? = null,
            subtitle: String? = null,
            chevron: Boolean = false,
            trailing: View? = null,
            titleColor: Int? = null,
            leading: View? = null,
            onClick: (() -> Unit)? = null
        ) = Ios.row(this, title, value = value, subtitle = subtitle, chevron = chevron,
            trailing = trailing, titleColor = titleColor, leading = leading, onClick = onClick,
            titleSize = 15f, subtitleSize = 12.5f, valueSize = 14f)

        root.addView(label("外观"))
        root.addView(card { c ->
            val seg = SegmentedControl(this, listOf(0 to "跟随系统", 1 to "深色", 2 to "浅色"), 13.5f).apply {
                select(LocalStore.themeMode(this@MainActivity), notify = false)
                onSelect = { _, mode ->
                    switchThemeAnimated(mode)
                }
            }
            c.addView(seg, LinearLayout.LayoutParams(MATCH_PARENT, dp(42)).apply {
                leftMargin = inset; rightMargin = inset
            })
        })

        root.addView(label("视频播放"))
        root.addView(card { c ->
            c.addView(meRow("视频解码",
                value = if (softDecodeOnly()) "软解" else "硬解·拷贝",
                chevron = true,
                onClick = { showDecodePicker() }))
            c.addView(AppUi.tv(this, "画面花屏 / 黑屏 / 卡顿可切软解，兼容性更好", 12.5f, AppUi.TEXT3).apply {
                setPadding(inset, dp(4), inset, dp(10))
            })
        })

        root.addView(label("弹幕"))
        root.addView(card { c ->
            Ios.addRow(c, meRow("弹幕源",
                subtitle = "${LocalStore.enabledDanmakuSourceCount(this)} 个弹幕源 · 夸克影视匹配弹幕",
                chevron = true,
                onClick = { showDanmakuSourcesSheet() }))
            val blockWords = LocalStore.danmakuBlockWords(this).trim()
            val blockSummary = if (blockWords.isEmpty()) "未设置" else {
                val n = BiliDanmaku.parseBlockWords(blockWords).size
                "$n 个关键词"
            }
            Ios.addRow(c, meRow("屏蔽关键词",
                subtitle = blockSummary,
                chevron = true,
                onClick = { showBlockWordsSheet() }))
            val convertLabel = when (LocalStore.danmakuConvertMode(this)) {
                1 -> "转简体"
                2 -> "转繁体"
                else -> "不转换"
            }
            Ios.addRow(c, meRow("中文简繁转换",
                value = convertLabel,
                chevron = true,
                onClick = { showConvertPicker() }))
        })

        root.addView(label("个人"))
        root.addView(card { c ->
            c.addView(meRow("昵称",
                value = LocalStore.nickname(this).ifEmpty { myName },
                chevron = true,
                onClick = { showNicknameDialog() }))
        })

        root.addView(label("同步与房间"))
        root.addView(card { c ->
            Ios.addRow(c, meRow("同步服务器",
                value = LocalStore.syncHost(this),
                chevron = true,
                onClick = { showSyncServerDialog() }))
            val linkSwitch = IosSwitch(this).apply {
                setChecked(LocalStore.shareDirectLink(this@MainActivity))
                onChanged = { on ->
                    LocalStore.setShareDirectLink(this@MainActivity, on)
                    Toast.makeText(this@MainActivity, if (on) "已开启，可复制房链接" else "已关闭，成员只能房码加入", Toast.LENGTH_SHORT).show()
                }
            }
            Ios.addRow(c, meRow("房主代取链接下发", subtitle = "成员可直接加入或复制探针地址",
                trailing = linkSwitch))
            val exitSwitch = IosSwitch(this).apply {
                setChecked(LocalStore.ownerExitConfirm(this@MainActivity))
                onChanged = { on ->
                    LocalStore.setOwnerExitConfirm(this@MainActivity, on)
                    Toast.makeText(this@MainActivity, if (on) "已开启，房主退出需确认" else "已关闭，房主退出不确认", Toast.LENGTH_SHORT).show()
                }
            }
            Ios.addRow(c, meRow("房主退出二次确认", subtitle = "点后房间解散提示",
                trailing = exitSwitch))
            val pinSwitch = IosSwitch(this).apply {
                setChecked(LocalStore.requirePin(this@MainActivity))
                onChanged = { on ->
                    LocalStore.setRequirePin(this@MainActivity, on)
                    Toast.makeText(this@MainActivity,
                        if (on) "已开启，新建房间自动生成 4 位进房码" else "已关闭，新建房间无需进房码（老房间仍保留原 PIN）",
                        Toast.LENGTH_SHORT).show()
                }
            }
            Ios.addRow(c, meRow("进房密码（二重验证）", subtitle = "新建房间自动生成 4 位进房码，邀请链接自动带上",
                trailing = pinSwitch))
            c.addView(AppUi.tv(this, "房主离开时房间会解散并通知所有成员一起退出", 12.5f, AppUi.TEXT3).apply {
                setPadding(inset, dp(4), inset, dp(10))
            })
        })

        root.addView(label("账号"))
        root.addView(card { c ->
            val logged = BiliLogin.isLoggedIn(this)
            Ios.addRow(c, meRow(BiliLogin.getUname(this).ifEmpty { "B 站账号" },
                subtitle = if (logged) (if (BiliLogin.isVip(this)) "大会员 · 可观看 1080P+ / 4K" else "普通账号 · 最高 1080P") else "未登录 · 最高 720P",
                value = if (logged) "退出登录" else "扫码登录",
                titleColor = if (logged) Ios.RED else Ios.BLUE,
                onClick = { onAccountAction() }))
            Ios.addRow(c, meRow("夸克网盘",
                subtitle = if (LocalStore.quarkCookie(this).isNotEmpty()) "Cookie 已配置 · 可播放网盘片源" else "未配置 Cookie · 配置后可播网盘片源",
                value = "打开",
                chevron = true,
                onClick = { showQuarkBrowser() }))
        })

        root.addView(label("反馈与更新"))
        root.addView(card { c ->
            Ios.addRow(c, meRow("日志反馈码",
                subtitle = "报 Bug 时一键复制，自动隐藏 Cookie 等敏感信息",
                value = "生成",
                chevron = true,
                onClick = { showFeedbackCodeSheet() }))
            Ios.addRow(c, meRow("检查更新",
                subtitle = "前往 GitHub 发布页查看最新版本",
                value = updateBadgeText(),
                chevron = true,
                onClick = { showUpdateSheet() }))
        })

        root.addView(AppUi.tv(this, "BiliSync Clean · v$APP_VERSION", 12f, AppUi.TEXT3).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(16))
        })
        return root
    }

    // ============ 反馈码 & 检测更新 ============

    /** 日志反馈码：机型/版本/环境 + 最近脱敏日志，报 Bug 时直接复制给开发者 */
    private fun buildFeedbackCode(): String {
        val sb = StringBuilder()
        sb.appendLine("【BiliSync 反馈码】")
        sb.appendLine("版本: $APP_VERSION (code 48)")
        sb.appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        sb.appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}")
        sb.appendLine("同步服: ${LocalStore.syncHost(this)}")
        sb.appendLine("账号: ${if (BiliLogin.isLoggedIn(this)) "已登录" else "未登录"}${if (BiliLogin.isVip(this)) "·大会员" else ""}")
        sb.appendLine("解码: ${if (softDecodeOnly()) "软解" else "硬解·拷贝"}")
        sb.appendLine("--- 最近日志(已脱敏) ---")
        val lines = ArrayList<String>()
        for (name in listOf("player.log", "main.log")) {
            val f = java.io.File(filesDir, name)
            if (f.exists()) {
                val tail = f.readLines().takeLast(40)
                for (l in tail) lines.add("$name: ${sanitizeLogLine(l)}")
            }
        }
        if (lines.isEmpty()) {
            sb.appendLine("(暂无日志文件)")
        } else {
            lines.takeLast(70).forEach { sb.appendLine(it) }
        }
        sb.appendLine("--- END ---")
        return sb.toString()
    }

    /** 脱敏：抹掉 Cookie / SESSDATA / 签名 / URL token 等敏感片段 */
    private fun sanitizeLogLine(raw: String): String {
        var s = raw
        val rules = listOf(
            Regex("(?i)(SESSDATA|bili_jct|DedeUserID|cookie|token|sign|auth_key|access_key|password|ptoken|stoken)[=:]\\s*[^&\\s,;\"]+") to "$1=***",
            Regex("https?://[^\\s\"]+") to "<URL>",
            Regex("\\b\\d{8,}\\b") to "<ID>"
        )
        for ((re, rep) in rules) s = re.replace(s, rep)
        if (s.length > 240) s = s.substring(0, 240) + "…"
        return s
    }

    private fun showFeedbackCodeSheet() {
        val code = buildFeedbackCode()
        val sheet = IosSheet.create(this)
        sheet.largeTitle("日志反馈码", "报 Bug 时复制这段码发给开发者，已自动隐藏登录凭据与直链。")
        val card = sheet.section()
        val tv = TextView(this).apply {
            text = code
            textSize = 11f
            setTextColor(AppUi.TEXT1)
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            movementMethod = ScrollingMovementMethod()
            maxLines = 12
            isVerticalScrollBarEnabled = true
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE2, 12)
        }
        Ios.addRow(card, tv, 0)
        sheet.gap(16)
        val actions = sheet.section()
        Ios.addRow(actions, Ios.cardTextButton(this, "复制反馈码") {
            copyToClipboard(code)
            Toast.makeText(this, "反馈码已复制", Toast.LENGTH_SHORT).show()
        })
        Ios.addRow(actions, Ios.cardTextButton(this, "分享…") {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, code)
            }
            startActivity(Intent.createChooser(share, "分享反馈码"))
        })
        sheet.footer("反馈码只包含设备信息与最近日志片段，不含播放链接、Cookie 或密码。")
        sheet.show()
    }

    /** 版本比较：返回 >0 表示远端更新 */
    private fun compareVersion(remote: String, local: String): Int {
        fun nums(s: String) = Regex("\\d+").findAll(s).map { it.value.toIntOrNull() ?: 0 }.take(3).toList()
        val a = nums(remote); val b = nums(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x - y
        }
        return 0
    }

    private fun updateBadgeText(): String {
        val tag = getSharedPreferences("bilisync_ui", MODE_PRIVATE).getString(UPDATE_LATEST_TAG, "").orEmpty()
        return when {
            tag.isEmpty() -> "v$APP_VERSION"
            compareVersion(tag, APP_VERSION) > 0 -> "发现新版本 $tag"
            else -> "已是最新"
        }
    }

    /** 自动检测更新：进入「我的」页时节流请求 GitHub Releases API */
    private fun checkForUpdates(manual: Boolean) {
        val sp = getSharedPreferences("bilisync_ui", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!manual && now - sp.getLong(UPDATE_CHECK_KEY, 0L) < 6 * 3600_000L) return
        sp.edit().putLong(UPDATE_CHECK_KEY, now).apply()
        uiScope.launch {
            val tag = withContext(Dispatchers.IO) {
                try {
                    val req = okhttp3.Request.Builder().url(LATEST_API)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "BiliSync-Android")
                        .build()
                    val resp = OkHttpClient.Builder()
                        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
                        .newCall(req).execute().use { r ->
                            if (!r.isSuccessful) return@withContext ""
                            r.body?.string().orEmpty()
                        }
                    val obj = Gson().fromJson(resp, Map::class.java)
                    (obj["tag_name"] as? String).orEmpty()
                } catch (_: Exception) {
                    ""
                }
            }
            if (tag.isEmpty()) {
                if (manual) Toast.makeText(this@MainActivity, "暂时无法获取版本信息（暂无发布或网络不可用）", Toast.LENGTH_SHORT).show()
                return@launch
            }
            sp.edit().putString(UPDATE_LATEST_TAG, tag).apply()
            val hasNew = compareVersion(tag, APP_VERSION) > 0
            if (manual) {
                Toast.makeText(this@MainActivity, if (hasNew) "发现新版本 $tag" else "已是最新版本 v$APP_VERSION", Toast.LENGTH_SHORT).show()
            } else if (hasNew) {
                Toast.makeText(this@MainActivity, "发现新版本 $tag，到「我的 → 检查更新」查看", Toast.LENGTH_SHORT).show()
            }
            if (::meScroll.isInitialized && meScroll.visibility == View.VISIBLE) {
                meScroll.removeAllViews()
                meScroll.addView(buildMePage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    private fun showUpdateSheet() {
        val tag = getSharedPreferences("bilisync_ui", MODE_PRIVATE).getString(UPDATE_LATEST_TAG, "").orEmpty()
        val hasNew = tag.isNotEmpty() && compareVersion(tag, APP_VERSION) > 0
        val sheet = IosSheet.create(this)
        sheet.largeTitle("检查更新", "当前版本 v$APP_VERSION")
        val card = sheet.section("版本信息")
        Ios.addRow(card, Ios.row(this, "当前版本", value = "v$APP_VERSION"))
        Ios.addRow(card, Ios.row(this, "最新版本", value = if (tag.isEmpty()) "检查中…" else tag))
        sheet.gap(16)
        val actions = sheet.section()
        Ios.addRow(actions, Ios.cardTextButton(this, "前往 GitHub 发布页") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL)))
            } catch (_: Exception) {
                Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show()
            }
            sheet.dismiss()
        })
        Ios.addRow(actions, Ios.cardTextButton(this, "重新检查") {
            sheet.dismiss()
            checkForUpdates(manual = true)
        })
        sheet.footer(if (hasNew) "发现新版本 $tag，可在发布页下载安装。" else "发布页可查看历史版本与更新说明。")
        sheet.show()
        checkForUpdates(manual = true)
    }

    /** 软解偏好（持久化，与播放器 hwdec_soft_only 共用一个 key） */
    private fun softDecodeOnly(): Boolean =
        getSharedPreferences("bilisync_ui", MODE_PRIVATE).getBoolean("hwdec_soft_only", false)

    /** 从播放器迁来的「视频设置 → 解码」入口：软解 / 硬解切换 */
    private fun showDecodePicker() {
        val soft = softDecodeOnly()
        IosActionSheet.show(
            this,
            title = "视频解码",
            message = "软解兼容性更好（花屏 / 黑屏时推荐）；硬解更省电流畅。下次打开视频生效。",
            actions = listOf(
                IosActionSheet.Action("硬解·拷贝（默认，流畅省电）") { setSoftDecode(false) },
                IosActionSheet.Action("软解（兼容性最好）") { setSoftDecode(true) }
            )
        )
    }

    private fun setSoftDecode(soft: Boolean) {
        getSharedPreferences("bilisync_ui", MODE_PRIVATE).edit()
            .putBoolean("hwdec_soft_only", soft).apply()
        MpvView.hwdecDefault = if (soft) "no" else "mediacodec-copy"
        Toast.makeText(this, if (soft) "已设为软解，下次打开视频生效" else "已设为硬解·拷贝，下次打开视频生效", Toast.LENGTH_SHORT).show()
        // 若「我的」页正在展示，重建以刷新右侧值
        if (::meScroll.isInitialized && meScroll.visibility == View.VISIBLE) {
            meScroll.removeAllViews()
            meScroll.addView(buildMePage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    // ============ 首页 · 房间 ============
    private fun topIcon(kind: String, onClick: () -> Unit): View = ImageView(this).apply {
        setImageDrawable(AppUi.icon(this@MainActivity, kind, AppUi.TEXT1, 24))
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) }
        setPadding(dp(10), dp(10), dp(10), dp(10))
        isClickable = true
        foreground = AppUi.rippleBorderless()
        setOnClickListener { onClick() }
    }

    private fun buildRoomsPage(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }


        // HeroCard
        val hero = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(148))
            background = HeroCardDrawable(AppUi.px(this@MainActivity, 24))
            clipChildren = false
        }
        hero.addView(HeroIllustration(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(128), dp(158)).apply {
                gravity = Gravity.END or Gravity.TOP
                topMargin = -dp(8)
                rightMargin = dp(4)
            }
        })
        val heroCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(102), dp(14))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        }
        heroCol.addView(AppUi.tv(this, "开房间", 19f, AppUi.TEXT1, bold = true))
        heroCol.addView(AppUi.tv(this, "分享房间码，和好友一起看", 12f, AppUi.TEXT2).apply {
            setPadding(0, dp(6), 0, 0)
        })
        heroCol.addView(AppUi.tv(this, "＋ 开房间", 13f, AppUi.ON_PRIMARY, bold = true).apply {
            gravity = Gravity.CENTER
            background = AppUi.rounded(this@MainActivity, AppUi.PRIMARY, 20)
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { topMargin = dp(12) }
            isClickable = true
            AppUi.pressable(this, 20)
            setOnClickListener { showCreateRoomSheet() }
        })
        hero.addView(heroCol)
        col.addView(hero)

        col.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10)) })

        // 房间码输入条
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 22)
            setPadding(dp(16), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(56))
        }
        codeRow.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "hash", AppUi.TEXT3, 18))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) }
        })
        etRoom = EditText(this).apply {
            hint = "输入房间码"
            setHintTextColor(AppUi.TEXT3)
            setTextColor(AppUi.TEXT1)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            isSingleLine = true
            includeFontPadding = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = updateJoinRoomButton()
            })
            setOnEditorActionListener { _, _, _ ->
                if (etRoom.text.toString().trim().isNotEmpty()) joinRoomFromInput()
                true
            }
        }
        codeRow.addView(etRoom)
        // 扫码/链接加入（原顶栏 scan 图标功能保留，入口移入房码条）
        codeRow.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "scan", AppUi.TEXT3, 20))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(4) }
            isClickable = true
            AppUi.pressable(this, 22)
            setOnClickListener { showJoinByLinkDialog() }
        })
        btnJoinRoom = TextView(this).apply {
            text = "加入"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = AppUi.semibold()
            setTextColor(AppUi.TEXT2)
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE3, 22)
            layoutParams = LinearLayout.LayoutParams(dp(86), dp(44))
            isClickable = true
            AppUi.pressable(this, 22)
            setOnClickListener { joinRoomFromInput() }
        }
        codeRow.addView(btnJoinRoom)
        col.addView(codeRow)
        updateJoinRoomButton()


        col.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(24)) })
        col.addView(AppUi.tv(this, "我的房间", 14f, AppUi.TEXT1, bold = true))
        col.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(8)) })
        roomsListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(roomsListContainer)
        refreshRooms()
        return col
    }

    private fun updateJoinRoomButton() {
        if (!::btnJoinRoom.isInitialized || !::etRoom.isInitialized) return
        val has = etRoom.text.toString().trim().isNotEmpty()
        btnJoinRoom.isEnabled = has
        btnJoinRoom.alpha = if (has) 1f else 0.45f
    }

    private fun buildEmptyRoomCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 18)
            setPadding(dp(16), 0, dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(84))
        }
        card.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "ticket", AppUi.ACCENT, 40))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        })
        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(48)).apply { leftMargin = dp(16); rightMargin = dp(12) }
            setBackgroundColor(0x1AFFFFFF)
        })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(AppUi.tv(this, "还没有房间", 15f, AppUi.TEXT1, bold = true))
        col.addView(AppUi.tv(this, "创建或加入的房间会出现在这里", 12f, AppUi.TEXT3).apply {
            setPadding(0, dp(4), 0, 0)
        })
        card.addView(col)
        return card
    }

    private fun refreshRooms() {
        if (!::roomsListContainer.isInitialized) return
        roomsListContainer.removeAllViews()
        roomsListContainer.isNestedScrollingEnabled = true
        val rooms = LocalStore.rooms(this)
        if (rooms.isEmpty()) {
            roomsListContainer.addView(buildEmptyRoomCard())
            if (::roomsScroll.isInitialized) roomsScroll.post { roomsScroll.requestLayout() }
            return
        }
        for (r in rooms) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 18)
                setPadding(dp(14), dp(12), dp(8), dp(12))
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
                isClickable = true
                AppUi.pressable(this, 18)
                setOnClickListener {
                    etRoom.setText(r.code)
                    // 点击房间记录一律「以房间当前在线片源为准」进房：
                    // 不能再拿本机记录里的旧 bvid 直接 startJoin（解析旧片源并 Set.file 会把它重新写回房间，
                    // 导致新用户/重进用户仍停在最老的片源）。本机记录只在房间确实为空时由
                    // onRoomListWithoutFile → restoreSourceAfterRejoin 作为回退恢复。
                    joinRoomWithoutSource(r.code)
                }
                setOnLongClickListener {
                    IosAlert.show(
                        this@MainActivity, "移除房间", "从「我的房间」移除 ${r.code}？\n不会解散房间，也不影响好友。",
                        positive = "移除", negative = "取消", destructive = true,
                        onPositive = { LocalStore.removeRoom(this@MainActivity, r.code); refreshRooms() }
                    )
                    true
                }
            }
            card.addView(ImageView(this).apply {
                setImageDrawable(AppUi.icon(this@MainActivity, "ticket", AppUi.PRIMARY, 24))
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(12); leftMargin = dp(2) }
            })
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(AppUi.tv(this, r.code, 16f, AppUi.TEXT1, bold = true).apply { letterSpacing = 0.06f })
            col.addView(AppUi.tv(this, r.title.ifBlank { "等待选片" }, 12f, AppUi.TEXT3).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), dp(6), 0)
            })
            card.addView(col)
            card.addView(AppUi.tv(this, "邀请", 13f, AppUi.ACTIVE_TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                background = AppUi.rounded(this@MainActivity, AppUi.SURFACE2, 14)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                isClickable = true
                AppUi.pressable(this, 14)
                setOnClickListener { showInviteDialog(r.code) }
            })
            card.addView(ImageView(this).apply {
                setImageDrawable(AppUi.icon(this@MainActivity, "chevronRight", 0xFF9A9AA8.toInt(), 18))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(4) }
            })
            roomsListContainer.addView(card)
        }
        // 房间数量变化后请求重新测量，确保列表可滚动到最后一个房间
        if (::roomsScroll.isInitialized) roomsScroll.post { roomsScroll.requestLayout() }
    }

    // ============ 首页 · 片源 ============
    private fun buildSourcesPage(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(56))
        }
        bar.addView(AppUi.tv(this, "片源", 20f, AppUi.TEXT1, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "search", AppUi.TEXT1, 24))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isClickable = true
            foreground = AppUi.rippleBorderless()
            setOnClickListener {
                selectSourcesChip(0)
                showKeyboard(etUrl)
            }
        })
        col.addView(bar)

        // FilterChips
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(12))
        }
        chipLink = buildChip("视频链接") { selectSourcesChip(0) }
        chipHistory = buildChip("播放历史") { selectSourcesChip(1) }
        chips.addView(chipLink)
        chips.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        chips.addView(chipHistory)
        col.addView(chips)

        // ---- 视频链接 section ----
        sourcesLinkSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE2, 22)
            setPadding(dp(14), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(56))
        }
        inputRow.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "link", AppUi.ACTIVE_TEXT, 18))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) }
        })
        etUrl = EditText(this).apply {
            hint = "粘贴 B 站链接 / BV 号 / 分享文案"
            setHintTextColor(AppUi.TEXT3)
            setTextColor(AppUi.TEXT1)
            textSize = 14f
            background = null
            isSingleLine = true
            includeFontPadding = false
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            setOnEditorActionListener { _, _, _ -> parseSource(); true }
        }
        inputRow.addView(etUrl)
        btnParse = TextView(this).apply {
            text = "解析"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = AppUi.semibold()
            setTextColor(AppUi.ON_PRIMARY)
            background = AppUi.rounded(this@MainActivity, AppUi.PRIMARY, 22)
            setPadding(dp(18), 0, dp(18), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
            isClickable = true
            AppUi.pressable(this, 22)
            setOnClickListener { parseSource() }
        }
        inputRow.addView(btnParse)
        sourcesLinkSection.addView(inputRow)

        // 账号 / 画质权限
        val accountRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 18)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
            isClickable = true
            AppUi.pressable(this, 18)
            setOnClickListener { onAccountAction() }
        }
        accountRow.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "person", AppUi.PRIMARY, 22))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(10) }
        })
        val accCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvAccountTitle = AppUi.tv(this, "未登录", 14f, AppUi.TEXT1, bold = true)
        tvAccountSub = AppUi.tv(this, "扫码登录可解锁 1080P", 11f, AppUi.TEXT3).apply { setPadding(0, dp(2), 0, 0) }
        accCol.addView(tvAccountTitle)
        accCol.addView(tvAccountSub)
        accountRow.addView(accCol)
        btnAccountAction = AppUi.tv(this, "扫码登录", 13f, AppUi.PRIMARY, bold = true).apply {
            setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        accountRow.addView(btnAccountAction)
        sourcesLinkSection.addView(accountRow)

        // 夸克网盘入口（填 Cookie 浏览「我的网盘」私有文件，会员账号满速取直链）
        val quarkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 18)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            isClickable = true
            AppUi.pressable(this, 18)
            setOnClickListener { showQuarkBrowser() }
        }
        quarkRow.addView(ImageView(this).apply {
            setImageDrawable(AppUi.icon(this@MainActivity, "link", AppUi.TEXT2, 22))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(10) }
        })
        val quarkCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvQuarkTitle = AppUi.tv(this, "夸克网盘", 14f, AppUi.TEXT1, bold = true)
        tvQuarkSub = AppUi.tv(this, "填 Cookie 浏览我的网盘 · 会员满速", 11f, AppUi.TEXT3).apply { setPadding(0, dp(2), 0, 0) }
        quarkCol.addView(tvQuarkTitle)
        quarkCol.addView(tvQuarkSub)
        quarkRow.addView(quarkCol)
        quarkRow.addView(AppUi.tv(this, "打开", 13f, 0xFF4A90FF.toInt(), bold = true).apply {
            setPadding(dp(10), dp(6), dp(6), dp(6))
        })
        sourcesLinkSection.addView(quarkRow)

        // 解析结果预览卡
        sourceResultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 20)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ivSourceCover = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(66))
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(AppUi.SURFACE3)
            AppUi.applyRoundClip(this, 12)
        }
        top.addView(ivSourceCover)
        val tcol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12) }
        }
        tvSourceTitle = AppUi.tv(this, "", 14f, AppUi.TEXT1, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSourceMeta = AppUi.tv(this, "", 12f, AppUi.TEXT3).apply {
            setPadding(0, dp(4), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tcol.addView(tvSourceTitle)
        tcol.addView(tvSourceMeta)
        top.addView(tcol)
        sourceResultBox.addView(top)

        tvInfo = AppUi.tv(this, "", 12f, AppUi.TEXT2).apply { setPadding(0, dp(8), 0, 0) }
        sourceResultBox.addView(tvInfo)

        val pagesScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        pagesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pagesScroll.addView(pagesRow)
        sourceResultBox.addView(pagesScroll)

        val qRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        qRow.addView(AppUi.tv(this, "画质", 12f, AppUi.TEXT3).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
        })
        qualitySegContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
        }
        qRow.addView(qualitySegContainer)
        sourceResultBox.addView(qRow)

        btnEnterPlayer = AppUi.tv(this, "开个房间一起看", 15f, AppUi.ON_PRIMARY, bold = true).apply {
            gravity = Gravity.CENTER
            background = AppUi.rounded(this@MainActivity, AppUi.PRIMARY, 20)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { topMargin = dp(12) }
            isClickable = true
            AppUi.pressable(this, 20)
            setOnClickListener { onEnterPlayerFromSources() }
        }
        sourceResultBox.addView(btnEnterPlayer)
        tvPage = AppUi.tv(this, "", 12f, AppUi.TEXT3)
        sourcesLinkSection.addView(sourceResultBox)

        // 最近播放
        sourcesLinkSection.addView(AppUi.tv(this, "最近播放", 16f, AppUi.TEXT1, bold = true).apply {
            setPadding(0, dp(20), 0, dp(10))
        })
        historyGridLink = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sourcesLinkSection.addView(historyGridLink)
        col.addView(sourcesLinkSection)

        // ---- 播放历史 section ----
        sourcesHistorySection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        sourcesHistorySection.addView(AppUi.tv(this, "播放历史", 16f, AppUi.TEXT1, bold = true).apply {
            setPadding(0, dp(4), 0, dp(10))
        })
        historyGridAll = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sourcesHistorySection.addView(historyGridAll)
        col.addView(sourcesHistorySection)

        selectSourcesChip(0)
        return col
    }

    private fun buildChip(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(dp(14), 0, dp(14), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
        isClickable = true
        AppUi.pressable(this, 16)
        setOnClickListener { onClick() }
    }

    private fun styleChip(tv: TextView, active: Boolean) {
        tv.background = AppUi.rounded(
            this,
            if (active) 0x52B6BAC8 else AppUi.SURFACE2, 16,
            if (active) 0x40BDC2FA else 0, if (active) 1 else 0
        )
        tv.setTextColor(if (active) AppUi.ACTIVE_TEXT else AppUi.TEXT2)
        tv.typeface = if (active) AppUi.semibold() else AppUi.regular()
    }

    private fun selectSourcesChip(idx: Int) {
        sourcesTab = idx
        if (::chipLink.isInitialized) {
            styleChip(chipLink, idx == 0)
            styleChip(chipHistory, idx == 1)
            sourcesLinkSection.visibility = if (idx == 0) View.VISIBLE else View.GONE
            sourcesHistorySection.visibility = if (idx == 1) View.VISIBLE else View.GONE
        }
        refreshHistory()
    }

    private fun refreshHistory() {
        if (!::historyGridLink.isInitialized || !::historyGridAll.isInitialized) return
        val items = LocalStore.history(this)
        fillHistoryGrid(historyGridLink, items)
        fillHistoryGrid(historyGridAll, items)
    }

    private fun fillHistoryGrid(container: LinearLayout, items: List<LocalStore.HistoryEntry>) {
        container.removeAllViews()
        if (items.isEmpty()) {
            container.addView(AppUi.tv(this, "还没有看过 B 站视频，解析一个吧", 13f, AppUi.TEXT3).apply {
                setPadding(0, dp(6), 0, dp(6))
            })
            return
        }
        // 横版单列卡片：左侧 16:9 缩略图 + 右侧标题/时长（Clean 规范 §2）
        items.forEach { e ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = AppUi.rounded(this@MainActivity, AppUi.SURFACE, 20)
                isClickable = true
                AppUi.pressable(this, 20)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
                setOnClickListener {
                    etUrl.setText("https://www.bilibili.com/video/${e.bvid}")
                    selectSourcesChip(0)
                    parseSource()
                }
            }
            val thumb = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(128), dp(72)).apply { marginEnd = dp(12) }
                AppUi.applyRoundClip(this, 14)
                setBackgroundColor(AppUi.SURFACE3)
            }
            thumb.addView(ImageView(this).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }.also { CoverLoader.load(this, e.cover, it) })
            thumb.addView(AppUi.tv(this, fmtDuration(e.durationSec), 10f, 0xFFFFFFFF.toInt(), bold = true).apply {
                background = AppUi.rounded(this@MainActivity, 0x99000000.toInt(), 8)
                setPadding(dp(6), dp(3), dp(6), dp(3))
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    bottomMargin = dp(6); marginEnd = dp(6)
                }
            })
            row.addView(thumb)
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(AppUi.tv(this, e.title, 13f, AppUi.TEXT1, bold = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            info.addView(AppUi.tv(this, "时长 " + fmtDuration(e.durationSec), 10f, AppUi.TEXT2).apply {
                setPadding(0, dp(6), 0, 0)
            })
            row.addView(info)
            container.addView(row)
        }
    }


    private fun fmtDuration(sec: Int): String {
        if (sec <= 0) return "B站"
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    // ============ 开个房间（底部弹层） ============
    private fun showCreateRoomSheet() {
        hideKeyboard()
        CreateRoomSheet.show(
            this,
            bottomInset = { bottomInset },
            selected = currentResult?.let { CreateRoomSheet.CurrentSource(it.title) },
            onPickLink = {
                switchHomeTab(TAB_SOURCES)
                selectSourcesChip(0)
                showKeyboard(etUrl)
            },
            onQuark = { showQuarkBrowser() },
            onInviteLink = { raw -> createRoomFromRawInput(raw) },
            onDemo = { keyword -> createRoomWithDemo(keyword) },
            onHelp = { showSourceHelp() }
        )
    }

    private fun showSourceHelp() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("选片帮助")
        val card = sheet.section()
        val steps = listOf(
            "在「片源」页粘贴 B 站链接、BV 号或分享文案，点「解析」后即可开个房间一起看。" to
                "解析成功会生成房间码并自动进入房间。",
            "在「开个房间」里粘贴好友发来的邀请链接（bilisync://join?room=...）可直接进入好友房间；粘贴任意 B 站链接会新开一个房间。" to
                "链接里的房间码优先。",
            "体验片会自动搜索 B 站上相关的免费视频，点「开房」即可直接生成房间。" to
                "没想好看什么时先用它试试。",
            "进入房间后，在「我的房间」点「邀请」或房主点右上角图标，可复制邀请链接与二维码。" to
                "房间内成员可同步观看、聊天。"
        )
        steps.forEachIndexed { idx, (title, sub) ->
            Ios.addRow(card, Ios.row(this, "${idx + 1}. $title", subtitle = sub))
        }
        sheet.show()
    }

    // ============ 聊天 / 成员弹层 ============
    private fun buildChatDialog() {
        val d = android.app.Dialog(this)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios.BG)
            setPadding(dp(16), dp(8), dp(16), dp(14))
            AppUi.applyTopRoundClip(this, 16)
        }
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(4)
                bottomMargin = dp(12)
            }
            background = AppUi.rounded(this@MainActivity, 0xFFC5C5C7.toInt(), 2)
        })
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ios.tv(this, "房间消息", Ios.Type.TITLE, Ios.LABEL, 2).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        head.addView(Ios.tv(this, "邀请好友", Ios.Type.SUB, Ios.BLUE, 1).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            isClickable = true
            foreground = IosUi.ripple(this@MainActivity)
            setOnClickListener { showInviteDialog(null) }
        })
        root.addView(head)

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        tvHint = Ios.tv(this, "尚未加入房间", Ios.Type.CAPTION, Ios.SUBTITLE)
        tvHint.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        infoRow.addView(tvHint)
        etNickname = EditText(this).apply {
            hint = "昵称"
            setHintTextColor(Ios.TERTIARY)
            setTextColor(Ios.LABEL)
            textSize = Ios.Type.BODY
            background = AppUi.rounded(this@MainActivity, Ios.FILL, 10)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isSingleLine = true
            includeFontPadding = false
            setText(LocalStore.nickname(this@MainActivity))
            layoutParams = LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val n = s?.toString()?.trim().orEmpty()
                    LocalStore.setNickname(this@MainActivity, n)
                    if (n.isNotEmpty()) {
                        myName = n
                        PlayBridge.nickname = n
                        refreshNicknameRow()
                    }
                }
            })
        }
        infoRow.addView(etNickname)
        root.addView(infoRow)

        chipUsers = FlowChipLayout(this).apply { setPadding(0, dp(10), 0, 0) }
        root.addView(chipUsers)

        chatScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) }
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        chatScroll.addView(chatContainer, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(chatScroll)

        tvStatus = Ios.tv(this, "", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(tvStatus)

        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        etChat = EditText(this).apply {
            hint = "发消息给房间里的朋友…"
            setHintTextColor(Ios.TERTIARY)
            setTextColor(Ios.LABEL)
            textSize = Ios.Type.BODY
            isSingleLine = true
            includeFontPadding = false
            background = GradientDrawable().apply {
                setColor(Ios.CARD)
                cornerRadius = dp(20).toFloat()
                setStroke(maxOf(1, Ios.dpf(this@MainActivity, 0.5f)), Ios.SEP)
            }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT
            setOnEditorActionListener { _, _, _ -> sendChat(); true }
        }
        inputRow.addView(etChat)
        inputRow.addView(Ios.tv(this, "发送", Ios.Type.BODY, Ios.BLUE, 1).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            isClickable = true
            foreground = IosUi.ripple(this@MainActivity)
            setOnClickListener { sendChat() }
        })
        root.addView(inputRow)

        d.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        chatDialog = d
    }

    private fun showChatSheet() {
        val d = chatDialog ?: return
        if (!d.isShowing) {
            d.show()
            d.window?.let { w ->
                w.setBackgroundDrawableResource(android.R.color.transparent)
                w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.74f).toInt())
                w.setGravity(Gravity.BOTTOM)
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                val attrs = w.attributes
                attrs.dimAmount = 0.55f
                w.attributes = attrs
            }
        }
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ============ 设置（iOS 分组列表） ============
    private fun showSettingsSheet() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("设置")
        val nameCard = sheet.section()
        Ios.addRow(nameCard, Ios.row(
            this, "昵称",
            value = LocalStore.nickname(this).ifEmpty { myName },
            chevron = true,
            onClick = { sheet.dismiss(); showNicknameDialog() }
        ))

        val syncCard = sheet.section("同步与房间")
        Ios.addRow(syncCard, Ios.row(
            this, "同步服务器",
            value = LocalStore.syncHost(this),
            chevron = true,
            onClick = { sheet.dismiss(); showSyncServerDialog() }
        ))
        val linkSwitch = IosSwitch(this).apply {
            setChecked(LocalStore.shareDirectLink(this@MainActivity))
            onChanged = { on ->
                LocalStore.setShareDirectLink(this@MainActivity, on)
                Toast.makeText(this@MainActivity, if (on) "已开启房主代取链下发" else "已关闭，成员各自解析", Toast.LENGTH_SHORT).show()
            }
        }
        Ios.addRow(syncCard, Ios.row(
            this, "房主代取链下发", subtitle = "成员免各自解析，直接复用已探测的直链",
            trailing = linkSwitch
        ))
        val exitSwitch = IosSwitch(this).apply {
            setChecked(LocalStore.ownerExitConfirm(this@MainActivity))
            onChanged = { on ->
                LocalStore.setOwnerExitConfirm(this@MainActivity, on)
                Toast.makeText(this@MainActivity, if (on) "已开启房主退出二次确认" else "已关闭房主退出二次确认", Toast.LENGTH_SHORT).show()
            }
        }
        Ios.addRow(syncCard, Ios.row(
            this, "房主退出二次确认", subtitle = "防误触解散房间",
            trailing = exitSwitch
        ))
        sheet.footer("房主离开时房间会立即解散，所有成员一同退出。")

        val accCard = sheet.section("账号")
        val logged = BiliLogin.isLoggedIn(this)
        Ios.addRow(accCard, Ios.row(this, BiliLogin.getUname(this).ifEmpty { "B 站账号" },
            subtitle = if (logged) (if (BiliLogin.isVip(this)) "大会员 · 已解锁 1080P+ / 4K" else "普通账号 · 最高 1080P") else "未登录 · 最高 720P",
            value = if (logged) "退出登录" else "扫码登录",
            titleColor = if (logged) Ios.RED else Ios.BLUE,
            onClick = { sheet.dismiss(); onAccountAction() }
        ))
        sheet.show()
    }

    /** 全屏播放页：横屏、沉浸式、截图风格的覆盖式控件 */
    private fun buildPlayerPage(): FrameLayout {
        val page = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        videoWrap = AspectFrameLayout(this)
        videoView = TextureView(this).apply {
            layoutParams = MATCH_PARENT_WC
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, w: Int, h: Int) {
                    player?.setVideoTextureView(videoView)
                }
                override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) {}
            }
        }
        danmakuView = DanmakuView(this).apply { layoutParams = MATCH_PARENT_WC }
        videoPlaceholder = TextView(this).apply {
            text = "▶\n视频将在此播放"
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.parseColor("#8E8E93"))
            layoutParams = MATCH_PARENT_WC
        }
        tapLayer = View(this).apply {
            layoutParams = MATCH_PARENT_WC
            setOnClickListener { toggleControls() }
        }
        controlsLayer = FrameLayout(this).apply { layoutParams = MATCH_PARENT_WC }

        // ---- 顶部栏 ----
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = PlayerUi.gradient(Color.argb(190, 0, 0, 0), Color.argb(0, 0, 0, 0))
            setPadding(dp(6), dp(4), dp(10), dp(16))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP
            }
        }
        btnPlayerBack = PlayerUi.iconButton(this, "close", 40, 20).apply {
            setOnClickListener { showPage(PAGE_HOME) }
        }
        topBar.addView(btnPlayerBack)
        topBar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(4); rightMargin = dp(8)
            }
            tvPTitle = TextView(this@MainActivity).apply {
                text = "BiliSync 播放器"
                textSize = 15f
                typeface = IosUi.semibold()
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            tvPSub = TextView(this@MainActivity).apply {
                text = ""
                textSize = 11f
                setTextColor(Color.parseColor("#CCFFFFFF"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(1), 0, 0)
            }
            addView(tvPTitle)
            addView(tvPSub)
        })
        tvQualityBadge = TextView(this@MainActivity).apply {
            text = "720P"
            textSize = 12f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.argb(70, 255, 255, 255))
                cornerRadius = IosUi.px(this@MainActivity, 12)
                setStroke(dp(1), Color.argb(70, 255, 255, 255))
            }
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { showQualityPicker() }
        }
        topBar.addView(tvQualityBadge)
        btnPip = PlayerUi.iconButton(this, "pip", 40, 20).apply {
            contentDescription = "小窗播放"
            setOnClickListener { enterPipMode() }
        }
        topBar.addView(btnPip)
        btnPlayerMore = PlayerUi.iconButton(this, "gear", 40, 19).apply {
            setOnClickListener { showPlayerMore() }
        }
        topBar.addView(btnPlayerMore)

        // ---- 左侧中部锁屏键 ----
        btnLock = PlayerUi.iconButton(this, "lock", 40, 22).apply {
            layoutParams = FrameLayout.LayoutParams(dp(40), dp(40)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                leftMargin = dp(6)
            }
            alpha = 0.85f
            setOnClickListener { setLocked(!controlsLocked) }
        }

        // ---- 底部栏 ----
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = PlayerUi.gradient(Color.argb(0, 0, 0, 0), Color.argb(205, 0, 0, 0))
            setPadding(dp(16), dp(18), dp(16), dp(8))
            layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            }
        }
        tvPInfoTitle = TextView(this).apply {
            textSize = 14f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvPInfoSub = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#B3FFFFFF"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, 0)
        }
        bottomBar.addView(tvPInfoTitle)
        bottomBar.addView(tvPInfoSub)

        // 进度行：当前时间 | 进度条 | 总时长
        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        tvTimeCur = TextView(this).apply {
            text = "00:00"
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seekBar = PlayerUi.seekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    seekingByUser = true
                    handler.removeCallbacks(hideControlsRunnable)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    seekingByUser = false
                    val pos = ((sb?.progress ?: 0) / 1000.0 * videoDurationMs).toLong()
                    player?.seekTo(pos)
                    manualSeek = true
                    pausedByUser = false
                    lastRemoteApplyAt = System.currentTimeMillis()
                    if (syncEnabled) handler.postDelayed({ syncClient?.sendStateNow() }, 150)
                    syncDanmakuNow()
                    showControls()
                }
            })
        }
        tvTimeTotal = TextView(this).apply {
            text = "00:00"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seekRow.addView(tvTimeCur)
        seekRow.addView(seekBar)
        seekRow.addView(tvTimeTotal)
        bottomBar.addView(seekRow)

        // 按钮行：上一P 退10 播放 进10 下一P 倍速 弹幕
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(46))
        }
        btnPrevP = PlayerUi.iconButton(this, "prev", 44, 20)
        btnBack10 = PlayerUi.iconButton(this, "back10", 44, 24)
        btnPlay = PlayerUi.iconButton(this, "play", 44, 26)
        btnFwd10 = PlayerUi.iconButton(this, "fwd10", 44, 24)
        btnNextP = PlayerUi.iconButton(this, "next", 44, 20)
        btnSpeed = TextView(this).apply {
            text = "1.0x"
            textSize = 13f
            typeface = IosUi.semibold()
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            IosUi.ripple(this@MainActivity)?.let { foreground = it }
        }
        btnDanmaku = PlayerUi.iconButton(this, "danmaku", 44, 22)

        for (v in listOf<View>(btnPrevP, btnBack10, btnPlay, btnFwd10, btnNextP, btnSpeed, btnDanmaku)) {
            v.layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            btnRow.addView(v)
        }
        btnPrevP.setOnClickListener { changePage(pageIndex - 1) }
        btnNextP.setOnClickListener { changePage(pageIndex + 1) }
        btnBack10.setOnClickListener { seekBy(-10_000L) }
        btnFwd10.setOnClickListener { seekBy(10_000L) }
        btnPlay.setOnClickListener { togglePlayPause() }
        btnSpeed.setOnClickListener { cycleSpeed() }
        btnDanmaku.setOnClickListener { toggleDanmaku() }
        bottomBar.addView(btnRow)

        controlsLayer.addView(topBar)
        controlsLayer.addView(bottomBar)
        controlsLayer.addView(btnLock)

        videoWrap.addView(videoView)
        videoWrap.addView(danmakuView)
        videoWrap.addView(videoPlaceholder)
        videoWrap.addView(tapLayer)
        videoWrap.addView(controlsLayer)
        page.addView(videoWrap, MATCH_PARENT, MATCH_PARENT)
        return page
    }

    private val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
    private val MATCH_PARENT_WC = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)

    // ============ 页面切换 ============
    private fun showPage(index: Int) {
        currentPage = index
        homeHost.visibility = if (index == PAGE_HOME) View.VISIBLE else View.GONE
        playerRoot.visibility = if (index == PAGE_PLAYER) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideControlsRunnable)
        if (index == PAGE_PLAYER) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            applyPlayerSystemUi()
            controlsLocked = false
            btnLock.updateIcon("lock", Color.WHITE)
            btnLock.alpha = 0.85f
            controlsLayer.animate().cancel()
            controlsLayer.alpha = 1f
            showControls()
            syncDanmakuNow()
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            applyHomeSystemUi()
            controlsLocked = false
        }
        ensureDanmakuLoop()
    }

    // ============ 播放页控件显隐 / 锁定 ============
    private val hideControlsRunnable = Runnable { hideControls() }

    private fun showControls(autoHide: Boolean = true) {
        if (currentPage != PAGE_PLAYER || controlsLocked) return
        controlsVisible = true
        controlsLayer.animate().cancel()
        controlsLayer.visibility = View.VISIBLE
        controlsLayer.animate().alpha(1f).setDuration(150).start()
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        btnLock.visibility = View.VISIBLE
        handler.removeCallbacks(hideControlsRunnable)
        if (autoHide && player?.isPlaying == true) handler.postDelayed(hideControlsRunnable, 3600)
    }

    private fun hideControls() {
        if (currentPage != PAGE_PLAYER || controlsLocked) return
        controlsVisible = false
        controlsLayer.animate().cancel()
        controlsLayer.animate().alpha(0f).setDuration(180).setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                controlsLayer.animate().setListener(null)
                if (!controlsVisible && currentPage == PAGE_PLAYER && !controlsLocked) {
                    controlsLayer.visibility = View.GONE
                }
            }
        }).start()
    }

    private fun toggleControls() {
        if (currentPage != PAGE_PLAYER) return
        if (controlsLocked) {
            Toast.makeText(this, "已锁定，点左侧锁图标解锁", Toast.LENGTH_SHORT).show()
            return
        }
        if (controlsVisible) hideControls() else showControls()
    }

    private fun setLocked(locked: Boolean) {
        controlsLocked = locked
        if (locked) {
            handler.removeCallbacks(hideControlsRunnable)
            controlsVisible = true
            controlsLayer.animate().cancel()
            controlsLayer.visibility = View.VISIBLE
            controlsLayer.alpha = 1f
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            btnLock.visibility = View.VISIBLE
            btnLock.updateIcon("lock", IosUi.PINK)
            btnLock.alpha = 1f
            Toast.makeText(this, "已锁定触控（点左侧锁解锁）", Toast.LENGTH_SHORT).show()
        } else {
            btnLock.updateIcon("lock", Color.WHITE)
            btnLock.alpha = 0.85f
            showControls()
        }
    }

    // ============ 播放器控制 ============
    private fun updateControlTints() {
        btnSpeed.text = "${PlayerUi.speedText(userSpeed)}x"
        btnSpeed.setTextColor(if (abs(userSpeed - 1f) < 0.01f) Color.WHITE else 0xFFFFD60A.toInt())
        btnDanmaku.alpha = if (danmakuOn) 1f else 0.35f
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) {
            p.pause()
            pausedByUser = true
        } else {
            p.play()
            pausedByUser = false
        }
        if (currentPage == PAGE_PLAYER) showControls(autoHide = p.isPlaying)
        if (syncEnabled) syncClient?.sendStateNow()
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val target = (p.currentPosition + deltaMs).coerceIn(0L, videoDurationMs)
        p.seekTo(target)
        manualSeek = true
        pausedByUser = false
        lastRemoteApplyAt = System.currentTimeMillis()
        syncDanmakuNow()
        if (currentPage == PAGE_PLAYER) showControls(autoHide = p.isPlaying)
        if (syncEnabled) handler.postDelayed({ syncClient?.sendStateNow() }, 150)
    }

    private fun cycleSpeed() {
        val steps = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val idx = steps.indexOfFirst { it > userSpeed + 0.01f }
        userSpeed = if (idx < 0) steps[0] else steps[idx]
        player?.playbackParameters = PlaybackParameters(userSpeed)
        updateControlTints()
        if (currentPage == PAGE_PLAYER) showControls(autoHide = player?.isPlaying == true)
        log("播放倍速：${PlayerUi.speedText(userSpeed)}x")
    }

    private fun toggleSyncMode() {
        syncEnabled = !syncEnabled
        syncClient?.stateEnabled = syncEnabled
        updateControlTints()
        currentResult?.let { showVideoInfo(it) }
        if (syncEnabled) {
            log("已开启房间同步（跟随他人进度）")
            syncClient?.sendStateNow()
        } else {
            log("已切换为独立播放（不受房间进度影响，可正常快进/倍速）")
        }
    }

    private fun toggleDanmaku() {
        danmakuOn = !danmakuOn
        danmakuView.visibility = if (danmakuOn) View.VISIBLE else View.GONE
        if (danmakuOn) syncDanmakuNow()
        updateControlTints()
        ensureDanmakuLoop()
        if (currentPage == PAGE_PLAYER) showControls(autoHide = player?.isPlaying == true)
        Toast.makeText(this, if (danmakuOn) "弹幕已开启" else "弹幕已关闭", Toast.LENGTH_SHORT).show()
    }

    /** 右上角画质徽章 → 画质选择弹窗（与首页分段控件共用同一状态） */
    private fun showQualityPicker() {
        val logged = BiliLogin.isLoggedIn(this)
        val vip = BiliLogin.isVip(this)
        val opts = BiliParser.Quality.options(logged, vip)
        val curIdx = opts.indexOfFirst { it.first == currentQn }.coerceAtLeast(0)
        IosPicker.show(
            this, "画质", opts.map { it.second }, curIdx,
            footer = "未登录最高 720P；普通账号最高 1080P；大会员解锁 1080P+ / 4K。"
        ) { which ->
            val qn = opts[which].first
            if (qn != currentQn) {
                currentQn = qn
                refreshAccountUi()
                reloadQuality()
            }
        }
    }

    /** 右上角设置 → 更多操作 */
    private fun showPlayerMore() {
        IosActionSheet.show(
            this,
            title = currentResult?.title ?: "播放器",
            actions = listOf(
                IosActionSheet.Action("画质 · ${BiliParser.Quality.name(currentQn)}") { showQualityPicker() },
                IosActionSheet.Action("倍速 · ${PlayerUi.speedText(userSpeed)}x") { cycleSpeed() },
                IosActionSheet.Action(if (syncEnabled) "切换为独立播放" else "恢复跟随房间") { toggleSyncMode() },
                IosActionSheet.Action("重新解析并恢复播放") {
                    recoverFailures = 0
                    lastRecoverAt = 0L
                    maybeRecover("手动刷新")
                },
                IosActionSheet.Action("返回房间页") { showPage(PAGE_HOME) }
            )
        )
    }

    // ============ 账号 / 登录 ============
    private fun maxAllowedQn(): Int = BiliParser.Quality.maxQn(
        BiliLogin.isLoggedIn(this), BiliLogin.isVip(this)
    )

    private fun refreshAccountUi() {
        val logged = BiliLogin.isLoggedIn(this)
        val vip = BiliLogin.isVip(this)
        val label = BiliLogin.getVipLabel(this)
        tvAccountTitle.text = if (logged) BiliLogin.getUname(this).ifEmpty { "已登录" } else "未登录"
        tvAccountSub.text = when {
            !logged -> "扫码登录可解锁 1080P"
            vip -> "${label.ifEmpty { "大会员" }} · 已解锁 1080P+ / 4K"
            else -> "普通账号 · 最高 1080P（大会员解锁 1080P+/4K）"
        }
        btnAccountAction.text = if (logged) "退出登录" else "扫码登录"

        val opts = BiliParser.Quality.options(logged, vip)
        // 登录后默认直接拉到 1080P（之前默认停在 720P，出现"登录了最高还是 720P"）
        if (logged && currentQn < BiliParser.Quality.Q1080) currentQn = BiliParser.Quality.Q1080
        currentQn = minOf(currentQn, maxAllowedQn())
        val curIdx = opts.indexOfFirst { it.first == currentQn }
        val selected = if (curIdx >= 0) curIdx else 0
        currentQn = opts[selected].first
        val seg = SegmentedControl(this, opts).also {
            it.select(selected, notify = false)
            it.onSelect = { _, qn -> currentQn = qn; if (currentResult != null) reloadQuality() }
        }
        qualitySeg = seg
        qualitySegContainer.removeAllViews()
        qualitySegContainer.addView(seg, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun onAccountAction() {
        if (BiliLogin.isLoggedIn(this)) {
            IosAlert.show(
                this, "退出登录", "退出后将锁定 720P 画质。",
                positive = "退出", negative = "取消", destructive = true,
                onPositive = {
                    BiliLogin.logout(this)
                    currentQn = BiliParser.Quality.Q720
                    refreshAccountUi()
                    if (currentResult != null) reloadQuality()
                }
            )
        } else {
            showLoginDialog()
        }
    }

    private fun showLoginDialog() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("登录 B 站", "使用哔哩哔哩 App 扫码登录，解锁 1080P；大会员可看 1080P+ / 4K。")
        val card = sheet.section()
        val qrImage = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(196), dp(196)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(24); bottomMargin = dp(12)
            }
            setBackgroundColor(Color.WHITE)
        }
        card.addView(qrImage)
        val tvState = Ios.tv(this, "正在生成二维码…", Ios.Type.SUB, Ios.SECONDARY).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        card.addView(tvState)
        sheet.show()

        loginQrJob?.cancel()
        loginQrJob = uiScope.launch {
            try {
                val session = withContext(Dispatchers.IO) { BiliLogin.generateQr() }
                qrImage.setImageBitmap(session.bitmap)
                tvState.text = "请使用 B 站 App 扫码"
                var attempts = 0
                while (attempts < 80 && sheet.isShowing()) {
                    val result = withContext(Dispatchers.IO) { BiliLogin.poll(session.key) }
                    when (result) {
                        is BiliLogin.PollResult.Waiting -> tvState.text = result.message
                        is BiliLogin.PollResult.Expired -> { tvState.text = "二维码已过期，请关闭后重试"; break }
                        is BiliLogin.PollResult.Error -> { tvState.text = result.message }
                        is BiliLogin.PollResult.Success -> {
                            BiliLogin.save(this@MainActivity, result.sessdata, result.cookie, result.account)
                            refreshAccountUi()
                            sheet.dismiss()
                            val acc = result.account
                            val tip = if (acc.isVip) "${acc.uname} · ${acc.vipLabel}，已解锁 1080P+/4K"
                            else "${acc.uname}，已解锁 1080P（大会员解锁 1080P+/4K）"
                            Toast.makeText(this@MainActivity, "登录成功：$tip", Toast.LENGTH_LONG).show()
                            if (currentResult != null) reloadQuality()
                            return@launch
                        }
                    }
                    attempts++
                }
            } catch (e: Exception) {
                tvState.text = "生成失败：${e.message}"
            }
        }
    }

    // ============ 邀请链接 ============
    /** 手动转发用的合并口令：房间码-进房码（如 RZRW4R-4827），单框一次粘贴即可进房 */
    private fun roomPasscode(room: String): String {
        val pin = LocalStore.roomPin(this, room)
        return if (pin.length == 4) "$room-$pin" else room
    }

    private fun buildInviteLink(roomOverride: String? = null): String {
        val room = roomOverride ?: currentRoom.ifEmpty { etRoom.text.toString().trim().ifEmpty { "bilisync-room" } }
        val bvid = currentResult?.bvid?.takeIf { !it.startsWith("quark|") }
            ?: BiliParser.extractBvidOrEmpty(etUrl.text.toString())
        val sb = StringBuilder("bilisync://join?room=").append(URLEncoder.encode(room, "UTF-8"))
        val pin = LocalStore.roomPin(this, room)
        if (pin.length == 4) sb.append("&pin=").append(pin)
        if (bvid.isNotEmpty()) {
            sb.append("&bvid=").append(bvid).append("&page=").append(pageIndex)
        }
        return sb.toString()
    }

    private fun showInviteDialog(roomOverride: String? = null) {
        val link = buildInviteLink(roomOverride)
        val room = roomOverride ?: currentRoom.ifEmpty { etRoom.text.toString().trim().ifEmpty { "bilisync-room" } }
        val passcode = roomPasscode(room)
        val hasPin = passcode != room
        val sheet = IosSheet.create(this)
        sheet.largeTitle("邀请好友", "把链接发给好友，对方打开即可加入房间 $room 并同步播放。")

        val codeCard = sheet.section()
        codeCard.addView(Ios.tv(this, if (hasPin) "进房口令（房间码-进房码）" else "房间码", Ios.Type.CAPTION, Ios.SECONDARY).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
        })
        codeCard.addView(Ios.tv(this, passcode, Ios.Type.VALUE, Ios.LABEL, 2).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.08f
            setPadding(0, 0, 0, dp(16))
        })

        try {
            val qr: Bitmap = BiliLogin.renderQrBitmap(link, 420)
            val qrCard = sheet.section()
            qrCard.addView(ImageView(this).apply {
                setImageBitmap(qr)
                layoutParams = LinearLayout.LayoutParams(dp(200), dp(200)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(24); bottomMargin = dp(24)
                }
            })
        } catch (_: Exception) {
        }

        val linkCard = sheet.section()
        val etLink = Ios.field(this, "邀请链接").apply {
            setText(link)
            isFocusable = false
        }
        Ios.addRow(linkCard, etLink, 0)

        sheet.gap(16)
        val actions = Ios.card(this)
        Ios.addRow(actions, Ios.cardTextButton(this, "复制链接") {
            copyToClipboard(link)
            Toast.makeText(this, "邀请链接已复制", Toast.LENGTH_SHORT).show()
        })
        Ios.addRow(actions, Ios.cardTextButton(this, "分享…") {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                val manual = if (hasPin) "进房口令 $passcode（手动输入填这一串即可）" else "房间码 $room"
                putExtra(Intent.EXTRA_TEXT, "来 BiliSync 一起看 B 站吧！$manual。复制这段链接，打开 App 即可自动加入：$link")
            }
            startActivity(Intent.createChooser(share, "分享邀请链接"))
        })
        sheet.add(actions)
        sheet.footer(if (hasPin) "好友点链接一键进入；手动输入时填上面的进房口令即可，无需分开输两个码。"
                     else "好友点链接一键进入，或在 App 首页输入房间码 $room 加入。")
        sheet.show()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("BiliSync 邀请链接", text))
    }

    /** 加入方：粘贴房主发来的邀请链接或房间码 */
    private fun showJoinByLinkDialog() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("加入房间", "粘贴好友发来的邀请链接，或直接输入房间码 / 进房口令。")
        val card = sheet.section()
        val et = Ios.field(this, "邀请链接 / 房间码 / 进房口令")
        Ios.addRow(card, et, 0)
        sheet.gap(16)
        val pasteCard = Ios.card(this)
        Ios.addRow(pasteCard, Ios.cardTextButton(this, "从剪贴板粘贴并加入") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (clip.isEmpty()) Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
            else { sheet.dismiss(); applyInviteText(clip) }
        })
        sheet.add(pasteCard)
        sheet.addTop(12, Ios.fillButton(this, "加入房间") {
            val input = et.text.toString().trim()
            if (input.isEmpty()) {
                Toast.makeText(this, "请先粘贴链接或输入房间码", Toast.LENGTH_SHORT).show()
            } else {
                sheet.dismiss()
                applyInviteText(input)
            }
        })
        sheet.footer("用系统相机扫好友的二维码，也能得到邀请链接。")
        sheet.show()
    }

    /** 解析手动输入的房间码或合并口令（RZRW4R-4827 → 房间码 + PIN），返回 Pair(房间码, PIN) */
    private fun parseRoomInput(raw: String): Pair<String, String> {
        val s = normRoom(raw)
        val m = Regex("^([A-Z0-9]{6})-?([0-9]{4})$").find(s)
        return if (m != null) m.groupValues[1] to m.groupValues[2] else s to ""
    }

    /** 解析粘贴的文本（可能是完整 bilisync:// 链接、带前后文字、B站链接、或房间码/合并口令） */
    private fun applyInviteText(raw: String) {
        val uri = extractInviteUri(raw)
        if (uri != null) {
            applyInviteParams(
                uri.getQueryParameter("room")?.trim().orEmpty(),
                uri.getQueryParameter("bvid")?.trim().orEmpty(),
                uri.getQueryParameter("page")?.toIntOrNull() ?: 1,
                uri.getQueryParameter("pin")?.trim().orEmpty()
            )
            return
        }
        val bvid = BiliParser.extractBvidOrEmpty(raw)
        if (bvid.isNotEmpty()) {
            createRoomFromRawInput(raw)
            return
        }
        val (room, pin) = parseRoomInput(raw.take(35))
        if (!LocalStore.isValidRoomCode(room)) {
            Toast.makeText(this, "房间码应为 6 位字母或数字（可附带 4 位进房码，如 RZRW4R-4827）", Toast.LENGTH_SHORT).show()
            return
        }
        if (pin.isNotEmpty()) LocalStore.setRoomPin(this, room, pin)
        etRoom.setText(room)
        switchHomeTab(TAB_ROOMS)
        joinRoomWithoutSource(room)
    }

    private fun extractInviteUri(raw: String): Uri? {
        // 只截取合法 URL 字符：链接夹在中文分享文案里时，避免把后面的中文标点/汉字吞进 room 参数
        val m = Regex("(?i)bilisync://join\\?[A-Za-z0-9%&=?_+./~-]+").find(raw)
        val candidate = m?.value ?: raw
        return try {
            val u = Uri.parse(candidate)
            if (u.scheme.equals("bilisync", ignoreCase = true) && u.host.equals("join", ignoreCase = true)) u else null
        } catch (_: Exception) {
            null
        }
    }

    /** 处理 bilisync://join?room=...&bvid=...&page=... 深链 */
    private fun handleInviteIntent(intent: Intent?) {
        if (inviteHandled) return
        val data = intent?.data ?: return
        if (data.scheme != "bilisync" || data.host != "join") return
        inviteHandled = true
        applyInviteParams(
            data.getQueryParameter("room")?.trim().orEmpty(),
            data.getQueryParameter("bvid")?.trim().orEmpty(),
            data.getQueryParameter("page")?.toIntOrNull() ?: 1,
            data.getQueryParameter("pin")?.trim().orEmpty()
        )
    }

    /** 深链与粘贴链接共用的入房逻辑：有房间就进房，没有就新开一个 */
    private fun applyInviteParams(room: String, bvid: String, page: Int, pin: String = "") {
        if (room.isEmpty() && bvid.isEmpty()) return
        val isQuarkBvid = bvid.startsWith("quark|")
        val targetRoom = normRoom(room)
        if (targetRoom.isEmpty()) {
            Toast.makeText(this, "邀请链接缺少房间码", Toast.LENGTH_SHORT).show()
            return
        }
        if (!LocalStore.isValidRoomCode(targetRoom)) {
            Toast.makeText(this, "邀请链接里的房间码无效（应为 6 位字母或数字）", Toast.LENGTH_SHORT).show()
            return
        }
        // 邀请链接带的 4 位进房 PIN 记到本机，connectSync* 据此拼出真实 Syncplay 房间名
        if (pin.length == 4) LocalStore.setRoomPin(this, targetRoom, pin)
        etRoom.setText(targetRoom)
        if (bvid.isNotEmpty() && !isQuarkBvid) etUrl.setText("https://www.bilibili.com/video/$bvid")
        if (LocalStore.isRoomDestroyed(this, targetRoom)) {
            Toast.makeText(this, "房间 $targetRoom 已销毁，无法重建", Toast.LENGTH_SHORT).show()
            return
        }
        LocalStore.cancelRoomDestroy(this, targetRoom)
        switchHomeTab(TAB_ROOMS)
        // 无论邀请链接是否带 bvid，进房都先以房间当前在线片源(List/Set)为准：
        // 之前带 bvid 走 startJoin 会先解析邀请里的旧片源并 Set.file 抢占房间，
        // 导致房间里正在播的新片源被旧片源顶掉/新用户停在最老片源。
        // 邀请 bvid 仅登记为「房间为空时的回退片源」。
        handler.postDelayed({
            joinRoomWithoutSource(targetRoom)
            if (bvid.isNotEmpty() && !isQuarkBvid) {
                if (roomFallbackBvid.isEmpty()) {
                    roomFallbackBvid = bvid
                    roomFallbackPage = page.coerceAtLeast(1)
                }
            }
        }, 250)
    }

    // ============ 解析与播放 ============
    private fun parseSource() {
        val raw = etUrl.text.toString().trim()
        if (raw.isEmpty()) {
            Toast.makeText(this, "请先粘贴 B 站链接或分享文案", Toast.LENGTH_SHORT).show()
            return
        }
        hideKeyboard()
        etUrl.clearFocus()
        btnParse.isEnabled = false
        btnParse.text = "解析中…"
        uiScope.launch {
            try {
                log("解析中（${BiliParser.Quality.name(currentQn)}）…")
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val wantPage = BiliParser.extractPage(raw)
                val res = withContext(Dispatchers.IO) {
                    BiliParser.parse(raw, wantPage, currentQn, cookie, maxAllowedQn())
                }
                pageIndex = wantPage.coerceIn(1, res.pages.size)
                currentResult = res
                recoverFailures = 0
                showVideoInfo(res)
                // 解析即建房：解析成功后无需手动确认，自动生成房间码并进入房间同步播放
                val room = generateRoomCode()
                log("解析成功：${res.title} · ${BiliParser.Quality.name(res.quality)}" +
                    (if (res.isDash) "（DASH 音视频合流）" else "（单文件 MP4）") + " · 自动建房 $room")
                bindRoom(room, res)
            } catch (e: Exception) {
                log("解析失败：${e.message}")
                Toast.makeText(this@MainActivity, "解析失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                btnParse.isEnabled = true
                btnParse.text = "解析"
            }
        }
    }

    /** 直接拉起独立播放器（不建房间、不依赖同步） */
    private fun openPlayer(res: BiliParser.Result, page: Int, qn: Int = currentQn, room: String = "") {
        val caller = Throwable().stackTrace.firstOrNull { it.className.endsWith("MainActivity") }?.methodName ?: "?"
        log("openPlayer room=$room caller=$caller")
        // 独立播放器（libmpv）接管播放：停掉主页遗留的 ExoPlayer，避免两路音频同时播放（双重唱）
        stopLegacyPlayer()
        val pg = page.coerceIn(1, res.pages.size)
        // 进入房间后把合并口令（房间码-进房码）放进剪贴板，好友粘贴一次即可加入；完整邀请链接在房内「邀请」里
        if (room.isNotEmpty()) {
            val pass = roomPasscode(room)
            copyToClipboard(pass)
            Toast.makeText(this, "已进入房间 $room，进房口令 $pass 已复制", Toast.LENGTH_LONG).show()
        }
        PlayerActivity.launch(this, res, pg, minOf(qn, maxAllowedQn()), room)
    }

    /** 解析一段链接/BV 文本后直接播放 */
    private fun playRawText(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        hideKeyboard()
        Toast.makeText(this, "正在解析并打开播放器…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            try {
                val page = BiliParser.extractPage(text)
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val res = withContext(Dispatchers.IO) {
                    BiliParser.parse(text, page, currentQn, cookie, maxAllowedQn())
                }
                pageIndex = page.coerceIn(1, res.pages.size)
                currentResult = res
                recoverFailures = 0
                etUrl.setText("https://www.bilibili.com/video/${res.bvid}")
                showVideoInfo(res)
                // 解析即建房：直接进入新房间
                val room = generateRoomCode()
                log("解析成功：${res.title} · 自动建房 $room")
                bindRoom(room, res)
            } catch (e: Exception) {
                log("解析失败：${e.message}")
                Toast.makeText(this@MainActivity, "解析失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onEnterPlayerFromSources() {
        val res = currentResult ?: run {
            Toast.makeText(this, "请先粘贴链接并解析", Toast.LENGTH_SHORT).show()
            return
        }
        openPlayer(res, pageIndex, currentQn, if (syncClient != null) currentRoom else "")
    }

    private fun refreshNicknameRow() {
        if (!::tvNickname.isInitialized) return
        val n = LocalStore.nickname(this).ifEmpty { myName }
        tvNickname.text = "我的昵称：$n · 点击修改"
    }

    private fun showNicknameDialog() {
        val cur = LocalStore.nickname(this).ifEmpty { myName }
        val sheet = IosSheet.create(this)
        sheet.largeTitle("昵称", "房间成员列表与聊天中显示的名字，最多 16 个字。修改后会立即用新昵称重新连接当前房间。")
        val card = sheet.section()
        val et = Ios.field(this, "房间内显示的名字", cur, maxLen = 16).apply {
            setSelection(cur.length)
        }
        Ios.addRow(card, et, 0)
        sheet.addTop(20, Ios.fillButton(this, "保存") {
            sheet.dismiss()
            applyNickname(et.text.toString())
        })
        val other = Ios.card(this)
        Ios.addRow(other, Ios.cardTextButton(this, "随机一个昵称") {
            sheet.dismiss()
            applyNickname("观众${(Math.random() * 9000 + 1000).toInt()}")
        })
        sheet.addTop(12, other)
        sheet.show()
    }

    private fun applyNickname(raw: String) {
        val n = raw.trim().replace("\n", " ").replace("\r", " ").take(16)
        if (n.isEmpty()) {
            Toast.makeText(this, "昵称不能为空", Toast.LENGTH_SHORT).show()
            return
        }
        val old = LocalStore.nickname(this).ifEmpty { myName }
        // 改名者是房主：把本地房主记录同步为新昵称，重连后才能继续认自己是房主；
        // 普通成员改名不更新记录（避免成员改名后把自己变成房主）
        val wasOwner = currentRoom.isNotEmpty() && isOwner
        LocalStore.setNickname(this, n)
        myName = n
        if (wasOwner) LocalStore.setRoomOwner(this, currentRoom, n)
        PlayBridge.nickname = n
        if (::etNickname.isInitialized && etNickname.text.toString() != n) etNickname.setText(n)
        refreshNicknameRow()
        if (n == old) {
            Toast.makeText(this, "昵称没有变化", Toast.LENGTH_SHORT).show()
            return
        }
        if (currentRoom.isNotEmpty() && syncClient != null) {
            reconnectSyncWithNewName()
            Toast.makeText(this, "昵称已改为 $n，正在用新名字重连房间 $currentRoom", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "昵称已改为 $n", Toast.LENGTH_SHORT).show()
        }
    }

    /** 在房间内改名：用新昵称重新连接当前房间（保留片源/聊天记录） */
    /** 退出房间（来自播放页 exitPlayer）：断开同步连接并清掉本机房间状态 */
    private fun leaveRoomFromPlayer(scheduleIdleDestroy: Boolean = true) {
        cancelOwnerGoneChecks()
        cancelJoinVerify()
        val r = currentRoom
        if (scheduleIdleDestroy) handleLeavingRoom(r)
        try {
            syncClient?.stop()
        } catch (_: Exception) {
        }
        syncClient = null
        currentRoom = ""
        lastRemoteFile = ""
        roomOwnerName = ""
        PlayBridge.roomOwner = ""
        PlayBridge.currentFileId = ""
        PlayBridge.lastUsers = emptyList()
        PlayBridge.syncReportLocal = null
        PlayBridge.syncSetFile = null
        PlayBridge.syncAdoptFile = null
        PlayBridge.syncSendChat = null
        PlayBridge.syncSendSpeed = null
        PlayBridge.syncSendRoomDestroy = null
        PlayBridge.syncSendDirectLink = null
        PlayBridge.directLink = null
        PlayBridge.lastPublishedLink = null
        PlayBridge.lastRemoteSpeed = 0f
        PlayBridge.resetRoomState()
        roomFallbackBvid = ""
        roomFallbackPage = 1
        roomFallbackTried = true
        try {
            if (::tvHint.isInitialized) tvHint.text = "尚未加入房间"
            if (::chipUsers.isInitialized) chipUsers.setUsers(emptyList())
            refreshRooms()
        } catch (_: Exception) {
        }
        log("已退出房间 $r，已断开同步连接")
    }

    private fun reconnectSyncWithNewName() {
        val room = currentRoom
        if (room.isEmpty()) return
        val res = PlayBridge.result?.takeIf { it.bvid.isNotBlank() } ?: currentResult?.takeIf { it.bvid.isNotBlank() }
        if (res != null) connectSync(room, res, keepChat = true)
        else connectSyncRoomOnly(room, toast = false, keepChat = true)
    }

    private fun refreshSyncServerRow() {
        if (!::tvSyncServer.isInitialized) return
        val h = LocalStore.syncHost(this)
        val tag = if (h == LocalStore.DEFAULT_SYNC_HOST) "公共" else "自建"
        tvSyncServer.text = "同步服务器：$h:${LocalStore.SYNC_PORT}（$tag）· 点击修改"
    }

    private fun refreshShareLinkRow() {
        if (!::tvShareLink.isInitialized) return
        val on = LocalStore.shareDirectLink(this)
        tvShareLink.text = "房主代取链下发：${if (on) "开" else "关"}（成员免各自解析 · 点击切换）"
    }

    private fun showSyncServerDialog() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("同步服务器", "手机与电脑需连接同一台 Syncplay 服务器，才能进入同一房间。")
        val card = sheet.section()
        val et = Ios.field(this, "syncplay.pl 或电脑局域网 IP", LocalStore.syncHost(this@MainActivity)).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        Ios.addRow(card, et, 0)
        sheet.footer("默认使用公共服务器 syncplay.pl；局域网自建可填电脑 IP（电脑需运行 syncplayServer.exe，端口 ${LocalStore.SYNC_PORT}）。")
        sheet.addTop(20, Ios.fillButton(this, "保存") {
            LocalStore.setSyncHost(this@MainActivity, et.text.toString())
            refreshSyncServerRow()
            sheet.dismiss()
            Toast.makeText(this@MainActivity, "已保存：${LocalStore.syncHost(this@MainActivity)}:${LocalStore.SYNC_PORT}", Toast.LENGTH_SHORT).show()
        })
        val other = Ios.card(this)
        Ios.addRow(other, Ios.cardTextButton(this, "恢复默认") {
            LocalStore.setSyncHost(this@MainActivity, LocalStore.DEFAULT_SYNC_HOST)
            refreshSyncServerRow()
            et.setText(LocalStore.DEFAULT_SYNC_HOST)
            Toast.makeText(this@MainActivity, "已恢复默认同步服务器", Toast.LENGTH_SHORT).show()
        })
        sheet.addTop(12, other)
        sheet.show()
    }

    // ============ 弹幕源管理（端侧能力，仅本机保存） ============

    /**
     * 「弹幕源」管理页：内置 B站登录搜索（默认开）+ 自建御坂/弹弹play 兼容源。
     * 弹幕源不进 Syncplay、不随房间传；每端按可用能力自动降级、逐片匹配。
     */
    private fun showDanmakuSourcesSheet() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("弹幕源", "给夸克影视匹配弹幕；按设备可用能力自动降级，不随房间传输。")

        val builtin = sheet.section("内置")
        val biliSw = IosSwitch(this).apply {
            setChecked(LocalStore.biliSearchDanmaku(this@MainActivity))
            onChanged = { on ->
                LocalStore.setBiliSearchDanmaku(this@MainActivity, on)
                Toast.makeText(this@MainActivity,
                    if (on) "已启用 B站登录搜索弹幕" else "已关闭 B站登录搜索弹幕",
                    Toast.LENGTH_SHORT).show()
            }
        }
        Ios.addRow(builtin, Ios.switchRow(this, "B站登录搜索",
            subtitle = "搜番剧 / 电影 / UP → cid，零配置可用", sw = biliSw), 12)

        val sources = LocalStore.danmakuSources(this)
        val custom = sheet.section("自建弹幕源")
        if (sources.isEmpty()) {
            Ios.addRow(custom, Ios.row(this, "还没有自建弹幕源",
                subtitle = "点击下方添加御坂 / 弹弹play 兼容地址"), 12)
        } else {
            sources.forEach { src ->
                val sw = IosSwitch(this).apply {
                    setChecked(src.enabled)
                    onChanged = { on ->
                        LocalStore.setDanmakuSourceEnabled(this@MainActivity, src.id, on)
                        Toast.makeText(this@MainActivity,
                            if (on) "已启用：${src.name}" else "已停用：${src.name}",
                            Toast.LENGTH_SHORT).show()
                    }
                }
                Ios.addRow(custom, Ios.switchRow(this, src.name,
                    subtitle = "已配置 · 点按编辑地址", sw = sw,
                    onClick = { showDanmakuSourceEditSheet(src) }), 12)
            }
        }
        Ios.addRow(custom, Ios.row(this, "＋ 添加弹幕源",
            titleColor = Ios.BLUE,
            onClick = { showDanmakuSourceEditSheet(null) }), 12)

        val upd = sheet.section("弹幕源清单热更新")
        Ios.addRow(upd, Ios.row(this, "清单版本",
            subtitle = "v${DanmakuManifest.version()}${if (DanmakuManifest.updated().isNotEmpty()) " · ${DanmakuManifest.updated()}" else " · 内置基线"}"), 12)
        Ios.addRow(upd, Ios.row(this, "清单地址（可留空）",
            subtitle = if (DanmakuManifest.remoteUrl(this).isEmpty()) "未设置 · 用内置在线清单" else "已设置 · 点按修改",
            titleColor = Ios.BLUE,
            onClick = { showManifestUrlSheet() }), 12)
        Ios.addRow(upd, Ios.row(this, "立即检查清单更新",
            titleColor = Ios.BLUE,
            onClick = {
                Thread {
                    val ok = DanmakuManifest.refresh(this@MainActivity)
                    runOnUiThread {
                        Toast.makeText(this@MainActivity,
                            if (ok) "已更新到 v${DanmakuManifest.version()}" else "当前已是最新 v${DanmakuManifest.version()}（网络不可达则用内置基线）",
                            Toast.LENGTH_SHORT).show()
                        showDanmakuSourcesSheet()
                    }
                }.start()
            }), 12)

        sheet.footer("自建源填御坂 / 弹弹play 兼容 API 地址，仅本机保存、按设备能力自动匹配；含 Token 的地址请勿公开分享。清单热更新只需改远端 JSON，接口失效无需重装。")
        sheet.onDismiss = { meScroll.removeAllViews(); meScroll.addView(buildMePage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        sheet.show()
    }

    /** 设置弹幕源清单热更新地址（Gitee 公开仓库 raw 链接） */
    private fun showManifestUrlSheet() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("弹幕源清单地址", "留空默认用内置在线清单（自动热更新）；也可填自己的 Gitee/GitHub raw 地址覆盖。")
        val card = sheet.section()
        val et = Ios.field(this, "https://gitee.com/.../raw/main/danmaku-manifest.json",
            DanmakuManifest.remoteUrl(this))
        Ios.addRow(card, et, 0)
        Ios.addRow(card, Ios.cardTextButton(this, "保存并检查更新") {
            DanmakuManifest.setRemoteUrl(this@MainActivity, et.text.toString())
            Thread {
                val ok = DanmakuManifest.refresh(this@MainActivity)
                runOnUiThread {
                    Toast.makeText(this@MainActivity,
                        if (ok) "已更新到 v${DanmakuManifest.version()}" else "已保存，当前 v${DanmakuManifest.version()}",
                        Toast.LENGTH_SHORT).show()
                    showDanmakuSourcesSheet()
                }
            }.start()
        }, 0)
        sheet.show()
    }

    /** 添加或编辑一条自建弹幕源 */
    private fun showDanmakuSourceEditSheet(edit: LocalStore.DanmakuSource?) {
        val sheet = IosSheet.create(this)
        sheet.largeTitle(if (edit == null) "添加弹幕源" else "编辑弹幕源",
            "御坂 / 弹弹play 兼容 API，填到 /api/v1/<Token> 这一层。")
        val card = sheet.section()
        val etName = Ios.field(this, "名称（如 御坂弹幕）", edit?.name ?: "御坂弹幕")
        Ios.addRow(card, etName, 0)
        val etUrl = Ios.field(this, "http://192.168.5.10:7768/api/v1/<Token>", edit?.url ?: "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        Ios.addRow(card, etUrl, 0)
        sheet.footer("示例：http://192.168.5.10:7768/api/v1/lMypvXY1UVSHrbGH8yJh。仅本机保存，不上传、不随房间下发给他人；公网暴露请务必用 HTTPS 并设调用上限。")

        sheet.addTop(20, Ios.fillButton(this, "保存") {
            val name = etName.text.toString().trim()
            val url = etUrl.text.toString().trim().trimEnd('/')
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                Toast.makeText(this@MainActivity, "地址需以 http:// 或 https:// 开头", Toast.LENGTH_SHORT).show()
                return@fillButton
            }
            if (edit == null) {
                LocalStore.addDanmakuSource(this@MainActivity, name.ifEmpty { "自建弹幕源" }, url)
                Toast.makeText(this@MainActivity, "已添加弹幕源", Toast.LENGTH_SHORT).show()
            } else {
                LocalStore.removeDanmakuSource(this@MainActivity, edit.id)
                LocalStore.addDanmakuSource(this@MainActivity, name.ifEmpty { "自建弹幕源" }, url)
                Toast.makeText(this@MainActivity, "已保存弹幕源", Toast.LENGTH_SHORT).show()
            }
            sheet.dismiss()
            showDanmakuSourcesSheet()
        })
        if (edit != null) {
            val actions = Ios.card(this)
            Ios.addRow(actions, Ios.cardTextButton(this, "删除该弹幕源", Ios.RED) {
                LocalStore.removeDanmakuSource(this@MainActivity, edit.id)
                sheet.dismiss()
                showDanmakuSourcesSheet()
                Toast.makeText(this@MainActivity, "已删除：${edit.name}", Toast.LENGTH_SHORT).show()
            })
            sheet.addTop(12, actions)
        }
        sheet.show()
    }

    /** 屏蔽关键词：逗号/换行/分号分隔，命中即不显示 */
    private fun showBlockWordsSheet() {
        val sheet = IosSheet.create(this)
        sheet.largeTitle("屏蔽关键词", "包含这些词的弹幕将不显示，支持逗号、换行或分号分隔。")
        val card = sheet.section()
        val et = Ios.field(this, "输入要屏蔽的关键词（每行一个或用逗号分隔）",
            LocalStore.danmakuBlockWords(this), singleLine = false).apply {
            minLines = 4
        }
        Ios.addRow(card, et, 0)
        sheet.footer("多个关键词使用逗号、换行或分号分隔；留空即不屏蔽。保存后立即对当前弹幕生效。")
        sheet.addTop(20, Ios.fillButton(this, "保存") {
            LocalStore.setDanmakuBlockWords(this@MainActivity, et.text.toString())
            if (::danmakuView.isInitialized) danmakuView.reprocess()
            Toast.makeText(this@MainActivity, "已保存屏蔽关键词", Toast.LENGTH_SHORT).show()
            sheet.dismiss()
            meScroll.removeAllViews()
            meScroll.addView(buildMePage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        sheet.show()
    }

    /** 中文简繁转换：仅转换弹幕文字显示，不改变原弹幕数据 */
    private fun showConvertPicker() {
        IosPicker.show(this, "中文简繁转换",
            listOf("不转换", "转简体", "转繁体"),
            LocalStore.danmakuConvertMode(this).coerceIn(0, 2),
            footer = "只转换弹幕的显示文字，不影响原弹幕与房间同步。") { idx ->
            LocalStore.setDanmakuConvertMode(this@MainActivity, idx)
            if (::danmakuView.isInitialized) danmakuView.reprocess()
            meScroll.removeAllViews()
            meScroll.addView(buildMePage(), MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun refreshQuarkRow() {
        if (!::tvQuarkSub.isInitialized) return
        val hasCookie = LocalStore.quarkCookie(this).isNotEmpty()
        tvQuarkTitle.text = if (hasCookie) "夸克网盘 · 已填 Cookie" else "夸克网盘"
        tvQuarkSub.text = if (hasCookie) "点击浏览我的网盘 · 会员满速取直链" else "填 Cookie 浏览我的网盘 · 会员满速"
    }

    // ============ 夸克网盘「我的网盘」浏览器 ============
    /**
     * 填 Cookie → 列出自己网盘目录 → 点视频取会员直链并播放。
     * Cookie 是账号级凭证，仅保存在本机 LocalStore；拉流时随 Referer/UA 一起交给 libmpv。
     * 若当前已在同步房间，选片会自动 Set.file(quark|fid) + 下发直链（含 Cookie）给成员，
     * 成员复用房主会员身份拉流，避免各自没会员限速。
     */
    private fun showQuarkBrowser() {
        hideKeyboard()
        QuarkBrowserSheet.show(this, uiScope) { cookie, file, sub -> playQuarkFile(cookie, file, sub) }
    }

    /** 选一个夸克视频：取会员直链 → 构造夸克片源 → 若已在房间则建房/同步，否则开独立播放器 */
    private fun playQuarkFile(cookie: String, file: QuarkParser.QuarkFile, sub: QuarkParser.QuarkFile? = null) {
        if (cookie.isEmpty()) {
            Toast.makeText(this, "请先填写夸克 Cookie", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在获取会员播放流：${file.name}" + if (sub != null) "（附带字幕）" else "", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            try {
                val link = withContext(Dispatchers.IO) { QuarkParser.getDownloadUrl(cookie, file.fid) }
                LocalStore.setQuarkCookie(this@MainActivity, cookie)
                refreshQuarkRow()
                val series = LocalStore.quarkSeries(this@MainActivity, file.fid)
                val pages = if (series != null && series.parts.size >= 2)
                    series.parts.mapIndexed { i, p -> BiliParser.Page(i.toLong() + 1, i + 1, p.name, 0) }
                else listOf(BiliParser.Page(0L, 1, file.name, link.durationSec))
                val title = if (series != null && series.parts.size >= 2) series.dirName else file.name
                val curPart = series?.parts?.firstOrNull { it.fid == file.fid }
                val res = BiliParser.Result(
                    bvid = "quark|${file.fid}", cid = 0L, title = title,
                    pages = pages,
                    playUrl = link.url, videoUrl = null, audioUrl = null, isDash = false,
                    quality = 0, acceptQuality = listOf(0), durationSec = link.durationSec,
                    sourceKind = "quark", sourceFid = file.fid,
                    httpCookie = link.cookie.ifEmpty { cookie }, httpReferrer = QuarkParser.REFERER, httpUserAgent = QuarkParser.UA,
                    subFid = curPart?.subFid ?: sub?.fid.orEmpty(), subName = curPart?.subName ?: sub?.name.orEmpty(),
                    quarkRes = link.resolution, quarkAvail = link.available
                )
                log("夸克取链：${link.resolution} ${if (link.isHls) "会员HLS" else "原文件兜底"} dur=${link.durationSec}" +
                    if (pages.size > 1) " · 共 ${pages.size} P" else "")
                currentResult = res
                pageIndex = if (series != null && series.parts.size >= 2)
                    (series.parts.indexOfFirst { it.fid == file.fid } + 1).coerceAtLeast(1) else 1
                val room = if (syncClient != null && currentRoom.isNotEmpty()) currentRoom else generateRoomCode()
                log("夸克选片：${file.name} · 房间 $room")
                bindRoom(room, res)
            } catch (e: Exception) {
                log("夸克取链失败：${e.message}")
                Toast.makeText(this@MainActivity, "取直链失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun joinRoomFromInput() {
        val raw = etRoom.text.toString().trim()
        if (raw.isEmpty()) return
        hideKeyboard()
        // 支持把好友发来的邀请链接（甚至整段分享文案）直接粘贴到房间码输入框加入
        if (extractInviteUri(raw) != null) {
            applyInviteText(raw)
            return
        }
        val (code, pin) = parseRoomInput(raw)
        if (!LocalStore.isValidRoomCode(code)) {
            Toast.makeText(this, "房间码应为 6 位字母或数字（或 房间码-进房码）", Toast.LENGTH_SHORT).show()
            return
        }
        if (pin.isNotEmpty()) LocalStore.setRoomPin(this, code, pin)
        // 「加入房间」= 进入该房间本身：连同步服务器并进播放页；有房主片源自动跟随，没有就等待房主选片
        joinRoomWithoutSource(code)
    }

    /** 房间码规范化：去掉全部空白并转大写（避免带空格的房间码连到另一个空房间） */
    private fun normRoom(raw: String): String = LocalStore.normRoom(raw)

    // ============ 加入房间前校验：房间是否存在（避免输错房间码也能进空房间） ============

    /** 校验宽限：连接服务器 + 收到首次成员列表通常 <1.5s，5 秒仍只有自己即判为房间不存在 */
    private val JOIN_VERIFY_TIMEOUT_MS = 5000L
    private var pendingJoinRoom = ""
    /** 等待校验期间自动加入「我的房间」的占位记录：校验失败时移除，避免残留无效房间 */
    private var pendingJoinAutoAdded = false

    private val joinVerifyRunnable = Runnable {
        val code = pendingJoinRoom
        if (code.isEmpty() || code != currentRoom) return@Runnable
        val users = PlayBridge.lastUsers
        if (hasOtherUser(users)) {
            confirmJoinVerified(code, users)
            return@Runnable
        }
        log("房间 $code 无其他成员在线，判定不存在或已解散，取消加入")
        val wasAuto = pendingJoinAutoAdded
        pendingJoinRoom = ""
        pendingJoinAutoAdded = false
        if (wasAuto) {
            try { LocalStore.removeRoom(this, code) } catch (_: Exception) {}
        }
        // 播放页可能已并行打开（进房不阻塞起播）：先让它退出，否则会留在等待态空房间
        val inPlayer = PlayBridge.playerOnRoomDestroyed
        if (inPlayer != null) inPlayer() else leaveRoomFromPlayer(scheduleIdleDestroy = false)
        val hint = if (code.contains('B') || code.contains('8')) "（注意 8 与 B 不要看混）" else ""
        Toast.makeText(this, "房间 $code 不存在或已解散，请检查房间码$hint", Toast.LENGTH_LONG).show()
    }

    private fun hasOtherUser(users: List<String>): Boolean =
        users.any { it.isNotBlank() && it != myName && Avatars.stripSelfSuffix(it) != myName }

    /** 校验通过：仅取消超时兜底。进房不阻塞起播，播放页已在 joinRoomWithoutSource 立即打开 */
    private fun confirmJoinVerified(code: String, users: List<String>) {
        if (pendingJoinRoom != code) return
        cancelJoinVerify()
        log("房间 $code 校验通过（在线 ${users.size} 人）")
    }

    private fun cancelJoinVerify() {
        handler.removeCallbacks(joinVerifyRunnable)
        pendingJoinRoom = ""
        pendingJoinAutoAdded = false
    }

    // ============ 房间销毁：房主与成员全部退出后 5 分钟销毁，销毁后无法重建 ============

    /** 离开房间时调用：房间里只剩自己/已无人 → 登记 5 分钟后销毁；还有人在线则取消 */
    private fun handleLeavingRoom(prevRoom: String) {
        val r = normRoom(prevRoom)
        if (r.isEmpty()) return
        if (PlayBridge.lastUsers.size <= 1) LocalStore.scheduleRoomDestroy(this, r)
        else LocalStore.cancelRoomDestroy(this, r)
        armDestroyTimer()
    }

    /** 房主消失后的分级确认：20 秒先弹轻提示（不解散），150 秒（2.5 分钟）仍不在线才自动解散。
     *  期间房主重连回到 List 会 cancelOwnerGoneChecks() 取消两级定时器，避免网络抖动误判。 */
    private val OWNER_GONE_TOAST_MS = 20000L
    private val OWNER_GONE_DISSOLVE_MS = 150000L
    private fun cancelOwnerGoneChecks() {
        handler.removeCallbacks(ownerGoneRunnable)
        handler.removeCallbacks(ownerOfflineToastRunnable)
        // 注意：这里不 clearing 等待态——onUsers 每秒都会进来，房主仍离线时不能误清横幅。
        // 等待态只在「房主回到 List」或房间真正结束时清除。
    }
    private val ownerOfflineToastRunnable = Runnable {
        val owner = roomOwnerName
        val code = currentRoom
        if (code.isEmpty() || owner.isEmpty() || owner == myName) return@Runnable
        if (PlayBridge.lastUsers.contains(owner)) return@Runnable
        Toast.makeText(this, "房主暂时离线，等待重连…", Toast.LENGTH_SHORT).show()
    }
    private val ownerGoneRunnable = Runnable {
        val owner = roomOwnerName
        val code = currentRoom
        if (code.isEmpty() || owner.isEmpty() || owner == myName) return@Runnable
        if (PlayBridge.lastUsers.contains(owner)) return@Runnable
        // 4.1 房主离线等待语义（SyncWe 式）：不再解散房间、不写 room_destroyed、不清 PIN——
        // 那正是「房主网络抖 2.5 分钟 → 房间被误解散 → 房间码+口令永久进不去」的根因。
        // 改为通知播放页暂停+横幅，保持连接与心跳；房主回到 List 后 cancelOwnerGoneChecks 清等待态，
        // 播放由房主 paused=false 状态经 applyGlobalState 自动复播。
        log("房主 $owner 已离线，房间 $code 进入等待（不解散），恢复后自动继续")
        enterOwnerWaiting(owner)
    }

    // 房主离线等待态标记（成员端；房主自己不会进入）
    private var ownerWaiting = false

    private fun enterOwnerWaiting(owner: String) {
        if (ownerWaiting) return
        ownerWaiting = true
        PlayBridge.playerOnOwnerWaiting?.invoke(true)
        Toast.makeText(this, "房主 $owner 离线，已暂停播放，等 TA 回来自动继续", Toast.LENGTH_LONG).show()
    }

    private fun exitOwnerWaitingIfAny() {
        if (!ownerWaiting) return
        ownerWaiting = false
        PlayBridge.playerOnOwnerWaiting?.invoke(false)
    }

    /** 房主解散/离线：立即销毁房间，并让前台播放页/本机退出房间 */
    private fun dissolveRoomByOwner(toastMsg: String) {
        cancelOwnerGoneChecks()
        exitOwnerWaitingIfAny()
        cancelJoinVerify()
        val code = currentRoom
        val inPlayer = PlayBridge.playerOnRoomDestroyed
        if (inPlayer != null) inPlayer() else leaveRoomFromPlayer()
        if (code.isNotEmpty()) {
            try { LocalStore.destroyRoomNow(this, code) } catch (_: Exception) {}
        }
        if (toastMsg.isNotEmpty()) Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private val destroyRunnable = Runnable {
        val n = LocalStore.processPendingDestroy(this)
        if (n > 0) {
            log("已销毁 $n 个空房间（5 分钟无人）")
            try { refreshRooms() } catch (_: Exception) {}
        }
        armDestroyTimer()
    }

    private fun armDestroyTimer() {
        handler.removeCallbacks(destroyRunnable)
        val pending = LocalStore.pendingDestroyDeadlines(this)
        if (pending.isEmpty()) return
        val next = pending.values.minOrNull() ?: return
        handler.postDelayed(destroyRunnable, (next - System.currentTimeMillis()).coerceAtLeast(0L))
    }

    private fun joinRoomWithoutSource(rawRoom: String) {
        val room = normRoom(rawRoom)
        if (room.isEmpty()) return
        if (!LocalStore.isValidRoomCode(room)) {
            Toast.makeText(this, "房间码应为 6 位字母或数字", Toast.LENGTH_SHORT).show()
            return
        }
        if (LocalStore.isRoomDestroyed(this, room)) {
            Toast.makeText(this, "房间 $room 已销毁，无法重建", Toast.LENGTH_SHORT).show()
            return
        }
        // 有人重新进入该房间：取消待销毁
        LocalStore.cancelRoomDestroy(this, room)
        myName = currentNickname()
        currentRoom = room
        ownerWaiting = false
        etRoom.setText(room)
        // 保留该房间上次的片源记录（不要用「等待选片」覆盖），用作 List 快照无片源时的恢复回退
        val keep = LocalStore.rooms(this).firstOrNull { it.code.equals(room, true) }
        val src = LocalStore.roomSource(this, room)
        roomFallbackBvid = src?.bvid?.takeIf { it.isNotBlank() }
            ?: keep?.bvid?.takeIf { it.isNotBlank() }
            ?: ""
        roomFallbackPage = ((if (src?.bvid?.isNotBlank() == true) src.page else keep?.page) ?: 1).coerceAtLeast(1)
        roomFallbackTried = false
        if (keep == null) {
            LocalStore.upsertRoom(
                this,
                LocalStore.RoomEntry(room, src?.title?.takeIf { roomFallbackBvid.isNotEmpty() } ?: "等待选片",
                    roomFallbackBvid, roomFallbackPage, System.currentTimeMillis())
            )
        } else {
            LocalStore.upsertRoom(this, keep.copy(ts = System.currentTimeMillis()))
        }
        refreshRooms()
        cancelJoinVerify()
        connectSyncRoomOnly(room)
        switchHomeTab(TAB_ROOMS)
        // 立即打开等待片源播放页（不因存在性校验而延迟起播）：
        // 播放页 onCreate 后才会注册 PlayBridge.playerOnRemoteFile，List 快照到达时才能把房主片源
        // 直接交给 followRemoteFile 跟随。若把 launchWaiting 推迟到 onUsers 之后，List 里的
        // onRemoteFileList 会先于播放页 onCreate 到达而被 MainActivity 丢弃，只能干等下一次
        // Set.file/List 广播（Syncplay 不周期性广播 List），表现就是「加入房间缓冲变得很长」。
        PlayerActivity.launchWaiting(this, room, currentQn)
        try { copyToClipboard(roomPasscode(room)) } catch (_: Exception) {}
        if (!isOwner) {
            // 加入别人的房间：后台并行校验房间是否存在（不阻塞打开播放页/跟随片源）。
            // 5 秒内 onUsers 出现其他成员即校验通过；超时仍只有自己 → 判定房间不存在或已解散，退出并提示。
            pendingJoinRoom = room
            pendingJoinAutoAdded = keep == null
            handler.removeCallbacks(joinVerifyRunnable)
            handler.postDelayed(joinVerifyRunnable, JOIN_VERIFY_TIMEOUT_MS)
            log("并行校验房间 $room 是否存在（等待房主/成员上线）…")
            Toast.makeText(this, "已进入房间 $room，房间号已复制到剪贴板", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "已进入房间 $room，房间号已复制到剪贴板", Toast.LENGTH_SHORT).show()
        }
    }

    /** 进入房间核心：解析片源（如有）→ 播放 → 连同步 → 进入播放页 */
    private fun startJoin(room: String, bvid: String?, page: Int) {
        myName = currentNickname()
        currentRoom = room
        etRoom.setText(room)
        val rawUrl = etUrl.text.toString().trim()
        val target = bvid ?: currentResult?.bvid ?: rawUrl
        // 夸克私有文件的 bvid=quark|fid，不能进 BiliParser.parse；直接走无片源进房等房主直链
        if (target.isEmpty() || target.startsWith("quark|")) {
            joinRoomWithoutSource(room)
            return
        }
        val effectivePage = if (bvid == null && currentResult != null) pageIndex else page
        btnJoinRoom.isEnabled = false
        btnJoinRoom.text = "加入中"
        uiScope.launch {
            try {
                val cookie = BiliLogin.getCookie(this@MainActivity)
                log("解析中（${BiliParser.Quality.name(currentQn)}）…")
                val res = withContext(Dispatchers.IO) {
                    BiliParser.parse(target, effectivePage, currentQn, cookie, maxAllowedQn())
                }
                currentResult = res
                pageIndex = effectivePage.coerceIn(1, res.pages.size)
                recoverFailures = 0
                etUrl.setText("https://www.bilibili.com/video/${res.bvid}")
                playResult(res)
                connectSync(room, res)
                LocalStore.upsertRoom(
                    this@MainActivity,
                    LocalStore.RoomEntry(room, res.title, res.bvid, pageIndex, System.currentTimeMillis())
                )
                showVideoInfo(res)
                refreshRooms()
                log("解析成功：${res.title} · ${BiliParser.Quality.name(res.quality)}" +
                    (if (res.isDash) "（DASH 音视频合流）" else "（单文件 MP4）"))
                openPlayer(res, pageIndex, currentQn, room)
            } catch (e: Exception) {
                log("解析失败：${e.message}")
                Toast.makeText(this@MainActivity, "解析失败：${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                btnJoinRoom.text = "加入"
                updateJoinRoomButton()
            }
        }
    }

    /** 已解析片源直接开房间：保存房间 → 播放 → 连同步 → 进播放页 */
    private fun bindRoom(room: String, res: BiliParser.Result) {
        myName = currentNickname()
        currentRoom = room
        // 二重验证：建房（成为房主）时生成 4 位进房 PIN，编进 Syncplay 房间名实现服务端原生隔离；
        // 已存在 PIN 的房间复用旧 PIN，避免房主重进导致已发出的邀请链接失效
        if (LocalStore.requirePin(this) && LocalStore.roomPin(this, room).isEmpty()) {
            LocalStore.setRoomPin(this, room, LocalStore.genPin())
        }
        // 创建房间者 = 房主：记录本地并广播 OWNER 给成员
        roomOwnerName = myName
        LocalStore.setRoomOwner(this, room, myName)
        etRoom.setText(room)
        playResult(res)
        connectSync(room, res)
        LocalStore.upsertRoom(
            this,
            LocalStore.RoomEntry(room, res.title, res.bvid, res.pages.getOrNull(pageIndex - 1)?.page ?: 1, System.currentTimeMillis())
        )
        showVideoInfo(res)
        refreshRooms()
        log("已开房间 $room · ${res.title}")
        openPlayer(res, pageIndex, currentQn, room)
    }

    /** 「开个房间」弹层：粘贴邀请链接 / B站链接 → 进房或新开房 */
    private fun createRoomFromRawInput(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) {
            Toast.makeText(this, "请先粘贴邀请链接或视频直链", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = extractInviteUri(text)
        if (uri != null) {
            applyInviteParams(
                uri.getQueryParameter("room")?.trim().orEmpty(),
                uri.getQueryParameter("bvid")?.trim().orEmpty(),
                uri.getQueryParameter("page")?.toIntOrNull() ?: 1,
                uri.getQueryParameter("pin")?.trim().orEmpty()
            )
            return
        }
        val bvid = BiliParser.extractBvidOrEmpty(text)
        if (bvid.isEmpty()) {
            Toast.makeText(this, "没识别出 B 站视频或邀请链接", Toast.LENGTH_SHORT).show()
            return
        }
        etUrl.setText("https://www.bilibili.com/video/$bvid")
        switchHomeTab(TAB_SOURCES)
        createRoomAndPlay(text)
    }

    /** 解析一段链接后新开房间：生成房间码 → 连 Syncplay → 进播放页（手机端做房主） */
    private fun createRoomAndPlay(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        hideKeyboard()
        Toast.makeText(this, "正在解析并开房间…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            try {
                val page = BiliParser.extractPage(text)
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val res = withContext(Dispatchers.IO) {
                    BiliParser.parse(text, page, currentQn, cookie, maxAllowedQn())
                }
                pageIndex = page.coerceIn(1, res.pages.size)
                currentResult = res
                recoverFailures = 0
                etUrl.setText("https://www.bilibili.com/video/${res.bvid}")
                showVideoInfo(res)
                val room = generateRoomCode()
                bindRoom(room, res)
            } catch (e: Exception) {
                log("开房失败：${e.message}")
                Toast.makeText(this@MainActivity, "开房失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 体验片：B 站搜索关键词取第一个视频 → 直接播放 */
    private fun createRoomWithDemo(keyword: String) {
        Toast.makeText(this, "正在为「$keyword」找片源…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            try {
                val bvid = withContext(Dispatchers.IO) { BiliParser.searchFirstVideo(keyword) }
                if (bvid == null) {
                    Toast.makeText(this@MainActivity, "没搜到合适的体验片，请手动粘贴链接", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                etUrl.setText("https://www.bilibili.com/video/$bvid")
                switchHomeTab(TAB_SOURCES)
                createRoomAndPlay("https://www.bilibili.com/video/$bvid")
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "体验片获取失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun generateRoomCode(): String {
        // 去掉易看混的字符（B/8、S/5、Z/2、Q/O/0、I/1 等）：实测成员把 8 看成 B 输成错码导致「房间已销毁/不存在」
        val chars = "ACDEFHJKMNPRTUVWXY34679"
        return (1..6).map { chars[kotlin.random.Random.nextInt(chars.length)] }.joinToString("")
    }

    private fun currentNickname(): String {
        val saved = LocalStore.nickname(this)
        if (saved.isNotEmpty()) return saved
        val n = "观众${(Math.random() * 9000 + 1000).toInt()}"
        LocalStore.setNickname(this, n)
        return n
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(rootFrame.windowToken, 0)
    }

    private fun showKeyboard(v: View) {
        v.requestFocus()
        v.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }, 150)
    }

    private fun changePage(target: Int) {
        if (currentRoom.isNotEmpty() && !isOwner) {
            Toast.makeText(this, "只有房主可以切换分P", Toast.LENGTH_SHORT).show()
            return
        }
        val res = currentResult ?: run { log("请先解析视频"); return }
        val idx = target.coerceIn(1, res.pages.size)
        if (idx == pageIndex) return
        uiScope.launch {
            try {
                log("切换分 P $idx …")
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val newRes = withContext(Dispatchers.IO) {
                    BiliParser.parse("https://www.bilibili.com/video/${res.bvid}", idx, currentQn, cookie, maxAllowedQn())
                }
                currentResult = newRes
                pageIndex = idx
                recoverFailures = 0
                showVideoInfo(newRes)
                playResult(newRes, autoPlay = currentPage == PAGE_PLAYER || player?.isPlaying == true)
                if (currentRoom.isEmpty() || isOwner) {
                    syncClient?.setFile("bili|${newRes.bvid}|${newRes.cid}", newRes.durationSec.toDouble())
                } else {
                    syncClient?.adoptFile("bili|${newRes.bvid}|${newRes.cid}", newRes.durationSec.toDouble())
                }
                if (syncEnabled) handler.postDelayed({ syncClient?.sendStateNow() }, 300)
            } catch (e: Exception) {
                log("切 P 失败：${e.message}")
                Toast.makeText(this@MainActivity, "切 P 失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun reloadQuality() {
        val res = currentResult ?: return
        val pos = player?.currentPosition ?: 0L
        val playing = player?.isPlaying == true
        uiScope.launch {
            try {
                log("切换画质到 ${BiliParser.Quality.name(currentQn)} …")
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val newRes = withContext(Dispatchers.IO) {
                    BiliParser.parse("https://www.bilibili.com/video/${res.bvid}", pageIndex, currentQn, cookie, maxAllowedQn())
                }
                currentResult = newRes
                recoverFailures = 0
                showVideoInfo(newRes)
                playResult(newRes, autoPlay = playing || currentPage == PAGE_PLAYER)
            } catch (e: Exception) {
                log("切换画质失败：${e.message}")
            }
        }
    }

    private fun showVideoInfo(res: BiliParser.Result) {
        if (res.isQuark) {
            val syncTxt = if (syncEnabled) "同步中" else "独立播放"
            tvInfo.text = "夸克网盘 · 会员直链 · $syncTxt" +
                (if (currentRoom.isNotEmpty()) " · 房间 $currentRoom" else "")
            tvPage.text = "夸克"
            tvPTitle.text = res.title
            tvPSub.text = "夸克网盘 · $syncTxt"
            tvPInfoTitle.text = res.title
            tvPInfoSub.text = "夸克 · 会员直链"
            tvQualityBadge.text = "夸克"
            videoPlaceholder.visibility = View.GONE
            sourceResultBox.visibility = View.VISIBLE
            tvSourceTitle.text = res.title
            tvSourceMeta.text = "夸克网盘 · 会员直链"
            btnEnterPlayer.text = "▶ 立即播放"
            return
        }
        val part = res.pages.getOrNull(pageIndex - 1)?.part ?: ""
        val qName = BiliParser.Quality.name(res.quality)
        val mode = if (res.isDash) "DASH" else "MP4"
        val syncTxt = if (syncEnabled) "同步中" else "独立播放"
        tvInfo.text = "$qName · $mode · ${res.pages.size} 个分 P · $syncTxt" +
            if (currentRoom.isNotEmpty()) " · 房间 $currentRoom" else ""
        tvPage.text = "P$pageIndex/${res.pages.size}"
        tvPTitle.text = res.title
        tvPSub.text = "P$pageIndex${if (part.isNotEmpty()) " $part" else ""} · $qName · $mode · $syncTxt"
        tvPInfoTitle.text = part.ifEmpty { res.title }
        tvPInfoSub.text = "EXO · $mode · $qName · P$pageIndex/${res.pages.size}"
        tvQualityBadge.text = qName
        videoPlaceholder.visibility = View.GONE
        // 片源页预览卡
        sourceResultBox.visibility = View.VISIBLE
        tvSourceTitle.text = res.title
        tvSourceMeta.text = listOf(res.owner, fmtDuration(res.durationSec), qName)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        CoverLoader.load(this, res.cover, ivSourceCover)
        rebuildPagesRow(res)
        btnEnterPlayer.text = "▶ 立即播放"
        LocalStore.addHistory(
            this,
            LocalStore.HistoryEntry(res.bvid, res.title, res.cover, res.owner, res.durationSec, System.currentTimeMillis())
        )
        refreshHistory()
    }

    private fun rebuildPagesRow(res: BiliParser.Result) {
        pagesRow.removeAllViews()
        if (res.pages.size <= 1) return
        for (p in res.pages) {
            val sel = p.page == pageIndex
            pagesRow.addView(AppUi.tv(this, "P${p.page} ${p.part}", 12f, if (sel) AppUi.ON_PRIMARY else AppUi.TEXT2, bold = sel).apply {
                background = AppUi.rounded(this@MainActivity, if (sel) AppUi.PRIMARY else AppUi.SURFACE2, 14)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(160)
                isClickable = true
                setOnClickListener { changePage(p.page) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8)
            })
        }
    }

    /** 带 B 站防盗链头的 DataSource（供单文件与 DASH 共用），增大读超时+自动重连 */
    private fun makeDataSource(cookie: String): DefaultDataSource.Factory {
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("Referer", "https://www.bilibili.com/")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                    .apply { if (cookie.isNotEmpty()) header("Cookie", cookie) }
                    .build()
                chain.proceed(req)
            }.build()
        return DefaultDataSource.Factory(this, OkHttpDataSource.Factory(okHttp))
    }

    private fun playResult(res: BiliParser.Result, autoPlay: Boolean = true) {
        playingBvid = res.bvid
        // 独立播放器（libmpv）已经从 MainActivity 完全接管播放：这里不再给遗留 ExoPlayer 设置片源/自动播放。
        // 之前 setMediaSource + prepare 会让它在后台悄悄出声，与 mpv 叠成「双重唱」。
        stopLegacyPlayer()
        if (!res.isQuark) loadDanmaku(res)
    }

    /** 彻底静音并停掉遗留 ExoPlayer（mpv 是唯一播放器，杜绝两路音频同时响） */
    private fun stopLegacyPlayer() {
        val p = player ?: return
        try {
            p.volume = 0f
            p.pause()
            p.stop()
            p.clearMediaItems()
        } catch (_: Exception) {
        }
    }

    // ============ 弹幕 ============
    private fun loadDanmaku(res: BiliParser.Result) {
        if (danmakuCid == res.cid && danmakuView.itemCount > 0) return
        danmakuCid = res.cid
        danmakuView.clearItems()
        uiScope.launch {
            try {
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val items = withContext(Dispatchers.IO) { BiliDanmaku.fetch(res.cid, cookie) }
                if (danmakuCid == res.cid) {
                    danmakuView.setItems(items)
                    log("弹幕已加载：${items.size} 条")
                    syncDanmakuNow()
                }
            } catch (e: Exception) {
                log("弹幕加载失败：${e.message}")
            }
        }
    }

    private fun syncDanmakuNow() {
        player?.let { danmakuView.setPosition(it.currentPosition) }
    }

    private val danmakuTick = object : Runnable {
        override fun run() {
            if (!danmakuLoopActive) return
            player?.let { if (it.isPlaying) danmakuView.setPosition(it.currentPosition) }
            handler.postDelayed(this, 16)
        }
    }

    private fun ensureDanmakuLoop() {
        val should = currentPage == PAGE_PLAYER && danmakuOn && player?.isPlaying == true
        if (should && !danmakuLoopActive) {
            danmakuLoopActive = true
            handler.post(danmakuTick)
        } else if (!should) {
            danmakuLoopActive = false
        }
    }

    /** 播放中断自动续播：重新解析直链、从断点恢复，限次退避 */
    private fun maybeRecover(reason: String) {
        val res = currentResult ?: return
        val now = System.currentTimeMillis()
        if (now - lastRecoverAt < 1500) return
        lastRecoverAt = now
        val pos = player?.currentPosition ?: 0L
        val wasPlaying = player?.isPlaying == true && !pausedByUser
        recoverFailures++
        if (recoverFailures > 4) {
            log("播放连续中断 $recoverFailures 次，已停止自动恢复；请切换画质或重新加入房间")
            return
        }
        log("播放中断（$reason），正在第 $recoverFailures 次续播…")
        uiScope.launch {
            try {
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val fresh = withContext(Dispatchers.IO) {
                    BiliParser.parse("https://www.bilibili.com/video/${res.bvid}", pageIndex, currentQn, cookie, maxAllowedQn())
                }
                currentResult = fresh
                playResult(fresh, autoPlay = wasPlaying)
                player?.seekTo(pos)
                player?.playbackParameters = PlaybackParameters(userSpeed)
                if (wasPlaying) player?.play()
                syncDanmakuNow()
                log("已从 ${fmt(pos)} 恢复播放 · ${BiliParser.Quality.name(fresh.quality)}")
            } catch (e: Exception) {
                log("续播解析失败：${e.message}")
                handler.postDelayed({ maybeRecover("retry") }, 3000)
            }
        }
    }

    private fun initPlayer() {
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(makeDataSource("")))
            .build().apply {
                // 遗留 ExoPlayer 永不出声（播放全部交给 PlayerActivity 的 mpv）
                volume = 0f
                setVideoTextureView(videoView)
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        when (state) {
                            Player.STATE_READY -> {
                                bufferingSince = 0L
                                recoverFailures = 0
                                videoDurationMs = duration.coerceAtLeast(1)
                                if (syncEnabled) syncClient?.sendStateNow()
                            }
                            Player.STATE_BUFFERING -> {
                                if (bufferingSince == 0L) bufferingSince = System.currentTimeMillis()
                                if (currentPage == PAGE_PLAYER && controlsVisible) showControls(autoHide = true)
                            }
                            Player.STATE_ENDED -> bufferingSince = 0L
                        }
                    }
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        btnPlay.updateIcon(if (isPlaying) "pause" else "play", Color.WHITE)
                        if (!applyingRemote && syncEnabled) syncClient?.sendStateNow()
                        if (currentPage == PAGE_PLAYER) showControls(autoHide = isPlaying)
                        ensureDanmakuLoop()
                    }
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            val ar = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                            if (ar > 0f) videoWrap.aspectRatio = ar
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        log("播放错误：${error.errorCodeName}")
                        maybeRecover(error.errorCodeName)
                    }
                })
            }
        handler.postDelayed({ updateProgressTick() }, 500)
    }

    private fun updateProgressTick() {
        player?.let { p ->
            videoDurationMs = p.duration.coerceAtLeast(1)
            if (!seekingByUser) {
                seekBar.progress = ((p.currentPosition.toDouble() / videoDurationMs) * 1000).toInt().coerceIn(0, 1000)
            }
            tvTimeCur.text = fmt(p.currentPosition)
            tvTimeTotal.text = fmt(videoDurationMs)
            if (!p.isPlaying) danmakuView.setPosition(p.currentPosition)
            // 卡在缓冲超过 12 秒且无错误码时主动续播
            if (bufferingSince > 0L && p.playbackState == Player.STATE_BUFFERING &&
                System.currentTimeMillis() - bufferingSince > 12_000L) {
                bufferingSince = 0L
                maybeRecover("缓冲卡住")
            }
        }
        handler.postDelayed({ updateProgressTick() }, 500)
    }

    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
    }

    // ============ 同步 ============
    private fun connectSyncRoomOnly(rawRoom: String, toast: Boolean = true, keepChat: Boolean = false) {
        val room = normRoom(rawRoom)
        cancelJoinVerify()
        handleLeavingRoom(currentRoom)
        LocalStore.cancelRoomDestroy(this, room)
        syncClient?.stop()
        PlayBridge.lastRemoteSpeed = 0f
        PlayBridge.directLink = null
        PlayBridge.lastPublishedLink = null
        PlayBridge.resetRoomState()
        PlayBridge.nickname = myName
        PlayBridge.lastUsers = emptyList()
        if (!keepChat) PlayBridge.chatHistory.clear()
        PlayBridge.currentFileId = ""
        lastRemoteFile = ""
        PlayBridge.syncReportLocal = { doSeek -> syncClient?.reportState(doSeek) }
        PlayBridge.syncSetFile = { id, dur -> syncClient?.setFile(id, dur) }
        PlayBridge.syncAdoptFile = { id, dur -> syncClient?.adoptFile(id, dur) }
        PlayBridge.syncSendChat = { msg -> syncClient?.sendChat(msg) }
        PlayBridge.syncSendSpeed = { sp -> syncClient?.sendSpeed(sp) }
        PlayBridge.syncSendRoomDestroy = { syncClient?.sendRoomDestroy() }
        PlayBridge.syncSendRequestOwnerPlay = { syncClient?.sendRequestOwnerPlay() }
        PlayBridge.syncSendDirectLink = { dl ->
            if (LocalStore.shareDirectLink(this) || dl.sourceKind == "quark") {
                syncClient?.sendDirectLink(Gson().toJson(dl))
            }
        }
        // 房主身份：本机曾创建该房间（本地记录房主昵称==本机昵称）则仍为房主；否则清空等待 SYNCOWNER 广播
        val savedOwner = LocalStore.roomOwner(this, room)
        roomOwnerName = if (savedOwner == myName) savedOwner else ""
        // 同步给 PlayerActivity（退出判 amOwner、换源门禁、房主标记都读 PlayBridge.roomOwner）
        PlayBridge.roomOwner = roomOwnerName
        syncClient = SyncplayClient(LocalStore.syncHost(this), LocalStore.SYNC_PORT, myName,
            LocalStore.makeSyncRoom(this, room), syncCallbacks()).also {
            it.stateEnabled = syncEnabled
            it.roomOwner = roomOwnerName
            it.start("")
        }
        if (toast) Toast.makeText(this, "已进入房间 $room，等待房主播放视频", Toast.LENGTH_SHORT).show()
    }

    private fun connectSync(rawRoom: String, res: BiliParser.Result, keepChat: Boolean = false) {
        val room = normRoom(rawRoom)
        cancelJoinVerify()
        handleLeavingRoom(currentRoom)
        LocalStore.cancelRoomDestroy(this, room)
        currentRoom = room
        syncClient?.stop()
        PlayBridge.lastRemoteSpeed = 0f
        PlayBridge.resetRoomState()
        val fileId = if (res.isQuark) "quark|${res.sourceFid}" else "bili|${res.bvid}|${res.cid}"
        PlayBridge.nickname = myName
        PlayBridge.lastUsers = emptyList()
        if (!keepChat) PlayBridge.chatHistory.clear()
        lastRemoteFile = ""
        PlayBridge.currentFileId = ""
        // 本机自带片源进房：不需要「无片源回退」
        roomFallbackBvid = ""
        roomFallbackTried = true
        PlayBridge.syncReportLocal = { doSeek -> syncClient?.reportState(doSeek) }
        PlayBridge.syncSetFile = { id, dur -> syncClient?.setFile(id, dur) }
        PlayBridge.syncAdoptFile = { id, dur -> syncClient?.adoptFile(id, dur) }
        PlayBridge.syncSendChat = { msg -> syncClient?.sendChat(msg) }
        PlayBridge.syncSendSpeed = { sp -> syncClient?.sendSpeed(sp) }
        PlayBridge.syncSendRoomDestroy = { syncClient?.sendRoomDestroy() }
        PlayBridge.syncSendRequestOwnerPlay = { syncClient?.sendRequestOwnerPlay() }
        PlayBridge.syncSendDirectLink = { dl ->
            if (LocalStore.shareDirectLink(this) || dl.sourceKind == "quark") {
                syncClient?.sendDirectLink(Gson().toJson(dl))
            }
        }
        val savedOwner = LocalStore.roomOwner(this, room)
        roomOwnerName = if (savedOwner == myName) savedOwner else ""
        // 同步给 PlayerActivity（退出判 amOwner、换源门禁、房主标记都读 PlayBridge.roomOwner）
        PlayBridge.roomOwner = roomOwnerName
        syncClient = SyncplayClient(LocalStore.syncHost(this), LocalStore.SYNC_PORT, myName,
            LocalStore.makeSyncRoom(this, room), syncCallbacks()).also {
            it.stateEnabled = syncEnabled
            it.roomOwner = roomOwnerName
            it.start(fileId, res.durationSec.toDouble())
        }
    }

    private fun syncCallbacks() = object : SyncplayClient.Callbacks {
        override fun onStatus(text: String) = log(text)
        override fun onConnection(connected: Boolean) {
            if (connected) {
                log("✓ 已连接同步服务器，房间：$currentRoom")
                // 房主首次握手声明身份，成员据此标记「房主」并只跟随房主片源
                if (isOwner) syncClient?.sendOwner(myName)
                // 房主首条 applyResult 可能早于握手完成：握手成功后补发一次直链，确保成员收到 Set.file 前缓存已就位
                // 只补发「当前片源」的直链，绝不再把上一个淘汰片源的旧直链补发出去
                PlayBridge.lastPublishedLink?.takeIf {
                    it.fresh() && (PlayBridge.currentFileId.isEmpty() || it.fileId == PlayBridge.currentFileId)
                }?.let { dl ->
                    if (LocalStore.shareDirectLink(this@MainActivity) || dl.sourceKind == "quark") {
                        syncClient?.sendDirectLink(Gson().toJson(dl))
                        log("补发当前片源直链：${dl.fileId} q=${dl.quality}")
                    }
                }
            }
        }
        override fun onUsers(users: List<String>) {
            PlayBridge.lastUsers = users
            PlayBridge.playerOnUsers?.invoke(users)
            // 加入校验：房间里出现除自己以外的成员（房主/其他成员）→ 确认房间存在，进入等待片源播放页
            val pending = pendingJoinRoom
            if (pending.isNotEmpty() && pending == currentRoom && hasOtherUser(users)) {
                confirmJoinVerified(pending, users)
            }
            chipUsers.setUsers(users, roomOwnerName)
            tvHint.text = if (users.isEmpty()) "房间内暂无其他成员" else "在线 ${users.size} 人 · 进度实时同步"
            // 房主检测到新成员加入时补发 OWNER，确保后进成员也能识别房主
            if (isOwner) syncClient?.sendOwner(myName)
            // 成员端兜底：已知房主不在新成员列表里 → 延迟确认后按「房主已退出/房间解散」处理。
            // 即使 DESTROY 广播丢失（服务端瞬断/被过滤），成员也会跟着退出，不会留在空房间。
            val owner = roomOwnerName
            cancelOwnerGoneChecks()
            if (owner.isNotEmpty() && owner != myName && !users.contains(owner)) {
                // 分级：20 秒轻提示（不解散），150 秒仍不在线才解散；期间房主重连回 List 会取消两级定时器
                handler.postDelayed(ownerOfflineToastRunnable, OWNER_GONE_TOAST_MS)
                handler.postDelayed(ownerGoneRunnable, OWNER_GONE_DISSOLVE_MS)
            } else if (ownerWaiting && owner.isNotEmpty() && users.contains(owner)) {
                // 房主回到成员列表：清等待态；播放由房主 paused=false 状态经 applyGlobalState 自动复播
                exitOwnerWaitingIfAny()
            }
        }
        override fun onRoomOwner(nickname: String) {
            // 冲突保护：已有明确的在线房主时不接受其他人声明房主（房主改名后旧昵称已离线则可换新）
            val cur = roomOwnerName
            if (cur.isNotEmpty() && cur != nickname && cur != myName && PlayBridge.lastUsers.contains(cur)) {
                log("忽略冲突房主声明 $nickname（保留 $cur）")
                return
            }
            cancelOwnerGoneChecks()
            roomOwnerName = nickname
            syncClient?.roomOwner = nickname
            PlayBridge.roomOwner = nickname
            log("房主：$nickname")
            chipUsers.setUsers(PlayBridge.lastUsers, roomOwnerName)
            // 同步刷新前台播放页成员列表的「房主」后缀：
            // 之前只刷新首页 chipUsers，播放页要等下一次 onUsers 才带上房主标记（表现为要等一会儿才看到后缀）
            PlayBridge.playerOnRoomOwner?.invoke()
        }
        override fun onRoomDestroy() {
            // 房主解散房间：成员立即退房、关闭前台播放页并标记房间销毁（之后无法用该房间码重建）
            val code = currentRoom
            log("房主已解散房间 $code，自动退出")
            dissolveRoomByOwner(if (code.isNotEmpty()) "房主已解散房间，已自动退出" else "")
        }
        override fun onRequestOwnerPlay() {
            // 仅房主响应新成员的启播请求，交给前台播放页自动启播并上报播放态；
            // 房主未开播放页（首页内嵌播放器）时兜底：内嵌播放器起播并上报
            if (!isOwner) return
            val frontCb = PlayBridge.playerOnRequestOwnerPlay
            if (frontCb != null) {
                frontCb.invoke()
            } else {
                val p = player
                if (p != null && !p.isPlaying) {
                    p.play()
                    syncClient?.reportState(false)
                    log("新成员进房对齐进度，房主自动启播（首页内嵌播放器）")
                }
            }
        }
        override fun onRemoteSpeed(speed: Float) {
            PlayBridge.lastRemoteSpeed = speed
            PlayBridge.playerOnSpeed?.invoke(speed)
        }
        override fun onRemoteDirectLink(json: String) {
            // 夸克私有文件必须接收房主下发（不受本地开关限制）
            val want = LocalStore.shareDirectLink(this@MainActivity) || json.contains("\"sourceKind\":\"quark\"")
            if (!want) return
            try {
                val dl = Gson().fromJson(json, PlayBridge.DirectLink::class.java) ?: return
                if (!dl.fresh()) return
                // 即使播放页尚未创建，也先缓存直链；播放页 onCreate 后会读缓存起播。
                // 只保留 sentAt 更新的直链：换源后晚到的旧片源直链不得覆盖新片源直链
                val prevLink = PlayBridge.directLink
                if (prevLink == null || dl.sentAt >= prevLink.sentAt) PlayBridge.directLink = dl
                PlayBridge.playerOnDirectLink?.invoke(dl)
                log("收到房主直链：${dl.fileId} q=${dl.quality} dash=${dl.isDash}")
            } catch (e: Exception) {
                log("直链解析失败：${e.message}")
            }
        }
        override fun onChat(username: String, message: String) {
            PlayBridge.chatHistory.add(username to message)
            PlayBridge.playerOnChat?.invoke(username, message)
            appendChat(username, message, username != myName)
        }
        override fun getLocalState(): SyncplayClient.LocalState? {
            // 独立播放器在前台：状态由 PlayerActivity 提供（返回 null 表示等待片源/未参与同步，不上报）
            PlayBridge.playerLocalState?.let { return it() }
            val p = player
            return SyncplayClient.LocalState(
                position = (p?.currentPosition ?: 0L) / 1000.0,
                paused = p?.isPlaying != true,
                doSeek = manualSeek.also { manualSeek = false }
            )
        }
        override fun onGlobalState(position: Double, paused: Boolean, doSeek: Boolean, setBy: String?, messageAge: Double) {
            if (!syncEnabled) return
            // 记录房间当前进度（成员跟进时直接作为起播位置，避免从头加载再 seek）
            PlayBridge.recordRoomState(position, paused, messageAge)
            // 房主进度单独记录：切 P / 换源跟随新片源时起播位置只认房主进度，不用房间最长进度/旧集残留
            if (PlayBridge.roomOwner.isNotEmpty() && setBy == PlayBridge.roomOwner) {
                PlayBridge.recordOwnerState(position, paused, messageAge)
            }
            // 独立播放器在前台：远端状态交给 PlayerActivity 应用（含 messageAge 补偿与时间差修正）
            PlayBridge.playerOnGlobalState?.let { it(position, paused, doSeek, setBy, messageAge); return }
            if (setBy == myName) return
            val arrival = System.currentTimeMillis() / 1000.0
            applyRemoteState(position, paused, doSeek, messageAge, arrival)
        }
        override fun onRoomListState(position: Double, paused: Boolean, fromOwner: Boolean) {
            // List 快照带片源成员的进度：早于首条 State 广播写入，成员跟随起播直接对到房间进度，不回到开头
            PlayBridge.recordRoomState(position, paused, 0.0)
            // 房主已知时 List 快照的 alignPos 就是房主进度，同样记入房主进度基准
            if (fromOwner) PlayBridge.recordOwnerState(position, paused, 0.0)
            log("List 快照房间进度：pos=${position.toInt()}s paused=$paused fromOwner=$fromOwner")
        }
        override fun onRemoteFile(fileId: String) = handleRemoteFile(fileId, fromList = false)
        override fun onRemoteFileList(fileId: String) = handleRemoteFile(fileId, fromList = true)

        private fun handleRemoteFile(fileId: String, fromList: Boolean) {
            if (!fileId.startsWith("bili|") && !fileId.startsWith("quark|")) return
            // 独立播放器在前台/已注册：片源判定与跟随交给 PlayerActivity（它持有真实 currentFileId，
            // 等待片源时为 ""，不会因为首页残留的 currentResult 把房主片源误判为「已是当前片源」而丢弃）
            PlayBridge.playerOnRemoteFile?.let { it(fileId, fromList); return }
            if (fileId.startsWith("quark|")) {
                // 播放页可能还没 onCreate：缓存片源，播放页就绪后补跟随；同时等房主直链
                PlayBridge.pendingRoomFileId = fileId
                log("房主切换了夸克片源，进入播放页后自动跟随：$fileId")
                return
            }
            val cur = PlayBridge.currentFileId.ifEmpty { currentResult?.let { "bili|${it.bvid}|${it.cid}" } ?: "" }
            if (fileId == cur || fileId == lastRemoteFile) return
            lastRemoteFile = fileId
            val parts = fileId.split("|")
            val bvid = parts.getOrNull(1).orEmpty()
            val cid = parts.getOrNull(2)?.toLongOrNull()
            if (bvid.isEmpty()) return
            log("房主切换了片源：$bvid，正在同步…")
            loadRemoteSource(bvid, cid)
        }
        override fun onRoomListWithoutFile() {
            // 进房 List 快照里没有任何在线片源（例如只有本机曾在房间）：回退到本房间上次播放的片源。
            // 延迟 2.5s 再回退：房间其他成员可能只是网络闪断正在自动重连，若立刻用旧保存片源
            // 重新发布，会把房间里的最新片源覆盖回旧片源（并连累新用户跟随旧链接）。
            if (roomFallbackTried) return
            val fb = roomFallbackBvid
            if (fb.isEmpty()) return
            roomFallbackTried = true
            handler.postDelayed({
                if (PlayBridge.currentFileId.isNotEmpty() || PlayBridge.result != null) {
                    log("已有房间在线片源，取消回退旧片源 $fb")
                    return@postDelayed
                }
                log("房间暂无在线片源，恢复上次播放：$fb")
                val hook = PlayBridge.playerOnRestoreSource
                if (hook != null) hook(fb, roomFallbackPage)
                else handler.postDelayed({
                    if (PlayBridge.currentFileId.isEmpty() && PlayBridge.result == null) {
                        PlayBridge.playerOnRestoreSource?.invoke(fb, roomFallbackPage)
                    }
                }, 800)
            }, 2500)
        }
    }

    /** 跟随房主片源：按 Set 里的 bvid/cid 重新解析并加载（不重复上报 Set） */
    private fun loadRemoteSource(bvid: String, cid: Long?) {
        if (bvid.startsWith("quark|")) return
        uiScope.launch {
            try {
                val cookie = BiliLogin.getCookie(this@MainActivity)
                val res = withContext(Dispatchers.IO) {
                    var r = BiliParser.parse(bvid, 1, currentQn, cookie, maxAllowedQn())
                    if (cid != null && r.cid != cid) {
                        val hit = r.pages.firstOrNull { it.cid == cid }
                        if (hit != null && hit.page != 1) {
                            r = BiliParser.parse(bvid, hit.page, currentQn, cookie, maxAllowedQn())
                        }
                    }
                    r
                }
                currentResult = res
                pageIndex = res.pages.indexOfFirst { it.cid == res.cid }.let { if (it >= 0) it + 1 else 1 }
                recoverFailures = 0
                etUrl.setText("https://www.bilibili.com/video/${res.bvid}")
                playResult(res, autoPlay = true)
                // 跟随房主片源：只本地 adoptFile，成员绝不能把跟随到的片源再 Set.file 广播回房间
                syncClient?.adoptFile("bili|${res.bvid}|${res.cid}", res.durationSec.toDouble())
                showVideoInfo(res)
                LocalStore.upsertRoom(
                    this@MainActivity,
                    LocalStore.RoomEntry(currentRoom, res.title, res.bvid, pageIndex, System.currentTimeMillis())
                )
                refreshRooms()
                log("已同步房主片源：${res.title}")
                if (hasWindowFocus()) openPlayer(res, pageIndex, currentQn, currentRoom)
            } catch (e: Exception) {
                log("同步房主片源失败：${e.message}")
            }
        }
    }

    private fun applyRemoteState(position: Double, paused: Boolean, doSeek: Boolean, messageAge: Double, arrival: Double) {
        val p = player ?: return
        val now = System.currentTimeMillis()
        // 节流：避免两端互相广播造成 seek 震荡
        if (!doSeek && now - lastRemoteApplyAt < 700) return
        lastRemoteApplyAt = now
        val target = position + messageAge + (System.currentTimeMillis() / 1000.0 - arrival)
        val currentSec = p.currentPosition / 1000.0
        applyingRemote = true
        try {
            if (paused) {
                if (p.isPlaying) p.pause()
                if (doSeek || abs(currentSec - target) > 0.4) p.seekTo((target * 1000).toLong())
                p.playbackParameters = PlaybackParameters(userSpeed)
            } else {
                val diff = target - currentSec
                if (doSeek || abs(diff) > 1.5) {
                    p.seekTo((target * 1000).toLong())
                    p.playbackParameters = PlaybackParameters(userSpeed)
                } else if (abs(diff) > 0.15) {
                    val factor = (1f + (diff * 0.15f).toFloat()).coerceIn(0.9f, 1.1f)
                    p.playbackParameters = PlaybackParameters((userSpeed * factor).coerceIn(0.5f, 2.0f))
                } else {
                    p.playbackParameters = PlaybackParameters(userSpeed)
                }
                if (!p.isPlaying) p.play()
            }
            pausedByUser = false
            syncDanmakuNow()
        } finally {
            handler.postDelayed({ applyingRemote = false }, 60)
        }
    }

    // ============ 聊天 ============
    private fun sendChat() {
        val text = etChat.text.toString().trim()
        if (text.isEmpty()) return
        if (syncClient == null) { Toast.makeText(this, "请先加入房间", Toast.LENGTH_SHORT).show(); return }
        syncClient?.sendChat(text)
        PlayBridge.chatHistory.add(myName to text)
        appendChat(myName, text, true)
        etChat.setText("")
    }

    private fun appendChat(username: String, message: String, isMine: Boolean) {
        val bubble = TextView(this).apply {
            this.text = if (isMine) message else "$username：$message"
            textSize = 15f
            setTextColor(if (isMine) Color.WHITE else Ios.LABEL)
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = GradientDrawable().apply {
                setColor(if (isMine) Ios.BLUE else Ios.CARD)
                cornerRadius = dp(17).toFloat()
                if (!isMine) setStroke(maxOf(1, Ios.dpf(this@MainActivity, 0.5f)), 0xFFE2E2E7.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
                topMargin = dp(5)
                bottomMargin = dp(2)
            }
            maxWidth = (resources.displayMetrics.widthPixels * 0.78).toInt()
        }
        // 用外层 Row 控制靠左 / 靠右
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isMine) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        bubble.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        row.addView(bubble)
        chatContainer.addView(row)
        while (chatContainer.childCount > 60) chatContainer.removeViewAt(0)
        handler.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ============ 小窗模式（画中画） ============
    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            Toast.makeText(this, "当前设备不支持小窗模式", Toast.LENGTH_SHORT).show()
            return
        }
        if (currentPage != PAGE_PLAYER) return
        try {
            val w = videoWrap.width
            val h = videoWrap.height
            val ar = if (w > 0 && h > 0 && w.toFloat() / h <= 2.39f && w.toFloat() / h >= 1f / 2.39f) {
                Rational(w, h)
            } else Rational(16, 9)
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(ar)
                .build()
            if (!enterPictureInPictureMode(params)) {
                Toast.makeText(this, "小窗模式启动失败", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            log("小窗模式失败：${e.message}")
            Toast.makeText(this, "小窗模式启动失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            handler.removeCallbacks(hideControlsRunnable)
            controlsLayer.animate().cancel()
            controlsLayer.visibility = View.GONE
            controlsVisible = false
        } else if (currentPage == PAGE_PLAYER) {
            controlsLayer.visibility = View.VISIBLE
            controlsLayer.alpha = 1f
            showControls()
        }
    }

    override fun onBackPressed() {
        if (CreateRoomSheet.dismissActive()) return
        when {
            currentPage == PAGE_PLAYER -> showPage(PAGE_HOME)
            else -> super.onBackPressed()
        }
    }

    // ============ 辅助 ============
    private fun log(msg: String) {
        Log.d("BiliSync", msg)
        tvStatus.append("$msg\n")
        val max = 2500
        if (tvStatus.text.length > max) tvStatus.text = tvStatus.text.substring(tvStatus.text.length - max)
        try {
            val f = java.io.File(filesDir, "main.log")
            if (f.exists() && f.length() > 120_000) f.delete()
            f.appendText("${System.currentTimeMillis()} $msg\n")
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        loginQrJob?.cancel()
        danmakuLoopActive = false
        CreateRoomSheet.dismissActive()
        try { chatDialog?.dismiss() } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        // 只有当前活跃实例负责断开共享连接/清理桥，避免深链多实例时旧实例把新房间的连接掐断
        if (SyncplayHolder.owner === this) {
            SyncplayHolder.owner = null
            handleLeavingRoom(currentRoom)
            syncClient?.stop()
            PlayBridge.syncReportLocal = null
            PlayBridge.syncSetFile = null
            PlayBridge.syncAdoptFile = null
            PlayBridge.syncEnabledQuery = null
            PlayBridge.syncToggle = null
            PlayBridge.syncSendChat = null
            PlayBridge.syncSendSpeed = null
            PlayBridge.syncSendRoomDestroy = null
            PlayBridge.lastRemoteSpeed = 0f
            PlayBridge.resetRoomState()
            PlayBridge.playerOnChat = null
            PlayBridge.playerOnSpeed = null
            PlayBridge.playerOnLeaveRoom = null
        }
        player?.release()
        super.onDestroy()
    }

    /** 成员胶囊流式布局 */
    class FlowChipLayout(c: Context) : ViewGroup(c) {
        private val gap = IosUi.dp(c, 6)
        override fun onMeasure(wSpec: Int, hSpec: Int) {
            val maxW = MeasureSpec.getSize(wSpec) - paddingLeft - paddingRight
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                if (x + child.measuredWidth > maxW && x > 0) { x = 0; y += rowH + gap; rowH = 0 }
                x += child.measuredWidth + gap
                rowH = maxOf(rowH, child.measuredHeight)
            }
            setMeasuredDimension(resolveSize(paddingLeft + paddingRight + maxW, wSpec),
                resolveSize(paddingTop + paddingBottom + y + rowH, hSpec))
        }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l - paddingLeft - paddingRight
            var x = paddingLeft; var y = paddingTop; var rowH = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (x + child.measuredWidth > paddingLeft + maxW && x > paddingLeft) { x = paddingLeft; y += rowH + gap; rowH = 0 }
                child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
                x += child.measuredWidth + gap
                rowH = maxOf(rowH, child.measuredHeight)
            }
        }
        fun setUsers(users: List<String>, owner: String = "") {
            removeAllViews()
            val names = users.map { Avatars.stripSelfSuffix(it) }
            for (u in users) {
                val name = Avatars.stripSelfSuffix(u)
                val chip = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(IosUi.FILL)
                        cornerRadius = IosUi.px(context, 14)
                    }
                    setPadding(
                        IosUi.dp(context, 4), IosUi.dp(context, 4),
                        IosUi.dp(context, 10), IosUi.dp(context, 4)
                    )
                }
                chip.addView(Avatars.circle(context, name, 22, names))
                chip.addView(TextView(context).apply {
                    text = "  $u"
                    textSize = 13f
                    setTextColor(IosUi.LABEL)
                })
                if (owner.isNotEmpty() && Avatars.stripSelfSuffix(name) == owner) {
                    chip.addView(TextView(context).apply {
                        text = " 房主"
                        textSize = 10f
                        setTextColor(android.graphics.Color.WHITE)
                        background = GradientDrawable().apply {
                            setColor(IosUi.PINK)
                            cornerRadius = IosUi.px(context, 6)
                        }
                        setPadding(IosUi.dp(context, 4), IosUi.dp(context, 1),
                            IosUi.dp(context, 4), IosUi.dp(context, 1))
                    })
                }
                addView(chip)
            }
        }
    }

    companion object {
        const val PAGE_HOME = 0
        const val PAGE_PLAYER = 1
        const val TAB_ROOMS = 0
        const val TAB_SOURCES = 1
        const val TAB_ME = 2
        const val APP_VERSION = "0.48-clean.1"
        const val RELEASES_URL = "https://github.com/sky1483140308/BiliSync-Android/releases"
        const val LATEST_API = "https://api.github.com/repos/sky1483140308/BiliSync-Android/releases/latest"
        const val UPDATE_CHECK_KEY = "last_update_check_at"
        const val UPDATE_LATEST_TAG = "latest_release_tag"
    }
}
