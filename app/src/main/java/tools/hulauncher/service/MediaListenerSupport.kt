package tools.hulauncher.service

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Pure-JVM deduplication gate invalidating cached publish state on hub rejection or BT takeover. */
internal class MediaPublishDedupeGate<T : Any> {
    @Volatile var lastController: T? = null; private set
    @Volatile private var lastStateCode: Int? = null
    @Volatile private var lastTakeoverGen: Int = -1

    fun shouldSkip(controller: T, stateCode: Int?, takeoverGen: Int): Boolean =
        controller === lastController && stateCode == lastStateCode && takeoverGen == lastTakeoverGen

    fun onPublishResult(controller: T, stateCode: Int?, takeoverGen: Int, accepted: Boolean) {
        if (accepted) {
            lastController = controller
            lastStateCode = stateCode
            lastTakeoverGen = takeoverGen
        } else {
            clear()
        }
    }

    fun clearIfMatches(controller: T): Boolean {
        if (controller !== lastController) return false
        clear()
        return true
    }

    fun clear() {
        lastController = null
        lastStateCode = null
        lastTakeoverGen = -1
    }
}

/** Bounded LRU cache for foreign package contexts with version-mismatch & failure eviction. */
internal class PackageContextCache<T : Any>(private val maxEntries: Int = 8) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Pair<Long, T>>(maxEntries.coerceAtLeast(1), 0.75f, true)
    private var clearGen: Long = 0L

    fun getOrCreate(pkg: String, lastUpdateTime: Long, factory: () -> T?): T? {
        val gen = synchronized(lock) {
            val cached = entries[pkg]
            if (cached != null && cached.first == lastUpdateTime) return cached.second
            if (cached != null) entries.remove(pkg)
            clearGen
        }
        val created = factory() ?: return null
        synchronized(lock) {
            if (gen != clearGen) return created
            entries[pkg] = lastUpdateTime to created
            while (entries.size > maxEntries.coerceAtLeast(1)) {
                val oldestKey = entries.entries.firstOrNull()?.key ?: break
                entries.remove(oldestKey)
            }
        }
        return created
    }

    fun evict(pkg: String) {
        synchronized(lock) { entries.remove(pkg) }
    }

    fun clear() {
        synchronized(lock) {
            clearGen++
            entries.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }
}

/**
 * Bounded 1-slot latest-wins serial background worker for notification icon decodes.
 * Drops superseded burst tasks immediately (bounding queued `Notification` references to <= 1).
 */
internal class LatestWinsSerialExecutor(
    private val threadName: String = "LacettiNotifIcon"
) {
    private val lock = Any()
    private val pending = AtomicReference<Runnable?>(null)
    private val scheduled = AtomicBoolean(false)
    @Volatile
    private var closed = false
    private var executor: ExecutorService? = null

    private val drainTask = Runnable {
        try {
            while (!closed) {
                val next = pending.getAndSet(null) ?: break
                runCatching { next.run() }
            }
        } finally {
            scheduled.set(false)
            if (!closed && pending.get() != null) {
                ensureScheduled()
            }
        }
    }

    fun submitLatest(task: Runnable): Boolean {
        if (closed) return false
        pending.set(task)
        return ensureScheduled()
    }

    fun clearPending() {
        pending.set(null)
    }

    fun shutdown() {
        closed = true
        pending.set(null)
        val exec = synchronized(lock) { executor.also { executor = null } }
        runCatching { exec?.shutdownNow() }
    }

    private fun ensureScheduled(): Boolean {
        if (closed || !scheduled.compareAndSet(false, true)) return !closed
        val exec = synchronized(lock) {
            if (closed) null
            else executor ?: Executors.newSingleThreadExecutor { r ->
                Thread(r, threadName).apply { isDaemon = true }
            }.also { executor = it }
        }
        if (exec == null) {
            scheduled.set(false)
            return false
        }
        return try {
            exec.execute(drainTask)
            true
        } catch (_: Throwable) {
            scheduled.set(false)
            false
        }
    }
}
