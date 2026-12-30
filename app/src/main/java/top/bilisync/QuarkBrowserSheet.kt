package top.bilisync.clean

import android.app.Activity
import android.content.Context
import android.view.Gravity
import android.widget.ImageView
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 夸克网盘「我的网盘」浏览器（首页入口 / 播放页「更换视频 → 夸克」共用）。
 * 原生 iOS 风格页面：分组卡片 + 大标题；Cookie 输入区智能显隐（已保存有效 Cookie 时折叠）。
 */
object QuarkBrowserSheet {

    private fun dp(c: Context, v: Int) = Ios.dp(c, v)

    fun show(
        c: Context,
        scope: CoroutineScope,
        onPick: (cookie: String, file: QuarkParser.QuarkFile, sub: QuarkParser.QuarkFile?) -> Unit
    ) {
        val act = c as? Activity ?: return
        val sheet = IosSheet.create(act)
        sheet.largeTitle("夸克网盘", "登录后浏览我的私有文件，选片即可播放或同步给房间成员。")

        // ---- Cookie 输入区（默认折叠） ----
        val cookieWrap = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        cookieWrap.addView(Ios.tv(act, "登录", 13f, Ios.SUBTITLE).apply {
            setPadding(dp(act, 32), dp(act, 26), dp(act, 32), dp(act, 7))
        })
        val cookieCard = Ios.card(act)
        val etCookie = EditText(act).apply {
            hint = "粘贴夸克 Cookie（须含 __pus / __puus）"
            setHintTextColor(Ios.TERTIARY)
            setTextColor(Ios.LABEL)
            setText(LocalStore.quarkCookie(act))
            textSize = 15f
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT
            includeFontPadding = false
            setPadding(dp(act, 16), dp(act, 14), dp(act, 16), dp(act, 14))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        cookieCard.addView(etCookie)
        val btnLogin = Ios.cardTextButton(act, "登录并列出文件") { /* assigned below */ }
        Ios.addRow(cookieCard, btnLogin)
        cookieWrap.addView(cookieCard)
        // 扫码登录入口（推荐）：夸克 App 扫码自动获取 Cookie，过期后扫一下即可续期
        val btnScan = Ios.fillButton(act, "扫码登录夸克网盘（推荐）", AppUi.PRIMARY) {
            showQrDialog(act) { ck ->
                etCookie.setText(ck)
                btnLogin.performClick()
            }
        }.apply { setTextColor(AppUi.ON_PRIMARY) }
        cookieWrap.addView(btnScan, 1, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(act, 16); rightMargin = dp(act, 16); bottomMargin = dp(act, 6) })
        cookieWrap.addView(Ios.tv(act, "或手动粘贴 Cookie（备用）", 13f, Ios.SUBTITLE).apply {
            setPadding(dp(act, 32), 0, dp(act, 32), dp(act, 6))
        }, 2)
        cookieWrap.addView(Ios.tv(act,
            "获取方式：Chrome 登录 pan.quark.cn → F12 → Network → 点任意 drive-pc.quark.cn 请求 → 复制 Request Headers 里 Cookie 冒号后的完整值。",
            13f, Ios.SUBTITLE
        ).apply { setPadding(dp(act, 32), dp(act, 8), dp(act, 32), 0) })
        sheet.add(cookieWrap)

        // ---- 状态行 ----
        val tvStatus = Ios.tv(act, "", 13f, Ios.SUBTITLE).apply {
            setPadding(dp(act, 20), dp(act, 18), dp(act, 20), dp(act, 6))
        }
        sheet.add(tvStatus)

        // ---- 文件列表（固定高度可滚动卡片） ----
        val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(act).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listBox, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 320)
            ).apply {
                leftMargin = dp(act, 16)
                rightMargin = dp(act, 16)
            }
        }
        val listCard = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Ios.CARD)
                cornerRadius = Ios.dpf(act, 12).toFloat()
            }
            clipToOutline = true
            addView(scroll)
        }
        sheet.add(listCard)

        // ---- 底部换 Cookie 入口 ----
        var toggleCookie: (() -> Unit)? = null
        sheet.addTop(18, Ios.card(act).apply {
            Ios.addRow(this, Ios.cardTextButton(act, "更换 Cookie") { toggleCookie?.invoke() })
        })
        sheet.show()

        fun setCookieVisible(show: Boolean, status: String? = null) {
            cookieWrap.visibility = if (show) View.VISIBLE else View.GONE
            if (status != null) tvStatus.text = status
        }

        val dirStack = ArrayDeque<Pair<String, String>>()
        dirStack.addLast("0" to "根目录")
        var page = 1
        var hasMorePages = false
        var loadDir: ((String, String, String, Int) -> Unit)? = null

        fun addRow(row: View) {
            if (listBox.childCount > 0) listBox.addView(Ios.hairline(act, 52))
            listBox.addView(row)
        }

        fun renderFiles(files: List<QuarkParser.QuarkFile>, dirName: String) {
            listBox.removeAllViews()
            if (dirStack.size > 1) {
                addRow(Ios.row(act, "返回上级", value = dirName, titleColor = Ios.BLUE) {
                    dirStack.removeLast()
                    page = 1
                    val cur = dirStack.last()
                    loadDir?.invoke(QuarkParser.cleanCookie(etCookie.text.toString()), cur.first, cur.second, 1)
                })
            }
            // 整季剧集目录：按集数排序成 P1..Pn，仅房主可切；存 fid→集号 映射（只房主本机需要）
            if (dirStack.size > 1) {
                val series = QuarkParser.seriesEpisodes(files)
                if (series.size >= 2) {
                    val cur = dirStack.last()
                    val dirName = QuarkParser.seriesTitle(cur.second)
                    val firstLabel = QuarkParser.episodeLabel(series.first().name) ?: "S01E01"
                    val lastLabel = QuarkParser.episodeLabel(series.last().name) ?: "P${series.size}"
                    addRow(LinearLayout(act).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        minimumHeight = dp(act, 60)
                        setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
                        isClickable = true
                        IosUi.ripple(act)?.let { foreground = it }
                        addView(android.widget.ImageView(act).apply {
                            setImageDrawable(GlyphDrawable("film", Ios.BLUE, dp(act, 20).toFloat()))
                            layoutParams = LinearLayout.LayoutParams(dp(act, 22), dp(act, 22)).apply { rightMargin = dp(act, 12) }
                        })
                        addView(LinearLayout(act).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            addView(Ios.tv(act, "作为分 P 播放本目录 · ${series.size} 集", 15f, Ios.LABEL))
                            addView(Ios.tv(act, "$firstLabel → $lastLabel · 按集数排序，仅房主可切 P", 12f, Ios.SUBTITLE).apply {
                                setPadding(0, dp(act, 2), 0, 0)
                            })
                        })
                        setOnClickListener {
                            val ck = QuarkParser.cleanCookie(etCookie.text.toString())
                            if (ck.isEmpty()) { setCookieVisible(true, "请先填写夸克 Cookie"); return@setOnClickListener }
                            val parts = series.mapIndexed { i, f ->
                                val sub = QuarkParser.matchSubtitles(f.name, files).firstOrNull()
                                LocalStore.QuarkPart(f.fid, QuarkParser.episodeLabel(f.name) ?: "P${i + 1}",
                                    sub?.fid.orEmpty(), sub?.name.orEmpty())
                            }
                            LocalStore.setQuarkSeries(act, cur.first, dirName, parts)
                            val matchedSub = QuarkParser.matchSubtitles(series.first().name, files).firstOrNull()
                            sheet.dismiss()
                            onPick(ck, series.first(), matchedSub)
                        }
                    })
                }
            }
            val visible = files.filter { it.isDir || it.isVideo }
            if (visible.isEmpty()) {
                listBox.addView(Ios.tv(act, "该目录没有可播放的文件", 15f, Ios.SUBTITLE).apply {
                    setPadding(dp(act, 16), dp(act, 20), dp(act, 16), dp(act, 20))
                })
                return
            }
            for (f in visible) {
                val sizeTxt = if (f.isDir) "文件夹" else fmtSize(f.size)
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(act, 50)
                    setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10))
                    isClickable = true
                    IosUi.ripple(act)?.let { foreground = it }
                }
                row.addView(android.widget.ImageView(act).apply {
                    setImageDrawable(GlyphDrawable(if (f.isDir) "grid" else "film", if (f.isDir) Ios.TERTIARY else Ios.BLUE, dp(act, 19).toFloat()))
                    layoutParams = LinearLayout.LayoutParams(dp(act, 19), dp(act, 19)).apply { rightMargin = dp(act, 12) }
                })
                row.addView(Ios.tv(act, f.name, 17f, Ios.LABEL).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                })
                row.addView(Ios.tv(act, sizeTxt, 13f, Ios.SUBTITLE).apply { setPadding(dp(act, 8), 0, 0, 0) })
                if (f.isDir) row.addView(android.widget.ImageView(act).apply {
                    setImageDrawable(GlyphDrawable("chevronRight", Ios.TERTIARY, dp(act, 14).toFloat()))
                    layoutParams = LinearLayout.LayoutParams(dp(act, 14), dp(act, 14)).apply { leftMargin = dp(act, 6) }
                })
                row.setOnClickListener {
                    val ck = QuarkParser.cleanCookie(etCookie.text.toString())
                    if (ck.isEmpty()) {
                        setCookieVisible(true, "请先填写夸克 Cookie")
                        return@setOnClickListener
                    }
                    if (f.isDir) {
                        dirStack.addLast(f.fid to f.name)
                        page = 1
                        val cur = dirStack.last()
                        loadDir?.invoke(ck, cur.first, cur.second, 1)
                    } else {
                        sheet.dismiss()
                        val matchedSub = QuarkParser.matchSubtitles(f.name, files).firstOrNull()
                        onPick(ck, f, matchedSub)
                    }
                }
                addRow(row)
            }
            if (hasMorePages) {
                addRow(Ios.row(act, "加载下一页", titleColor = Ios.BLUE) {
                    page++
                    val cur = dirStack.last()
                    loadDir?.invoke(QuarkParser.cleanCookie(etCookie.text.toString()), cur.first, cur.second, page)
                })
            }
        }

        loadDir = fun(cookie: String, fid: String, title: String, pageNo: Int) {
            tvStatus.text = "正在读取目录…"
            btnLogin.isEnabled = false
            btnLogin.alpha = 0.5f
            scope.launch {
                try {
                    val folder = withContext(Dispatchers.IO) { QuarkParser.listAllFolder(cookie, fid) }
                    LocalStore.setQuarkCookie(act, cookie)
                    hasMorePages = false
                    val visibleCount = folder.files.count { it.isDir || it.isVideo }
                    setCookieVisible(false, "已登录 · $title · ${visibleCount} 个视频/文件夹（共 ${folder.files.size} 项）")
                    renderFiles(folder.files, title)
                } catch (e: Exception) {
                    val msg = e.message ?: "未知错误"
                    val expired = QuarkParser.looksLikeCookieExpired(msg)
                    tvStatus.text = if (expired) "Cookie 已失效，请重新粘贴后登录" else "读取失败：$msg"
                    if (expired) setCookieVisible(true, "Cookie 已失效，请重新粘贴后登录")
                    android.widget.Toast.makeText(act, "夸克：$msg", android.widget.Toast.LENGTH_LONG).show()
                } finally {
                    btnLogin.isEnabled = true
                    btnLogin.alpha = 1f
                }
            }
        }

        toggleCookie = {
            if (cookieWrap.visibility == View.VISIBLE && LocalStore.quarkCookie(act).isNotEmpty()) {
                setCookieVisible(false, "已保存 Cookie，可直接浏览")
            } else {
                setCookieVisible(true)
            }
        }

        btnLogin.setOnClickListener {
            val ck = QuarkParser.cleanCookie(etCookie.text.toString())
            if (ck.isEmpty()) {
                tvStatus.text = "请先填写夸克 Cookie"
                return@setOnClickListener
            }
            val cur = dirStack.last()
            page = 1
            loadDir?.invoke(ck, cur.first, cur.second, 1)
        }

        // 初始：已有登录 Cookie → 折叠输入区直接列目录；否则展开
        val saved = LocalStore.quarkCookie(act)
        if (QuarkParser.hasLoginFields(saved)) {
            setCookieVisible(false, "正在读取根目录…")
            loadDir?.invoke(saved, "0", "根目录", 1)
        } else {
            setCookieVisible(true, "填写 Cookie 后点击「登录并列出文件」")
        }
    }

    /**
     * 夸克扫码登录浮层（Clean UI 底部浮层，对齐 CreateRoomSheet 风格）：
     * 把手 + 30dp 圆角 + 分组卡 + 主题色，生成二维码 → 后台轮询 → 成功后回调 Cookie。
     */
    private fun showQrDialog(act: Activity, onCookie: (String) -> Unit) {
        val sheet = IosSheet.create(act).largeTitle("扫码登录夸克网盘", "用夸克 App 扫一扫并确认登录，Cookie 会自动填入")
        val qrCard = sheet.section(null)
        // 二维码必须白底黑码，独立白色容器，不随深色主题变色
        val qrBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(act, 22), 0, dp(act, 18))
        }
        val iv = ImageView(act).apply {
            layoutParams = LinearLayout.LayoutParams(dp(act, 200), dp(act, 200))
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(dp(act, 8), dp(act, 8), dp(act, 8), dp(act, 8))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val tv = Ios.tv(act, "正在生成二维码…", 14f, Ios.LABEL).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(act, 14), 0, 0)
        }
        qrBox.addView(iv); qrBox.addView(tv)
        qrCard.addView(qrBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        Ios.addRow(qrCard, Ios.tv(act, "打开手机「夸克 App」→ 扫一扫 → 确认登录。过期可点下方刷新。", 12f, Ios.SUBTITLE).apply {
            gravity = Gravity.CENTER
            setPadding(dp(act, 16), dp(act, 2), dp(act, 16), dp(act, 14))
        })
        sheet.footer("二维码约 5 分钟有效 · 关闭请点右上角 ✕")
        val btnCard = sheet.section(null)

        var polling = true
        var pollGen = 0
        var refreshAction: (() -> Unit)? = null
        val btnRefresh = Ios.cardTextButton(act, "刷新二维码") { refreshAction?.invoke() }
        Ios.addRow(btnCard, btnRefresh)
        sheet.onDismiss = { polling = false }
        sheet.show()

        fun startPoll(token: String, gen: Int) {
            Thread {
                while (polling && pollGen == gen) {
                    when (val r = QuarkLogin.poll(token)) {
                        is QuarkLogin.PollResult.Success -> {
                            polling = false
                            act.runOnUiThread {
                                sheet.dismiss()
                                android.widget.Toast.makeText(act, "夸克扫码登录成功", android.widget.Toast.LENGTH_SHORT).show()
                                onCookie(r.cookie)
                            }
                            return@Thread
                        }
                        is QuarkLogin.PollResult.Expired, is QuarkLogin.PollResult.Error -> {
                            if (pollGen != gen) return@Thread
                            polling = false
                            act.runOnUiThread {
                                tv.text = when (r) {
                                    is QuarkLogin.PollResult.Expired -> r.msg
                                    else -> (r as QuarkLogin.PollResult.Error).msg
                                }
                            }
                            return@Thread
                        }
                        is QuarkLogin.PollResult.Waiting -> act.runOnUiThread {
                            if (pollGen == gen) tv.text = r.msg
                        }
                    }
                }
            }.start()
        }
        fun loadQr() {
            val gen = ++pollGen
            polling = true
            tv.text = "正在生成二维码…"
            Thread {
                val s = QuarkLogin.generateQr()
                act.runOnUiThread {
                    if (gen != pollGen || !polling) return@runOnUiThread
                    if (s == null) {
                        tv.text = "生成二维码失败，请检查网络后点刷新"
                    } else {
                        s.bitmap?.let { iv.setImageBitmap(it) }
                        startPoll(s.token, gen)
                    }
                }
            }.start()
        }
        refreshAction = { loadQr() }
        loadQr()
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.1fGB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format("%.0fMB", bytes / (1024.0 * 1024))
        bytes >= 1024L -> String.format("%.0fKB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
