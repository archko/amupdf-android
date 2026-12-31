package com.archko.reader.pdf.cache

import android.graphics.Bitmap
import cn.archko.pdf.core.cache.BitmapPool
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val CANDIDATE_TIMEOUT = 60_000L
private var MAX_MEMORY_BYTES = 256 * 1024 * 1024L
private var MAX_CANDIDATE_MEMORY_BYTES = MAX_MEMORY_BYTES / 4

private var PAGE_CACHE_MEMORY_BYTES = 48 * 1024 * 1024L
private var PAGE_CANDIDATE_MEMORY_BYTES = PAGE_CACHE_MEMORY_BYTES / 4

/**
 * Bitmap状态管理器，解决并发访问和生命周期问题
 * 使用引用计数确保正在使用的bitmap不会被回收
 */
class BitmapState(
    val bitmap: Bitmap,
    val key: String,
    val byteSize: Long
) {
    private val state = AtomicInteger(0)
    private val orphaned = AtomicBoolean(false)

    fun acquire(): Boolean {
        while (true) {
            if (orphaned.get()) return false
            val current = state.get()
            if (current < 0) return false
            if (state.compareAndSet(current, current + 1)) return true
        }
    }

    fun release() {
        while (true) {
            val current = state.get()
            val refCount = current and Int.MAX_VALUE
            if (refCount == 0) break
            if (state.compareAndSet(current, current - 1)) break
        }
    }

    fun markRecycled(): Boolean {
        while (true) {
            val current = state.get()
            if (current < 0) return false
            val refCount = current and Int.MAX_VALUE
            if (refCount != 0) return false
            if (state.compareAndSet(current, current or Int.MIN_VALUE)) return true
        }
    }

    fun markOrphaned() {
        orphaned.set(true)
    }

    fun isOrphaned(): Boolean = orphaned.get()

    fun canRecycle(): Boolean = (state.get() and Int.MAX_VALUE) == 0
    fun isRecycled(): Boolean = state.get() < 0 || bitmap.isRecycled
}

/**
 * 线程安全的图片缓存，使用 ConcurrentHashMap + 独立的近似 LRU 列表，
 * 将内存记账 eviction 与 查询/插入 分离，主线程读写完全无锁。
 */
