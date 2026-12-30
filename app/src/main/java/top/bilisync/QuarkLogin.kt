package top.bilisync.clean

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID

/**
 * 夸克网盘扫码登录（对齐开源 quark-drive / QuarkPan 官方扫码链路，与 iOS QuarkLogin 一致）：
 * 1) uop.quark.cn/cas/ajax/getTokenForQrcodeLogin → token
 * 2) 渲染二维码 https://su.quark.cn/4_eMHBJ?token=...&client_id=532&ssb=weblogin
 * 3) 轮询 getServiceTicketByQrcodeToken → service_ticket（50004001 等待 / 50004002 过期）
 * 4) pan.quark.cn/account/info?st=<ticket>&lw=scan → Set-Cookie 提取 __pus/__puus/__uid 等
 * 说明：扫码拿到的仍是会话 Cookie，同样会过期，但过期后 App 内扫一下即可续期，无需手动抠 Cookie。
 */
object QuarkLogin {
    private const val CLIENT_ID = "532"
    private val ua = QuarkParser.UA
    private val referer = "https://pan.quark.cn/"
    private val client = OkHttpClient()

    data class QrSession(val token: String, val bitmap: Bitmap?)
    sealed class PollResult {
        data class Waiting(val msg: String) : PollResult()
        data class Success(val cookie: String) : PollResult()
        data class Expired(val msg: String) : PollResult()
        data class Error(val msg: String) : PollResult()
    }

    private fun getJson(url: String): JSONObject? {
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", ua).header("Referer", referer).get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return null
                if (!body.trimStart().startsWith("{")) return null
                JSONObject(body)
            }
        } catch (_: Exception) { null }
    }

    fun generateQr(): QrSession? {
        val url = "https://uop.quark.cn/cas/ajax/getTokenForQrcodeLogin?client_id=$CLIENT_ID&v=1.2&request_id=${UUID.randomUUID()}"
        val json = getJson(url) ?: return null
        if (json.optInt("status") != 2000000) return null
        val tok = json.optJSONObject("data")?.optJSONObject("members")?.optString("token", "") ?: ""
        if (tok.isEmpty()) return null
        val qrUrl = "https://su.quark.cn/4_eMHBJ?token=$tok&client_id=$CLIENT_ID&ssb=weblogin&uc_param_str=&uc_biz_str=S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0"
        return QrSession(tok, renderQr(qrUrl, 480))
    }

    fun poll(token: String): PollResult {
        Thread.sleep(2000)
        val url = "https://uop.quark.cn/cas/ajax/getServiceTicketByQrcodeToken?client_id=$CLIENT_ID&v=1.2&token=$token&request_id=${UUID.randomUUID()}"
        val json = getJson(url) ?: return PollResult.Error("网络异常，请重试")
        return when (json.optInt("status")) {
            50004001 -> PollResult.Waiting("等待扫码…（请用夸克 App 扫码并在手机上确认）")
            50004002 -> PollResult.Expired("二维码已过期，请点「刷新二维码」")
            50004003 -> PollResult.Expired("登录失败，请重新扫码")
            50004004 -> PollResult.Expired("已取消登录")
            2000000 -> {
                val st = json.optJSONObject("data")?.optJSONObject("members")?.optString("service_ticket", "") ?: ""
                if (st.isEmpty()) return PollResult.Error("未获取到登录凭证，请重试")
                val infoUrl = "https://pan.quark.cn/account/info?st=$st&lw=scan"
                try {
                    val req = Request.Builder().url(infoUrl)
                        .header("User-Agent", ua).header("Referer", referer).get().build()
                    client.newCall(req).execute().use { resp ->
                        val parts = LinkedHashMap<String, String>()
                        for (h in resp.headers("Set-Cookie")) {
                            for (seg in h.split(",")) {
                                val first = seg.substringBefore(";").trim()
                                val idx = first.indexOf('=')
                                if (idx > 0) parts[first.substring(0, idx).trim()] = first.substring(idx + 1).trim()
                            }
                        }
                        val cookie = parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
                        if (parts.containsKey("__pus") || parts.containsKey("__puus") || parts.containsKey("__uid"))
                            PollResult.Success(cookie)
                        else PollResult.Error("未从登录响应拿到 Cookie，请重新扫码或手动粘贴")
                    }
                } catch (e: Exception) {
                    PollResult.Error("换取 Cookie 失败：${e.message}")
                }
            }
            else -> PollResult.Waiting(json.optString("message", "等待扫码…"))
        }
    }

    private fun renderQr(text: String, size: Int): Bitmap? {
        return try {
            val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 1)
            val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) for (y in 0 until size) {
                bmp.setPixel(x, y, if (bits[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
            bmp
        } catch (_: Exception) { null }
    }
}
