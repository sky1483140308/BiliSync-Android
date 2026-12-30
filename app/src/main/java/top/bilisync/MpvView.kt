package top.bilisync.clean

import android.content.Context
import android.view.SurfaceHolder
import android.view.SurfaceView
import `is`.xyz.mpv.MPVLib

/**
 * libmpv 渲染视图。
 * 解码 / 播放 / 音画同步 / 硬解回退 / 网络缓冲全部交给 mpv 内核（mpv-android 发布的 libmpv.so），
 * 这里只负责：把 Surface 交给 mpv，以及按需加载片源（支持 DASH 外挂音轨）。
 */
class MpvView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    companion object {
        /** B 站 CDN 对移动端 UA 的视频轨返回 403，必须用桌面 UA */
        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        /**
         * 默认解码方式：mediacodec-copy（硬解后拷回 gpu 渲染，避免 direct 直出在部分机型黑屏/花屏）。
         * 软解 1080P 在旧机/高刷屏上容易掉帧、A/V 不同步；硬解无画面时播放页会自动回退软解并记住该机型。
         */
        @Volatile
        var hwdecDefault: String = "mediacodec-copy"

        /** 内嵌字幕字号倍率（16sp=1.0），由播放页按持久化字号同步，初始化时应用 */
        @Volatile
        var subtitleScale: Double = 1.0
    }

    private var initialized = false
    private var surfaceReady = false

    private var pendingUrl: String? = null
    private var pendingAudio: String? = null
    /** 当前播放文件对应的 DASH 外挂音轨（在 FILE_LOADED 后用 audio-add 挂上） */
    private var currentAudio: String? = null
    private var pendingStartSec = 0.0
    private var pendingPaused = false
    private var pendingSpeed = 1.0
    /** 按片源切换的网络请求头（夸克私有文件需要 Cookie + Referer + 客户端 UA，B 站用默认） */
    private var pendingReferrer: String? = null
    private var pendingUserAgent: String? = null
    private var pendingCookie: String? = null

    fun initialize(configDir: String, cacheDir: String, caFile: String, refreshRate: Float) {
        if (initialized) return
        initialized = true

        MPVLib.create(context.applicationContext)
        MPVLib.setOptionString("sub-scale", subtitleScale.toString())
        MPVLib.setOptionString("config", "no")
        MPVLib.setOptionString("config-dir", configDir)
        for (opt in arrayOf("gpu-shader-cache-dir", "icc-cache-dir")) {
            MPVLib.setOptionString(opt, cacheDir)
        }

        // 视频输出（mpv-android 默认组合）
        MPVLib.setOptionString("profile", "fast")
        MPVLib.setOptionString("vo", "gpu")
        MPVLib.setOptionString("gpu-context", "android")
        MPVLib.setOptionString("opengl-es", "yes")
        if (refreshRate > 0f) MPVLib.setOptionString("display-fps-override", refreshRate.toString())

        // 解码：默认 mediacodec-copy 硬解（copy-back 走 gpu 渲染；direct 直出在部分机型会
        // "Both surface and native_window are NULL" / "Failed to render buffer" 导致只有声音没画面）。
        // 硬解异常（无画面）时播放页会自动回退 "no" 软解并记住；菜单里也能手动切换。
        MPVLib.setOptionString("hwdec", hwdecDefault)
        MPVLib.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")

        // 音频
        MPVLib.setOptionString("ao", "audiotrack,opensles")
        MPVLib.setOptionString("audio-set-media-role", "yes")

        // 网络
        MPVLib.setOptionString("tls-verify", "yes")
        MPVLib.setOptionString("tls-ca-file", caFile)
        MPVLib.setOptionString("user-agent", UA)
        MPVLib.setOptionString("referrer", "https://www.bilibili.com/")
        MPVLib.setOptionString("network-timeout", "12")
        // ffmpeg 层自动重连：CDN 偶发断流/丢包时自动续上，不必整段重新缓冲
        MPVLib.setOptionString("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")

        // 缓存（移动端收敛体积；readahead 留足余量，避免慢速 CDN 上频繁「缓冲中」）
        MPVLib.setOptionString("demuxer-readahead-secs", "20")
        MPVLib.setOptionString("cache-pause-wait", "1.5")
        MPVLib.setOptionString("demuxer-max-bytes", (96 * 1024 * 1024).toString())
        MPVLib.setOptionString("demuxer-max-back-bytes", (24 * 1024 * 1024).toString())

        // 干净环境：关掉 OSD/快捷键/记忆播放等
        MPVLib.setOptionString("osc", "no")
        MPVLib.setOptionString("osd-level", "0")
        // 内嵌字幕默认不自动显示（由播放页字幕面板选择，避免与本地叠加字幕同时出现）
        MPVLib.setOptionString("sid", "no")
        MPVLib.setOptionString("sub-auto", "no")
        MPVLib.setOptionString("input-default-bindings", "no")
        MPVLib.setOptionString("input-vo-keyboard", "no")
        MPVLib.setOptionString("save-position-on-quit", "no")
        MPVLib.setOptionString("msg-level", "all=info")

        MPVLib.init()

        // 与 mpv-android 一致：等 Surface 就绪后再强制建 VO
        MPVLib.setOptionString("force-window", "no")
        MPVLib.setOptionString("idle", "once")

        holder.addCallback(this)
    }

    /**
     * 播放一个片源。
     * @param url 视频地址（DASH 视频轨或单文件 MP4）
     * @param audioUrl DASH 音频轨地址（null 表示单文件自带音轨）
     * @param referrer 片源专属 Referer（夸克私有文件需要 https://pan.quark.cn/；null 用 B 站默认）
     * @param userAgent 片源专属 UA（夸克需要 Electron 客户端 UA；null 用默认桌面 UA）
     * @param cookie 片源专属 Cookie（夸克私有文件鉴权；null 清空自定义头）
     */
    fun play(
        url: String,
        audioUrl: String?,
        startSec: Double,
        paused: Boolean,
        speed: Double,
        referrer: String? = null,
        userAgent: String? = null,
        cookie: String? = null
    ) {
        pendingUrl = url
        pendingAudio = audioUrl
        pendingStartSec = if (startSec > 0) startSec else 0.0
        pendingPaused = paused
        pendingSpeed = speed
        pendingReferrer = referrer
        pendingUserAgent = userAgent
        pendingCookie = cookie
        if (surfaceReady) startPending()
    }

    private fun startPending() {
        val url = pendingUrl ?: return
        pendingUrl = null
        // 按片源切换网络请求头：mpv 的 user-agent / referrer / http-header-fields 均可在 init 后动态改，
        // 夸克私有文件必须带登录 Cookie + pan.quark.cn Referer + 客户端 UA，否则 CDN 直接 403。
        MPVLib.setOptionString("user-agent", pendingUserAgent ?: UA)
        MPVLib.setOptionString("referrer", pendingReferrer ?: "https://www.bilibili.com/")
        val ck = pendingCookie?.let { QuarkParser.cleanCookie(it) }.orEmpty()
        // mpv http-header-fields 是逗号分隔的 "Header: Value" 列表；这里只放 Cookie 一项
        // （夸克 Cookie 用分号分隔、不含逗号），Referer / UA 走各自独立选项。
        MPVLib.setOptionString("http-header-fields", if (ck.isEmpty()) "" else "Cookie: $ck")
        // 按片源切换网络/缓存参数：夸克私有文件多为 4K 高码率 MP4 + 带签名的临时直链，
        // 与 B 站 1080P DASH 的最佳参数不同，必须分开设置，否则 4K 会一直缓冲不出来：
        // 1) 禁 ffmpeg reconnect：夸克签名直链断流重连会重发 Range 请求，容易错位导致
        //    "corrupted STCO atom" / "avformat_open_input() failed" 加载失败；
        // 2) readahead 调小 + max-bytes 调大：4K 码率 40~100Mbps 时 20 秒读 ahead 需
        //    100~250MB，远超 96MB 会让 demuxer 永远填不满、一直卡「缓冲中」。
        val isQuarkSource = pendingReferrer == QuarkParser.REFERER || ck.isNotEmpty()
        if (isQuarkSource) {
            MPVLib.setOptionString("stream-lavf-o", "reconnect=0")
            MPVLib.setOptionString("demuxer-readahead-secs", "4")
            MPVLib.setOptionString("demuxer-max-bytes", (320 * 1024 * 1024).toString())
            MPVLib.setOptionString("cache-pause-wait", "0.4")
        } else {
            MPVLib.setOptionString("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5")
            MPVLib.setOptionString("demuxer-readahead-secs", "20")
            MPVLib.setOptionString("demuxer-max-bytes", (96 * 1024 * 1024).toString())
            MPVLib.setOptionString("cache-pause-wait", "1.5")
        }
        // 独立音轨（B 站 DASH 音视频分离）只记下来，等主文件 FILE_LOADED 后用 audio-add 挂上：
        // mpv 的 audio-file 只是 CLI 别名（OPT_CLI_ALIAS），init 之后 setOptionString 不生效，
        // 会导致 1080P DASH 只有画面没有声音。
        currentAudio = pendingAudio
        MPVLib.setOptionString("start", pendingStartSec.toString())
        MPVLib.setPropertyDouble("speed", pendingSpeed)
        MPVLib.setPropertyBoolean("pause", pendingPaused)
        MPVLib.command(arrayOf("loadfile", url, "replace"))
    }

    /** 主文件加载完成后由播放页调用：把 DASH 外挂音轨加进来并自动选中 */
    fun onFileLoaded() {
        val audio = currentAudio
        if (audio.isNullOrEmpty()) return
        MPVLib.command(arrayOf("audio-add", audio))
    }

    /** 停止播放并丢弃待播片源（退出播放页时立即静音） */
    fun stop() {
        pendingUrl = null
        pendingAudio = null
        currentAudio = null
        try {
            MPVLib.setPropertyBoolean("pause", true)
            MPVLib.command(arrayOf("stop"))
        } catch (_: Exception) {
        }
    }

    fun destroy() {
        try {
            holder.removeCallback(this)
            MPVLib.destroy()
        } catch (_: Exception) {
        }
    }

    // ---- SurfaceHolder.Callback ----

    override fun surfaceCreated(holder: SurfaceHolder) {
        MPVLib.attachSurface(holder.surface)
        MPVLib.setPropertyString("force-window", "yes")
        MPVLib.setPropertyString("vo", "gpu")
        surfaceReady = true
        startPending()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        MPVLib.setPropertyString("android-surface-size", "${width}x$height")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        MPVLib.setPropertyString("vo", "null")
        MPVLib.setPropertyString("force-window", "no")
        MPVLib.detachSurface()
    }
}