private class InnerImageCache(
    private var maxMemoryBytes: Long,
    private var maxCandidateMemoryBytes: Long = maxMemoryBytes / 4
) {
    private val cache = ConcurrentHashMap<String, BitmapState>()
    private val lruList = LinkedHashMap<String, BitmapState>(0, 0.75f, true)
    private val candidatePool = ConcurrentHashMap<String, CandidateEntry>()

    private val currentMemoryBytes = AtomicLong(0)
    private val candidateMemoryBytes = AtomicLong(0)

    private val evictionLock = Any()

    private val lruQueue = ConcurrentLinkedQueue<PendingEntry>()
    private val candidateQueue = ConcurrentLinkedQueue<PendingEntry>()
    private val evictionScheduled = AtomicBoolean(false)
    private val clearGeneration = AtomicLong(0L)

    private val evictionExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ImageCache-eviction").apply { isDaemon = true }
    }

    private class PendingEntry(
        val key: String,
        val state: BitmapState
    )

    private class CandidateEntry(
        val state: BitmapState,
        val timestamp: Long = System.currentTimeMillis()
    )

    fun setMaxMemory(maxMemoryBytes: Long) {
        synchronized(evictionLock) {
            this.maxMemoryBytes = maxMemoryBytes
            this.maxCandidateMemoryBytes = maxMemoryBytes / 3
        }
        requestEviction()
    }

    fun currentGeneration(): Long = clearGeneration.get()

    fun acquire(key: String): BitmapState? {
        cache[key]?.let { state ->
            if (state.acquire()) {
                return state
            }
            cache.remove(key, state)
            if (state.isOrphaned() && state.markRecycled()) {
                recycleDetachedBitmap(state.bitmap)
            }
        }

        candidatePool.remove(key)?.let { entry ->
            candidateMemoryBytes.addAndGet(-entry.state.byteSize)
            val expired = System.currentTimeMillis() - entry.timestamp >= CANDIDATE_TIMEOUT
            if (!expired && entry.state.acquire()) {
                val replaced = cache.put(key, entry.state)
                if (replaced != null && replaced !== entry.state) {
                    currentMemoryBytes.addAndGet(-replaced.byteSize)
                    recycleOrOrphan(replaced)
                }
                currentMemoryBytes.addAndGet(entry.state.byteSize)
                enqueueLru(key, entry.state)
                return entry.state
            }
            recycleOrOrphan(entry.state)
        }
        return null
    }

    fun release(state: BitmapState) {
        state.release()
        if (state.isOrphaned() && state.markRecycled()) {
            // clear 后被延迟释放的旧状态直接回收，避免关闭文档后又被放回 BitmapPool 占用内存
            recycleDetachedBitmap(state.bitmap)
        }
    }

    fun put(key: String, bitmap: Bitmap): BitmapState {
        return putInternal(key, bitmap, acquireState = false)!!
    }

    /**
     * 入缓存前先持有引用，避免刚 put 进来、尚未 acquire 的状态被并发 clear/evict
     * 立即回收，导致调用方拿到一个已经失效的 BitmapState。
     */
    fun putAcquired(key: String, bitmap: Bitmap): BitmapState {
        return putInternal(key, bitmap, acquireState = true)!!
    }

    fun putAcquired(key: String, bitmap: Bitmap, expectedGeneration: Long): BitmapState? {
        return putInternal(key, bitmap, acquireState = true, expectedGeneration = expectedGeneration)
    }

    private fun putInternal(
        key: String,
        bitmap: Bitmap,
        acquireState: Boolean,
        expectedGeneration: Long? = null
    ): BitmapState? {
        val imageSize = calculateImageSize(bitmap)
        val state = BitmapState(bitmap, key, imageSize)
        if (acquireState) {
            state.acquire()
        }

        var inserted = false
        synchronized(evictionLock) {
            if (expectedGeneration == null || expectedGeneration == clearGeneration.get()) {
                candidatePool.remove(key)?.let { entry ->
                    candidateMemoryBytes.addAndGet(-entry.state.byteSize)
                    recycleOrOrphan(entry.state)
                }
                val oldState = cache.put(key, state)
                if (oldState != null) {
                    currentMemoryBytes.addAndGet(-oldState.byteSize)
                    candidateQueue.add(PendingEntry(key, oldState))
                }
                currentMemoryBytes.addAndGet(imageSize)
                lruQueue.add(PendingEntry(key, state))
                inserted = true
            }
        }

        if (!inserted) {
            recycleDetachedBitmap(bitmap)
            return null
        }

        requestEviction()
        return state
    }

    private fun enqueueLru(key: String, state: BitmapState) {
        lruQueue.add(PendingEntry(key, state))
        requestEviction()
    }

    private fun requestEviction() {
        if (!evictionScheduled.compareAndSet(false, true)) return
        evictionExecutor.execute {
            evictionScheduled.set(false)
            synchronized(evictionLock) {
                drainQueuesLocked()
                trimToSize()
                cleanCandidatePool()
            }
        }
    }

    private fun drainQueuesLocked() {
        while (true) {
            val entry = lruQueue.poll() ?: break
            if (cache[entry.key] === entry.state) {
                lruList[entry.key] = entry.state
            }
        }
        while (true) {
            val entry = candidateQueue.poll() ?: break
            addToCandidatePoolLocked(entry.key, entry.state)
        }
    }

    private fun trimToSize() {
        if (currentMemoryBytes.get() <= maxMemoryBytes) return

        val iterator = lruList.entries.iterator()
        while (iterator.hasNext() && currentMemoryBytes.get() > maxMemoryBytes) {
            val entry = iterator.next()
            val current = cache[entry.key]
            if (current == null) {
                iterator.remove()
                continue
            }
            if (current.canRecycle()) {
                if (cache.remove(entry.key, current)) {
                    currentMemoryBytes.addAndGet(-current.byteSize)
                    addToCandidatePoolLocked(entry.key, current)
                }
                iterator.remove()
            }
        }
    }

    private fun addToCandidatePoolLocked(key: String, state: BitmapState) {
        val entry = CandidateEntry(state)
        val previous = candidatePool.put(key, entry)
        if (previous != null) {
            candidateMemoryBytes.addAndGet(-previous.state.byteSize)
            recycleOrOrphan(previous.state)
        }
        candidateMemoryBytes.addAndGet(state.byteSize)

        var attempts = candidatePool.size * 2 + 4
        while (candidateMemoryBytes.get() > maxCandidateMemoryBytes && attempts-- > 0) {
            val iterator = candidatePool.entries.iterator()
            if (!iterator.hasNext()) break
            val oldest = iterator.next()
            if (candidatePool.remove(oldest.key, oldest.value)) {
                candidateMemoryBytes.addAndGet(-oldest.value.state.byteSize)
                recycleOrOrphan(oldest.value.state)
            }
        }
    }

    fun remove(key: String) {
        cache.remove(key)?.let { state ->
            currentMemoryBytes.addAndGet(-state.byteSize)
            recycleOrOrphan(state)
        }
        candidatePool.remove(key)?.let { entry ->
            candidateMemoryBytes.addAndGet(-entry.state.byteSize)
            recycleOrOrphan(entry.state)
        }
        synchronized(evictionLock) {
            lruList.remove(key)
            cleanCandidatePool()
        }
    }

    fun hasNode(key: String): Boolean {
        return cache.containsKey(key) || candidatePool.containsKey(key)
    }

    fun clear() {
        synchronized(evictionLock) {
            clearGeneration.incrementAndGet()
            cache.values.forEach { recycleOrOrphan(it) }
            cache.clear()
            currentMemoryBytes.set(0)

            val candValues = candidatePool.values.toList()
            candidatePool.clear()
            candidateMemoryBytes.set(0)
            candValues.forEach { entry ->
                recycleOrOrphan(entry.state)
            }

            while (true) {
                val pending = candidateQueue.poll() ?: break
                recycleOrOrphan(pending.state)
            }
            while (true) {
                val pending = lruQueue.poll() ?: break
                recycleOrOrphan(pending.state)
            }

            lruList.clear()
        }
        BitmapPool.getInstance().clear()
    }

    private fun recycleOrOrphan(state: BitmapState) {
        if (state.markRecycled()) {
            recycleBitmap(state.bitmap)
            return
        }
        // 仍被页面/image 节点引用：标记为孤状态，最后一个引用 release 时回收
        state.markOrphaned()
        if (state.markRecycled()) {
            recycleBitmap(state.bitmap)
        }
    }

    fun size(): Int = cache.size

    private fun cleanCandidatePool() {
        val now = System.currentTimeMillis()
        val iterator = candidatePool.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val candidate = entry.value
            if (now - candidate.timestamp > CANDIDATE_TIMEOUT) {
                if (candidatePool.remove(entry.key, candidate)) {
                    candidateMemoryBytes.addAndGet(-candidate.state.byteSize)
                    recycleOrOrphan(candidate.state)
                }
            }
        }
    }

    private fun calculateImageSize(image: Bitmap): Long {
        return try {
            image.byteCount.toLong()
        } catch (e: Exception) {
            image.width.toLong() * image.height.toLong() * 4L
        }
    }

    private fun recycleBitmap(bitmap: Bitmap) {
        try {
            BitmapPool.getInstance().release(bitmap)
        } catch (e: Exception) {
            recycleDetachedBitmap(bitmap)
        }
    }

    private fun recycleDetachedBitmap(bitmap: Bitmap) {
        try {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        } catch (_: Exception) {
        }
    }
}

