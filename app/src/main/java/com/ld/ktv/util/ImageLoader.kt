package com.ld.ktv.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import com.ld.ktv.R
import com.ld.ktv.net.Async
import com.ld.ktv.net.Http

/** 轻量图片加载：LruCache 容量与 sizeOf 统一用字节，硬上限 4MB（修旧版 KB/byte 混用放大 1024 倍）。 */
object ImageLoader {

    private const val MAX_CACHE_BYTES = 4 * 1024 * 1024

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 16).toInt().coerceIn(2 * 1024 * 1024, MAX_CACHE_BYTES)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1024)
    }

    // 图片下载专用独立小池：队列满时丢弃最老排队图片（非业务请求），绝不挤占 Async 业务池与网络闸门
    private val imageExecutor = java.util.concurrent.ThreadPoolExecutor(
        2, 2, 20, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue<Runnable>(48),
        java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    fun load(iv: ImageView, url: String?, placeholder: Int, referer: String? = null) {
        var clean = url?.trim().orEmpty()
        if (clean.startsWith("//")) clean = "https:$clean"
        if (clean.isEmpty() || clean == "null") {
            iv.setTag(R.id.image_url_tag, null)
            iv.imageTintList = null
            iv.setImageResource(placeholder)
            return
        }

        val targetPx = (iv.width.takeIf { it > 0 } ?: iv.height.takeIf { it > 0 } ?: 160).coerceIn(64, 640)
        val loadUrl = thumbUrl(clean, targetPx)

        cache.get(loadUrl)?.let {
            iv.setTag(R.id.image_url_tag, loadUrl)
            iv.imageTintList = null
            iv.setImageBitmap(it)
            return
        }

        iv.setTag(R.id.image_url_tag, loadUrl)
        val headers = if (referer.isNullOrBlank()) emptyMap() else mapOf("Referer" to referer)
        val isThumb = loadUrl != clean || loadUrl.contains("param=")

        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        imageExecutor.execute {
            var bmp: Bitmap? = null
            // 缩略图仅几十 KB、解码约百 KB，即使低配电视处于低内存态也不阻断头像下载
            if (isThumb || !MemoryMonitor.isLowNow()) {
                bmp = runCatching {
                    val bytes = Http.getImageBytes(loadUrl, headers, 8 * 1024 * 1024)
                    decodeScaled(bytes, targetPx)
                }.getOrNull()
            }
            // 缩略图请求异常时回退原图直链再试一次（上限放宽到 8MB，避免歌手高清写真超 2MB 被拒）
            if (bmp == null && isThumb) {
                bmp = runCatching {
                    val bytes = Http.getImageBytes(clean, headers, 8 * 1024 * 1024)
                    decodeScaled(bytes, targetPx)
                }.getOrNull()
            }
            val resultBmp = bmp
            mainHandler.post {
                if (iv.getTag(R.id.image_url_tag) != loadUrl) return@post
                if (resultBmp != null) {
                    cache.put(loadUrl, resultBmp)
                    iv.imageTintList = null
                    iv.setImageBitmap(resultBmp)
                } else {
                    iv.imageTintList = null
                    iv.setImageResource(placeholder)
                }
            }
        }
    }

    /** 网易云 music.126.net 原图可达 10MB+，统一请求 CDN 正方形缩略图（160~320px，约 30~50KB），其他域名原样返回。 */
    internal fun thumbUrl(url: String, targetPx: Int): String {
        if (!url.contains("music.126.net") || url.contains("param=")) return url
        val edge = targetPx.coerceIn(120, 320)
        val sep = if (url.contains("?")) "&" else "?"
        return "$url${sep}param=${edge}y${edge}"
    }

    internal fun thumbUrlForTest(url: String, targetPx: Int = 160): String = thumbUrl(url, targetPx)

    private fun decodeScaled(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = maxOf(1, minOf(bounds.outWidth, bounds.outHeight) / targetPx)
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        )
    }

    fun trimForMemory(critical: Boolean) {
        if (critical) cache.evictAll() else cache.trimToSize((cache.maxSize() / 2).coerceAtLeast(512 * 1024))
    }

    fun cacheBytesForTest(): Int = cache.size()
    fun maxCacheBytesForTest(): Int = cache.maxSize()
}
