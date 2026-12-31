package com.archko.reader.pdf.component

import com.archko.reader.pdf.cache.BitmapState
import com.archko.reader.pdf.cache.ImageCache
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 单块 tile 在屏幕上的最大边长。
 */
internal const val TILE_MAX_PX: Float = 1536f

/**
 * 缩放档位按半个 octave 量化，每 0.5 个 octave 才切换一次网格/缓存档。
 */
internal const val ZOOM_BUCKET_STEPS_PER_OCTAVE: Int = 2

private const val TILE_COL_BITS = 20
private const val TILE_ROW_BITS = 20
private const val TILE_COL_MASK = (1L shl TILE_COL_BITS) - 1
private const val TILE_ROW_MASK = (1L shl TILE_ROW_BITS) - 1

internal fun tileKey(level: Int, row: Int, col: Int): Long {
    return ((level + 128).toLong() shl (TILE_ROW_BITS + TILE_COL_BITS)) or
            ((row.toLong() and TILE_ROW_MASK) shl TILE_COL_BITS) or
            (col.toLong() and TILE_COL_MASK)
}

enum class DecodeStatus {
    IDLE,
    QUEUED,
    RUNNING,
    DECODED,
    READY,
    FAILED
}

/**
 * 一个 LOD tile。
 * fraction 是页内归一化矩形；srcRect 是解码器需要的纹理像素区域。
 */
class PageNode internal constructor(
    internal val key: Long,
    internal val cacheKey: String,
    internal val level: Int,
    internal val row: Int,
    internal val col: Int,
    internal val fraction: Rect,
    internal val srcRect: Rect,
    internal val outWidth: Int,
    internal val outHeight: Int,
    internal val textureScale: Float,
    internal val crop: Boolean
) {
    internal var bitmap: BitmapState? = null
    internal val removed: AtomicBoolean = AtomicBoolean(false)

    internal val decodeStatus = AtomicReference(DecodeStatus.IDLE)

    internal val requestGeneration = AtomicLong(0L)

    internal var retryAfter: Long = 0L

    private var cachedBase: Rect? = null
    private var cachedDocRect: Rect? = null

    internal fun docRect(base: Rect): Rect {
        val baseRef = cachedBase
        val cached = cachedDocRect
        if (cached != null && baseRef != null && (baseRef === base || baseRef == base)) {
            return cached
        }
        val rect = Rect(
            base.left + fraction.left * base.width,
            base.top + fraction.top * base.height,
            base.left + fraction.right * base.width,
            base.top + fraction.bottom * base.height
        )
        cachedBase = base
        cachedDocRect = rect
        return rect
    }

    internal fun release() {
        removed.set(true)
        requestGeneration.incrementAndGet()

        bitmap?.let {
            ImageCache.releaseNode(it)
        }

        bitmap = null
        decodeStatus.set(DecodeStatus.IDLE)
    }
}