/**
 * 全局缓存实例
 */
object ImageCache {
    private var nodeCache = InnerImageCache(MAX_MEMORY_BYTES, MAX_CANDIDATE_MEMORY_BYTES)
    private val pageCache = InnerImageCache(PAGE_CACHE_MEMORY_BYTES, PAGE_CANDIDATE_MEMORY_BYTES)

    @JvmStatic
    fun setMaxMemory(maxMemoryBytes: Long) {
        nodeCache.setMaxMemory(maxMemoryBytes)
        pageCache.setMaxMemory(maxMemoryBytes / 4)
    }

    fun nodeGeneration(): Long = nodeCache.currentGeneration()
    fun pageGeneration(): Long = pageCache.currentGeneration()

    fun acquireNode(key: String): BitmapState? = nodeCache.acquire(key)
    fun releaseNode(state: BitmapState): Unit = nodeCache.release(state)
    fun putNode(key: String, bitmap: Bitmap): BitmapState = nodeCache.put(key, bitmap)
    fun putNodeAcquired(key: String, bitmap: Bitmap): BitmapState = nodeCache.putAcquired(key, bitmap)
    fun putNodeAcquired(key: String, bitmap: Bitmap, generation: Long): BitmapState? =
        nodeCache.putAcquired(key, bitmap, generation)
    fun removeNode(key: String): Unit = nodeCache.remove(key)
    fun hasNode(key: String): Boolean = nodeCache.hasNode(key)
    fun clearNodes(): Unit = nodeCache.clear()

    fun acquirePage(key: String): BitmapState? = pageCache.acquire(key)
    fun releasePage(state: BitmapState): Unit = pageCache.release(state)
    fun putPage(key: String, bitmap: Bitmap): BitmapState = pageCache.put(key, bitmap)
    fun putPageAcquired(key: String, bitmap: Bitmap): BitmapState = pageCache.putAcquired(key, bitmap)
    fun putPageAcquired(key: String, bitmap: Bitmap, generation: Long): BitmapState? =
        pageCache.putAcquired(key, bitmap, generation)
    fun removePage(key: String): Unit = pageCache.remove(key)
    fun hasPage(key: String): Boolean = pageCache.hasNode(key)
    fun clearPages(): Unit = pageCache.clear()
    fun pageCount(): Int = pageCache.size()

    // 兼容按 key 直接存取 Bitmap 的旧接口
    @JvmStatic
    fun getBitmap(key: String): Bitmap? {
        val state = acquirePage(key) ?: return null
        val bitmap = state.bitmap
        releasePage(state)
        return bitmap
    }

    @JvmStatic
    fun addBitmap(key: String, bitmap: Bitmap): Bitmap? {
        putPage(key, bitmap)
        return null
    }

    @JvmStatic
    fun remove(key: String): Bitmap? {
        val state = acquirePage(key)
        if (state != null) {
            val bitmap = state.bitmap
            releasePage(state)
            removePage(key)
            return bitmap
        }
        removePage(key)
        return null
    }

    @JvmStatic
    fun getNodeBitmap(key: String): Bitmap? {
        val state = acquireNode(key) ?: return null
        val bitmap = state.bitmap
        releaseNode(state)
        return bitmap
    }

    @JvmStatic
    fun addNodeBitmap(key: String, bitmap: Bitmap): Bitmap? {
        putNode(key, bitmap)
        return null
    }

    @JvmStatic
    fun clearNode() {
        clearNodes()
    }

    @JvmStatic
    fun clear() {
        nodeCache.clear()
        pageCache.clear()
    }
}
