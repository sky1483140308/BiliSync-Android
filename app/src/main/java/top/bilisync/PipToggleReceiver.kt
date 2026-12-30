package top.bilisync.clean

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 小窗播放/暂停按钮的静态接收器：不依赖 Activity 动态注册时机，PiP/后台下点击都可靠送达 */
class PipToggleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != PlayerActivity.PIP_ACTION_TOGGLE) return
        PlayBridge.pipToggle?.invoke()
    }
}
