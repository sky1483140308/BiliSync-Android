package top.bilisync.clean

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * B 站扫码登录：qrcode/generate 拿登录链接 + qrcode_key，本地 ZXing 渲染二维码；
 * 轮询 qrcode/poll 直到扫码确认，从 Set-Cookie 提取 SESSDATA 等凭据并持久化。
 */
object BiliLogin {
    private const val PREF = "bilisync_auth"
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    data class QrSession(val url: String, val key: String, val bitmap: Bitmap)
    data class AccountInfo(val uname: String, val isVip: Boolean, val vipLabel: String)
    sealed class PollResult {
        data class Waiting(val message: String) : PollResult()
        data class Success(val sessdata: String, val cookie: String, val account: AccountInfo) : PollResult()
        data class Expired(val message: String) : PollResult()
        data class Error(val message: String) : PollResult()
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isLoggedIn(c: Context) = getSessdata(c).isNotEmpty()
    fun getSessdata(c: Context): String = prefs(c).getString("sessdata", "") ?: ""
    fun getCookie(c: Context): String = prefs(c).getString("cookie", "") ?: ""
    fun getUname(c: Context): String = prefs(c).getString("uname", "") ?: ""
    fun isVip(c: Context): Boolean = prefs(c).getBoolean("isVip", false)
    fun getVipLabel(c: Context): String = prefs(c).getString("vipLabel", "") ?: ""

    fun logout(c: Context) {
        prefs(c).edit().clear().apply()
    }

    /** 生成二维码会话 */
    fun generateQr(): QrSession {
        val req = Request.Builder()
            .url("https://passport.bilibili.com/x/passport-login/web/qrcode/generate")
            .header("User-Agent", UA).get().build()
        val json = client.newCall(req).execute().use { resp ->
            JSONObject(resp.body?.string() ?: throw Exception("空响应"))
        }
        if (json.optInt("code") != 0) throw Exception(json.optString("message", "生成二维码失败"))
        val data = json.getJSONObject("data")
        val url = data.getString("url")
        val key = data.getString("qrcode_key")
        return QrSession(url, key, renderQr(url, 480))
    }

    /** 轮询扫码状态，内部会等待 1.5s（请在后台线程调用） */
    fun poll(key: String): PollResult {
        Thread.sleep(1500)
        return try {
            val req = Request.Builder()
                .url("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=$key")
                .header("User-Agent", UA)
                .header("Referer", "https://passport.bilibili.com/")
                .get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: throw Exception("空响应")
                val json = JSONObject(body)
                if (json.optInt("code") != 0) return PollResult.Error(json.optString("message", "轮询失败"))
                val data = json.getJSONObject("data")
                when (data.optInt("code")) {
                    0 -> {
                        // 从 Set-Cookie 提取关键凭据
                        val cookies = resp.headers("Set-Cookie")
                        val parts = mutableMapOf<String, String>()
                        for (header in cookies) {
                            header.split(";").firstOrNull()?.let { pair ->
                                val idx = pair.indexOf('=')
                                if (idx > 0) parts[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
                            }
                        }
                        val sess = parts["SESSDATA"] ?: ""
                        if (sess.isEmpty()) return PollResult.Error("未获取到 SESSDATA，请重试")
                        val cookieHeader = listOf("SESSDATA", "bili_jct", "DedeUserID", "buvid3", "buvid4")
                            .filter { parts.containsKey(it) }
                            .joinToString("; ") { "$it=${parts[it]}" }
                        val account = fetchAccountInfo(cookieHeader)
                        PollResult.Success(sess, cookieHeader, account)
                    }
                    86101 -> PollResult.Waiting("等待扫码…")
                    86090 -> PollResult.Waiting("已扫码，请在手机确认登录…")
                    86038 -> PollResult.Expired("二维码已过期")
                    else -> PollResult.Waiting(data.optString("message", "等待中…"))
                }
            }
        } catch (e: Exception) {
            PollResult.Error("网络异常：${e.message}")
        }
    }

    fun save(c: Context, sessdata: String, cookie: String, account: AccountInfo) {
        prefs(c).edit()
            .putString("sessdata", sessdata)
            .putString("cookie", cookie)
            .putString("uname", account.uname)
            .putBoolean("isVip", account.isVip)
            .putString("vipLabel", account.vipLabel)
            .apply()
    }

    /** 刷新会员状态（供已登录用户重新校验，防止会员过期） */
    fun refreshAccount(c: Context): AccountInfo {
        val info = fetchAccountInfo(getCookie(c))
        prefs(c).edit()
            .putBoolean("isVip", info.isVip)
            .putString("vipLabel", info.vipLabel)
            .putString("uname", if (info.uname.isNotEmpty()) info.uname else getUname(c))
            .apply()
        return info
    }

    /**
     * 通过 nav 接口读取昵称与大会员状态。
     * vipStatus=1 且 vipType>0 表示有效大会员（1=月度/季度，2=年度，仍属大会员）；
     * Svip 属于大会员之上的超级大会员，也算大会员。
     */
    private fun fetchAccountInfo(cookie: String): AccountInfo {
        return try {
            val req = Request.Builder()
                .url("https://api.bilibili.com/x/web-interface/nav")
                .header("User-Agent", UA)
                .header("Referer", "https://www.bilibili.com/")
                .header("Cookie", cookie)
                .get().build()
            val json = JSONObject(client.newCall(req).execute().use { it.body?.string() ?: "{}" })
            val data = json.optJSONObject("data") ?: return AccountInfo("", false, "")
            val uname = data.optString("uname", "")
            val vipStatus = data.optInt("vipStatus", 0)
            val vipType = data.optInt("vipType", 0)
            val isVip = vipStatus == 1 && vipType > 0
            val vipLabel = data.optJSONObject("vipInfo")?.optJSONObject("label")?.optString("text", "")
                ?: if (isVip) "大会员" else ""
            AccountInfo(uname, isVip, vipLabel.ifEmpty { if (isVip) "大会员" else "" })
        } catch (_: Exception) { AccountInfo("", false, "") }
    }

    fun renderQrBitmap(text: String, size: Int): Bitmap = renderQr(text, size)

    private fun renderQr(text: String, size: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.RGB_565)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }
}
