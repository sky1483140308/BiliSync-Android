package top.bilisync.clean

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 底部弹层「开个房间」：B站视频解析入口 / 邀请链接填写 / 体验片 / 预览播放器。
 * 原生 iOS 风格（Page Sheet）：系统分组灰底 + 白色圆角卡片 + 大标题 + 大量留白。
 */
class CreateRoomSheet private constructor(private val act: Activity) {
    data class CurrentSource(val title: String)

    private var host: ViewGroup? = null
    private var overlay: FrameLayout? = null
    private var sheet: View? = null
    private var sheetHeight = 0
    private var closing = false
    private var active = false

    private fun dp(v: Int) = Ios.dp(act, v)

    private fun whiteCard(): LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Ios.CARD)
            cornerRadius = Ios.dpf(act, Ios.Grid.CARD_R).toFloat()
        }
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun close() {
        if (closing || !active) return
        closing = true
        val ov = overlay
        val sh = sheet
        val h = host
        sh?.animate()?.translationY(sheetHeight.toFloat())?.alpha(0f)?.setDuration(200)?.start()
        ov?.animate()?.alpha(0f)?.setDuration(200)?.withEndAction {
            h?.removeView(ov)
            if (active) {
                active = false
                if (companionActive === this) companionActive = null
            }
        }?.start()
    }

    private fun build(
        bottomInset: () -> Int,
        selected: CurrentSource?,
        onPickLink: () -> Unit,
        onQuark: () -> Unit,
        onInviteLink: (String) -> Unit,
        onDemo: (String) -> Unit,
        onHelp: () -> Unit
    ) {
        val dm = act.resources.displayMetrics
        sheetHeight = (dm.heightPixels * 0.82f).toInt()

        val host = act.findViewById<ViewGroup>(android.R.id.content) ?: return
        this.host = host
        val overlay = FrameLayout(act).apply {
            setBackgroundColor(0x66000000.toInt())
            isClickable = true
            setOnClickListener { close() }
        }
        this.overlay = overlay

        val sheet = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ios.BG)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sheetHeight).apply {
                gravity = Gravity.BOTTOM
            }
            setOnClickListener { }
            isClickable = true
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    val r = Ios.dpf(act, 16).toFloat()
                    outline.setRoundRect(0, 0, view.width, view.height + r.toInt(), r)
                }
            }
        }
        this.sheet = sheet
        sheet.translationY = sheetHeight.toFloat()

        // 顶部：拖动条 + 关闭按钮（关闭按钮热区 44dp，视觉圆 30dp）
        val topBar = FrameLayout(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        }
        topBar.addView(View(act).apply {
            background = GradientDrawable().apply {
                setColor(0xFFC5C5C7.toInt())
                cornerRadius = Ios.dpf(act, 2.5f).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(5), Gravity.CENTER).apply { topMargin = dp(10) }
        })
        topBar.addView(FrameLayout(act).apply {
            layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                rightMargin = dp(8)
            }
            isClickable = true
            foreground = IosUi.ripple(act)
            setOnClickListener { close() }
            addView(TextView(act).apply {
                text = "✕"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, Ios.Type.CAPTION)
                setTextColor(Ios.SUBTITLE)
                includeFontPadding = false
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Ios.FILL)
                }
                layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
            })
        })
        sheet.addView(topBar)

        val scroll = ScrollView(act).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28) + bottomInset())
        }
        scroll.addView(col, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        sheet.addView(scroll, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        // Header
        col.addView(Ios.tv(act, "开个房间", Ios.Type.VALUE, Ios.LABEL, 2).apply {
            setPadding(dp(8), 0, dp(8), 0)
        })
        col.addView(Ios.tv(act, "先选片从哪来，选好视频就能生成房间码", Ios.Type.SUB, Ios.SUBTITLE).apply {
            setPadding(dp(8), dp(8), dp(8), dp(16))
        })

        // 片源：B 站视频解析
        val sourceCard = whiteCard()
        Ios.addRow(sourceCard, Ios.row(
            act, "B 站视频解析",
            subtitle = selected?.let { "当前已选：${it.title}" } ?: "粘贴 BV 号 / B 站链接，自动解析",
            chevron = true,
            onClick = { close(); onPickLink() }
        ))
        Ios.addRow(sourceCard, Ios.row(
            act, "夸克网盘",
            subtitle = "Cookie 登录后浏览我的网盘 · 会员满速，选片即开房",
            chevron = true,
            onClick = { close(); onQuark() }
        ))
        col.addView(sourceCard)

        // 邀请链接填写（可展开）
        col.addView(View(act).apply { layoutParams = LinearLayout.LayoutParams(1, dp(16)) })
        val expandBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val chevron = ImageView(act).apply {
            setImageDrawable(GlyphDrawable("chevronDown", Ios.TERTIARY, dp(15).toFloat()))
            layoutParams = LinearLayout.LayoutParams(dp(15), dp(15))
        }
        val groupRow = Ios.row(
            act, "邀请链接填写",
            subtitle = "粘贴好友发来的邀请链接或 B 站链接",
            trailing = chevron
        )
        var expanded = false
        expandBox.visibility = View.GONE
        groupRow.setOnClickListener {
            expanded = !expanded
            expandBox.visibility = if (expanded) View.VISIBLE else View.GONE
            chevron.setImageDrawable(GlyphDrawable(if (expanded) "chevronDown" else "chevronRight", Ios.TERTIARY, dp(15).toFloat()))
        }

        val linkCard = whiteCard()
        linkCard.addView(Ios.field(act, "粘贴邀请链接 / 视频直链").apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
        })
        expandBox.addView(linkCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        val etLink = (linkCard.getChildAt(0) as EditText)
        val btnFill = Ios.fillButton(act, "填入并生成房间码") {
            val raw = etLink.text.toString().trim()
            if (raw.isEmpty()) Toast.makeText(act, "请先粘贴邀请链接或视频直链", Toast.LENGTH_SHORT).show()
            else { close(); onInviteLink(raw) }
        }
        expandBox.addView(btnFill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(Ios.Grid.ROW_H)).apply {
            topMargin = dp(8)
        })

        val linkGroup = whiteCard()
        linkGroup.addView(groupRow)
        linkGroup.addView(expandBox)
        col.addView(linkGroup)

        // 体验片
        col.addView(Ios.tv(act, "没想好看什么？先用体验片试试", Ios.Type.CAPTION, Ios.SUBTITLE).apply {
            setPadding(dp(16), dp(24), dp(16), dp(8))
        })
        val demoCard = whiteCard()
        Ios.addRow(demoCard, demoRow("龙", "龙猫", "宫崎骏动漫") { close(); onDemo("龙猫 宫崎骏") })
        Ios.addRow(demoCard, demoRow("天", "天空之城", "宫崎骏动漫") { close(); onDemo("天空之城 宫崎骏") })
        col.addView(demoCard)

        // 预览播放器（16:9）
        col.addView(View(act).apply { layoutParams = LinearLayout.LayoutParams(1, dp(24)) })
        val previewW = dm.widthPixels - dp(32)
        val previewH = (previewW * 9f / 16f).toInt()
        col.addView(PreviewPlayerView(act, selected != null, "02:15").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, previewH)
        })

        // 选片帮助
        col.addView(Ios.tv(act, "选片帮助", Ios.Type.SUB, Ios.BLUE, 1).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            setPadding(dp(8), dp(12), dp(8), dp(8))
            isClickable = true
            foreground = IosUi.ripple(act)
            setOnClickListener { close(); onHelp() }
        })

        overlay.addView(sheet)
        host.addView(overlay, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        active = true
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(260).setInterpolator(Ios.SPRING).start()
        sheet.animate().translationY(0f).setDuration(360).setInterpolator(Ios.SPRING_SOFT).start()
    }

    private fun demoRow(ch: String, title: String, sub: String, onClick: () -> Unit): View {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(Ios.Grid.ROW_H)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isClickable = true
            IosUi.ripple(act)?.let { foreground = it }
            setOnClickListener { onClick() }
        }
        row.addView(TextView(act).apply {
            text = ch
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Ios.Type.BODY)
            setTextColor(Ios.SUBTITLE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            background = GradientDrawable().apply {
                setColor(Ios.FILL)
                cornerRadius = Ios.dpf(act, 10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(12) }
        })
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(Ios.tv(act, title, Ios.Type.BODY, Ios.LABEL))
        col.addView(Ios.tv(act, sub, Ios.Type.CAPTION, Ios.SUBTITLE).apply { setPadding(0, dp(4), 0, 0) })
        row.addView(col)
        row.addView(Ios.tv(act, "开房", Ios.Type.SUB, Ios.BLUE, 1))
        return row
    }

    companion object {
        private var companionActive: CreateRoomSheet? = null

        fun dismissActive(): Boolean {
            val s = companionActive ?: return false
            s.close()
            return true
        }

        fun show(
            act: Activity,
            bottomInset: () -> Int,
            selected: CurrentSource?,
            onPickLink: () -> Unit,
            onQuark: () -> Unit,
            onInviteLink: (String) -> Unit,
            onDemo: (String) -> Unit,
            onHelp: () -> Unit
        ) {
            companionActive?.close()
            val s = CreateRoomSheet(act)
            companionActive = s
            s.build(bottomInset, selected, onPickLink, onQuark, onInviteLink, onDemo, onHelp)
        }
    }
}
