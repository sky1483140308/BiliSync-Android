package top.bilisync.clean

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * 启动图：纯白底，透明 PNG 双猫抱爆米花插画缩至屏宽一半并居中，1.6s 或点击后进入 MainActivity。
 * 邀请链接 bilisync://join 仍直达 MainActivity，不经过本页。
 */
class SplashActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var gone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        val root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.splash)
        }
        val lp = FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.5f).toInt(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        root.addView(iv, lp)
        root.setOnClickListener { enter() }
        setContentView(root)
        handler.postDelayed({ enter() }, 1600L)
    }

    private fun enter() {
        if (gone) return
        gone = true
        handler.removeCallbacksAndMessages(null)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
