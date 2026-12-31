package com.archko.reader.pdf.component

import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

public class DecodeService(
    private val decoder: Decoder
) {
    // 多平台通用的锁和队列
    private val pageQueue = ArrayDeque<DecodeTask>()
    private val nodeQueue = ArrayDeque<DecodeTask>()
    private val cropQueue = ArrayDeque<DecodeTask>()
    private val pendingJobs = mutableMapOf<String, DecodeTask>()
    
    private val isShutdown = AtomicBoolean(false)
    private val lock = Any()

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    private val singleThreadDispatcher = newSingleThreadContext("Decode-Worker-Thread")

    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + singleThreadDispatcher)

    init {
        // 启动一个常驻循环来监听队列
        scope.launch {
            setDecodeThreadPriority()

            while (!isShutdown.get()) {
                val task = synchronized(lock) {
                    val next = when {
                        pageQueue.isNotEmpty() -> pageQueue.removeFirst()
                        nodeQueue.isNotEmpty() -> nodeQueue.removeFirst()
                        cropQueue.isNotEmpty() -> cropQueue.removeFirst()
                        else -> null
                    }
                    if (next == null) {
                        lock.waitFor(1000)
                        null
                    } else next
                }
                
                task?.let { executeTask(it) }
            }
        }
    }

    public fun submitTask(task: DecodeTask) {
        synchronized(lock) {
            // 提交线程只做 O(1) 入队；同 key 的旧任务由 worker 出队时按 pendingJobs 判定丢弃
            pendingJobs[task.key] = task
            when (task.type) {
                TaskType.PAGE -> pageQueue.add(task)
                TaskType.NODE -> nodeQueue.add(task)
                TaskType.CROP -> cropQueue.add(task)
            }
            lock.notifyWaiters()
        }
    }

    /**
     * 丢弃排队中的任务。用于样式重排：旧排版的 tile/缩略图已经无意义。
     * 正在执行的任务不会被中断，由 decoder 层的锁保证串行。
     */
    public fun cancelPendingTasks() {
        val cancelled = synchronized(lock) {
            val tasks = ArrayList<DecodeTask>(
                pageQueue.size +
                    nodeQueue.size +
                    cropQueue.size
            )

            tasks.addAll(pageQueue)
            tasks.addAll(nodeQueue)
            tasks.addAll(cropQueue)

            pageQueue.clear()
            nodeQueue.clear()
            cropQueue.clear()
            pendingJobs.clear()

            lock.notifyWaiters()

            tasks
        }

        // 不要在 lock 内执行回调
        cancelled.forEach { task ->
            task.callback?.onFinish(task.pageIndex)
        }
    }

    public fun submitCropTasks(tasks: List<DecodeTask>) {
        synchronized(lock) {
            tasks.forEach { task ->
                if (!pendingJobs.containsKey(task.key)) {
                    pendingJobs[task.key] = task
                    cropQueue.add(task)
                }
            }
            lock.notifyWaiters()
        }
    }

    private suspend fun executeTask(task: DecodeTask) {
        val isStale = synchronized(lock) { pendingJobs[task.key] !== task }
        if (isStale) {
            task.callback?.onFinish(task.pageIndex)
            return
        }

        // 没有回调的后台任务（例如启动时的批量切边）默认都需要执行
        val shouldRender =
            task.callback?.shouldRender(task.pageIndex, task.type == TaskType.PAGE) ?: true
        if (!shouldRender) {
            synchronized(lock) {
                if (pendingJobs[task.key] === task) {
                    pendingJobs.remove(task.key)
                }
            }
            task.callback?.onFinish(task.pageIndex)
            return
        }

        try {
            task.callback?.onStart(task.pageIndex)
            val bitmap = when (task.type) {
                TaskType.PAGE -> decoder.decodePage(task)
                TaskType.NODE -> decoder.decodeNode(task)
                TaskType.CROP -> {
                    decoder.processCrop(task)
                    null
                }
            }
            if (task.type != TaskType.CROP) {
                task.callback?.onDecodeComplete(
                    bitmap,
                    task.type == TaskType.PAGE,
                    if (bitmap == null) {
                        IllegalStateException("Decode returned null")
                    } else {
                        null
                    }
                )
            }
        } catch (e: Exception) {
            task.callback?.onDecodeComplete(null, false, e)
        } finally {
            synchronized(lock) {
                if (pendingJobs[task.key] === task) {
                    pendingJobs.remove(task.key)
                }
            }
            task.callback?.onFinish(task.pageIndex)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    public fun shutdown() {
        isShutdown.set(true)
        scope.cancel()
        singleThreadDispatcher.close()
        synchronized(lock) {
            pageQueue.clear()
            nodeQueue.clear()
            cropQueue.clear()
            pendingJobs.clear()
            lock.notifyWaiters()
        }
    }
}

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
private fun Any.waitFor(millis: Long) {
    (this as Object).wait(millis)
}

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
private fun Any.notifyWaiters() {
    (this as Object).notifyAll()
}