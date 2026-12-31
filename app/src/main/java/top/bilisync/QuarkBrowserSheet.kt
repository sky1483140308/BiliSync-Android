package top.bilisync.clean

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.ImageView
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
        // 文件浏览器要展示较长列表：提高到屏高 90%，由浮层自身的滚动承载整页滚动
        sheet.maxHeightRatio = 0.9f
        sheet.largeTitle("夸克网盘", "登录后浏览我的私有文件，选片即可播放或同步给房间成员。")

        // ---- Cookie 输入区（默认折叠） ----
        val cookieWrap = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        cookieWrap.addView(Ios.tv(act, "登录", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            setPadding(dp(act, 32), dp(act, 24), dp(act, 32), dp(act, 8))
        })
        val cookieCard = Ios.card(act)
        val etCookie = EditText(act).apply {
            hint = "粘贴夸克 Cookie（须含 __pus / __puus）"
            setHintTextColor(Ios.TERTIARY)
            setTextColor(Ios.LABEL)
            setText(LocalStore.quarkCookie(act))
            textSize = Ios.Type.BODY
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT
            includeFontPadding = false
            setPadding(dp(act, 16), dp(act, 12), dp(act, 16), dp(act, 12))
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
        ).apply { leftMargin = dp(act, 16); rightMargin = dp(act, 16); bottomMargin = dp(act, 8) })
        cookieWrap.addView(Ios.tv(act, "或手动粘贴 Cookie（备用）", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            setPadding(dp(act, 32), 0, dp(act, 32), dp(act, 8))
        }, 2)
        cookieWrap.addView(Ios.tv(act,
            "获取方式：Chrome 登录 pan.quark.cn → F12 → Network → 点任意 drive-pc.quark.cn 请求 → 复制 Request Headers 里 Cookie 冒号后的完整值。",
            Ios.Type.CAPTION, Ios.SUBTITLE
        ).apply { setPadding(dp(act, 32), dp(act, 8), dp(act, 32), 0) })
        sheet.add(cookieWrap)

        // ---- 全盘搜索栏（iOS 风格：灰底圆角搜索框 + 清除 + 搜索） ----
        val searchBar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(act, 16), dp(act, 8), dp(act, 16), dp(act, 4))
        }
        val searchInput = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Ios.FILL)
                cornerRadius = Ios.dpf(act, 10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(act, 40), 1f)
            setPadding(dp(act, 12), 0, dp(act, 4), 0)
        }
        searchInput.addView(ImageView(act).apply {
            setImageDrawable(GlyphDrawable("search", Ios.SUBTITLE, dp(act, 16).toFloat()))
            layoutParams = LinearLayout.LayoutParams(dp(act, 16), dp(act, 16)).apply { rightMargin = dp(act, 8) }
        })
        val etSearch = EditText(act).apply {
            hint = "搜索文件名 / 片名（全盘）"
            setHintTextColor(Ios.TERTIARY)
            setTextColor(Ios.LABEL)
            textSize = Ios.Type.BODY
            isSingleLine = true
            background = null
            includeFontPadding = false
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchInput.addView(etSearch)
        val btnClear = TextView(act).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ios.Type.CAPTION)
            setTextColor(Ios.SUBTITLE)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(act, 36), dp(act, 36))
            isClickable = true
            IosUi.ripple(act)?.let { foreground = it }
            setOnClickListener { etSearch.setText("") }
        }
        searchInput.addView(btnClear)
        searchBar.addView(searchInput)
        val btnSearch = Ios.tv(act, "搜索", Ios.Type.SUB, Ios.BLUE).apply {
            setPadding(dp(act, 12), dp(act, 8), dp(act, 2), dp(act, 8))
            isClickable = true
            IosUi.ripple(act)?.let { foreground = it }
        }
        searchBar.addView(btnSearch)
        sheet.add(searchBar)

        // ---- 状态行 ----
        val tvStatus = Ios.tv(act, "", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            setPadding(dp(act, 16), dp(act, 16), dp(act, 16), dp(act, 8))
        }
        sheet.add(tvStatus)

        // ---- 文件列表卡片：直接铺在浮层内容流里，跟随 IosSheet 外层滚动 ----
        // 不能在浮层里再嵌一个固定高度 ScrollView：内层垂直滑动会被外层 ScrollView 拦截，
        // 结果只能看到前几条、滑不动也搜不到后面的文件。
        val listBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val listCard = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Ios.CARD)
                cornerRadius = Ios.dpf(act, Ios.Grid.CARD_R).toFloat()
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(act, 16); rightMargin = dp(act, 16) }
            addView(listBox, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        sheet.add(listCard)

        // ---- 底部换 Cookie 入口 ----
        var toggleCookie: (() -> Unit)? = null
        sheet.addTop(16, Ios.card(act).apply {
            Ios.addRow(this, Ios.cardTextButton(act, "更换 Cookie") { toggleCookie?.invoke() })
        })
        sheet.show()

        fun setCookieVisible(show: Boolean, status: String? = null) {
            cookieWrap.visibility = if (show) View.VISIBLE else View.GONE
            if (status != null) tvStatus.text = status
            sheet.resizeToContent()
        }

        val dirStack = ArrayDeque<Pair<String, String>>()
        dirStack.addLast("0" to "根目录")
        var page = 1
        var hasMorePages = false
        var loadDir: ((String, String, String, Int) -> Unit)? = null
        // 全盘搜索状态
        var searchMode = false
        var searchKeyword = ""
        var searchPage = 1
        var searchHasMore = false
        var doSearch: ((String, Int, Boolean) -> Unit)? = null

        fun addRow(row: View) {
            if (listBox.childCount > 0) listBox.addView(Ios.hairline(act, 52))
            listBox.addView(row)
        }

        fun renderFiles(files: List<QuarkParser.QuarkFile>, dirName: String, isSearch: Boolean = false, append: Boolean = false) {
            if (!append) listBox.removeAllViews()
            else if (listBox.childCount > 0) listBox.addView(Ios.hairline(act, 52))
            // 搜索结果里点文件夹 → 退出搜索、进入该目录浏览
            fun openSearchDir(f: QuarkParser.QuarkFile) {
                searchMode = false
                etSearch.setText("")
                btnClear.visibility = View.GONE
                dirStack.clear()
                dirStack.addLast("0" to "根目录")
                dirStack.addLast(f.fid to f.name)
                page = 1
                loadDir?.invoke(QuarkParser.cleanCookie(etCookie.text.toString()), f.fid, f.name, 1)
            }
            if (!isSearch && dirStack.size > 1) {
                addRow(Ios.row(act, "返回上级", value = dirName, titleColor = Ios.BLUE) {
                    dirStack.removeLast()
                    page = 1
                    val cur = dirStack.last()
                    loadDir?.invoke(QuarkParser.cleanCookie(etCookie.text.toString()), cur.first, cur.second, 1)
                })
            }
            // 整季剧集目录：按集数排序成 P1..Pn，仅房主可切；存 fid→集号 映射（只房主本机需要）
            // 搜索是跨目录全盘结果，不套「分 P 播放本目录」
            if (!isSearch && dirStack.size > 1) {
                val series = QuarkParser.seriesEpisodes(files)
                if (series.size >= 2) {
                    val cur = dirStack.last()
                    val dirName = QuarkParser.seriesTitle(cur.second)
                    val firstLabel = QuarkParser.episodeLabel(series.first().name) ?: "S01E01"
                    val lastLabel = QuarkParser.episodeLabel(series.last().name) ?: "P${series.size}"
                    addRow(LinearLayout(act).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        minimumHeight = dp(act, 56)
                        setPadding(dp(act, 16), dp(act, 8), dp(act, 16), dp(act, 8))
                        isClickable = true
                        IosUi.ripple(act)?.let { foreground = it }
                        addView(android.widget.ImageView(act).apply {
                            setImageDrawable(GlyphDrawable("film", Ios.BLUE, dp(act, 20).toFloat()))
                            layoutParams = LinearLayout.LayoutParams(dp(act, 24), dp(act, 24)).apply { rightMargin = dp(act, 12) }
                        })
                        addView(LinearLayout(act).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            addView(Ios.tv(act, "作为分 P 播放本目录 · ${series.size} 集", Ios.Type.BODY, Ios.LABEL))
                            addView(Ios.tv(act, "$firstLabel → $lastLabel · 按集数排序，仅房主可切 P", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
                                setPadding(0, dp(act, 4), 0, 0)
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
                if (!append) listBox.addView(Ios.tv(act,
                    if (isSearch) "没有找到匹配「$searchKeyword」的文件" else "该目录没有可播放的文件",
                    Ios.Type.SUB, Ios.SUBTITLE).apply {
                    minimumHeight = dp(act, Ios.Grid.ROW_H)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(act, 16), dp(act, 8), dp(act, 16), dp(act, 8))
                })
                sheet.resizeToContent()
                return
            }
            for (f in visible) {
                val sizeTxt = if (f.isDir) "文件夹" else fmtSize(f.size)
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = dp(act, Ios.Grid.ROW_H)
                    setPadding(dp(act, 16), dp(act, 8), dp(act, 16), dp(act, 8))
                    isClickable = true
                    IosUi.ripple(act)?.let { foreground = it }
                }
                row.addView(android.widget.ImageView(act).apply {
                    setImageDrawable(GlyphDrawable(if (f.isDir) "grid" else "film", if (f.isDir) Ios.TERTIARY else Ios.BLUE, dp(act, 20).toFloat()))
                    layoutParams = LinearLayout.LayoutParams(dp(act, 24), dp(act, 24)).apply { rightMargin = dp(act, 12) }
                })
                row.addView(Ios.tv(act, f.name, Ios.Type.BODY, Ios.LABEL).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                })
                row.addView(Ios.tv(act, sizeTxt, Ios.Type.CAPTION, Ios.SUBTITLE).apply { setPadding(dp(act, 8), 0, 0, 0) })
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
                        if (isSearch) {
                            openSearchDir(f)
                        } else {
                            dirStack.addLast(f.fid to f.name)
                            page = 1
                            val cur = dirStack.last()
                            loadDir?.invoke(ck, cur.first, cur.second, 1)
                        }
                    } else {
                        sheet.dismiss()
                        val matchedSub = QuarkParser.matchSubtitles(f.name, files).firstOrNull()
                        onPick(ck, f, matchedSub)
                    }
                }
                addRow(row)
            }
            if (isSearch && searchHasMore) {
                addRow(Ios.row(act, "加载更多结果", titleColor = Ios.BLUE) {
                    doSearch?.invoke(searchKeyword, searchPage + 1, true)
                })
            } else if (!isSearch && hasMorePages) {
                addRow(Ios.row(act, "加载下一页", titleColor = Ios.BLUE) {
                    page++
                    val cur = dirStack.last()
                    loadDir?.invoke(QuarkParser.cleanCookie(etCookie.text.toString()), cur.first, cur.second, page)
                })
            }
            // 目录/搜索结果异步回来后按内容重算浮层高度（不超过 90% 屏高，超出由浮层滚动）
            sheet.resizeToContent()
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

        doSearch = fun(keyword: String, pageNo: Int, append: Boolean) {
            val ck = QuarkParser.cleanCookie(etCookie.text.toString())
            if (ck.isEmpty()) {
                setCookieVisible(true, "请先填写夸克 Cookie")
                return
            }
            val kw = keyword.trim()
            if (kw.isEmpty()) return
            searchMode = true
            searchKeyword = kw
            searchPage = pageNo
            tvStatus.text = if (append) "正在加载更多「$kw」…" else "正在全盘搜索「$kw」…"
            btnSearch.isEnabled = false
            btnSearch.alpha = 0.5f
            scope.launch {
                try {
                    val res = withContext(Dispatchers.IO) { QuarkParser.search(ck, kw, pageNo, 50) }
                    LocalStore.setQuarkCookie(act, ck)
                    searchHasMore = res.hasMore
                    val visibleCount = res.files.count { it.isDir || it.isVideo }
                    setCookieVisible(false, "搜索「$kw」· ${if (append) "已追加" else "找到"} $visibleCount 个视频/文件夹")
                    renderFiles(res.files, kw, isSearch = true, append = append)
                } catch (e: Exception) {
                    val msg = e.message ?: "未知错误"
                    val expired = QuarkParser.looksLikeCookieExpired(msg)
                    tvStatus.text = if (expired) "Cookie 已失效，请重新粘贴后登录" else "搜索失败：$msg"
                    if (expired) setCookieVisible(true, "Cookie 已失效，请重新粘贴后登录")
                    Toast.makeText(act, "夸克搜索：$msg", Toast.LENGTH_LONG).show()
                } finally {
                    btnSearch.isEnabled = true
                    btnSearch.alpha = 1f
                }
            }
        }

        btnSearch.setOnClickListener {
            val kw = etSearch.text.toString().trim()
            if (kw.isEmpty()) {
                Toast.makeText(act, "请输入要搜索的文件名 / 片名", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            doSearch?.invoke(kw, 1, false)
        }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                btnSearch.performClick()
                true
            } else false
        }
        etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                btnClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                // 清空搜索框 → 回到当前目录浏览
                if (s.isNullOrEmpty() && searchMode) {
                    searchMode = false
                    val cur = dirStack.last()
                    val ck = QuarkParser.cleanCookie(etCookie.text.toString())
                    if (ck.isNotEmpty()) loadDir?.invoke(ck, cur.first, cur.second, 1)
                }
            }
        })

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
            setPadding(0, dp(act, 24), 0, dp(act, 16))
        }
        val iv = ImageView(act).apply {
            layoutParams = LinearLayout.LayoutParams(dp(act, 200), dp(act, 200))
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(dp(act, 8), dp(act, 8), dp(act, 8), dp(act, 8))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val tv = Ios.tv(act, "正在生成二维码…", Ios.Type.SUB, Ios.LABEL).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(act, 16), 0, 0)
        }
        qrBox.addView(iv); qrBox.addView(tv)
        qrCard.addView(qrBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        Ios.addRow(qrCard, Ios.tv(act, "打开手机「夸克 App」→ 扫一扫 → 确认登录。过期可点下方刷新。", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            gravity = Gravity.CENTER
            setPadding(dp(act, 16), dp(act, 4), dp(act, 16), dp(act, 16))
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
