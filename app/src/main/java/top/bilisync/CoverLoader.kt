package top.bilisync.clean

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 极简封面加载器：内存 LruCache + 磁盘缓存 + 后台下载，无第三方依赖 */
object CoverLoader {
    private val cache = object : LruCache<String, Bitmap>(14 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    private fun normalize(url: String): String {
        if (url.isBlank()) return ""
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("http://") -> url.replaceFirst("http://", "https://")
            else -> url
        }
    }

    private fun hash(url: String): String {
        val d = MessageDigest.getInstance("MD5").digest(url.toByteArray())
        return d.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun diskFile(c: Context, url: String): File =
        File(File(c.cacheDir, "covers").apply { mkdirs() }, hash(url))

    fun load(c: Context, url: String, iv: ImageView) {
        val u = normalize(url)
        if (u.isEmpty()) {
            iv.tag = ""
            iv.setImageDrawable(null)
            return
        }
        cache.get(u)?.let {
            iv.tag = u
            iv.setImageBitmap(it)
            return
        }
        iv.tag = u
        iv.setImageDrawable(null)
        pool.execute {
            val bmp = cache.get(u)
                ?: loadFromDisk(c, u)?.also { cache.put(u, it) }
                ?: fetch(c, u)?.also { cache.put(u, it) }
            if (bmp != null) {
                main.post { if (iv.tag == u) iv.setImageBitmap(bmp) }
            }
        }
    }

    private fun loadFromDisk(c: Context, u: String): Bitmap? {
        return try {
            val f = diskFile(c, u)
            if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun fetch(c: Context, u: String): Bitmap? {
        return try {
            val req = Request.Builder().url(u)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                .header("Referer", "https://www.bilibili.com/")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                var sample = 1
                while (opts.outWidth > 0 && opts.outWidth / sample > 720) sample *= 2
                val bmp = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                )
                if (bmp != null) {
                    try {
                        FileOutputStream(diskFile(c, u)).use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                        }
                    } catch (_: Exception) {
                    }
                }
                bmp
            }
        } catch (_: Exception) {
            null
        }
    }
}
