package com.example.raw

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight daemon thread pool for full-resolution RAW stacking, NR, and demosaic.
 * Scales automatically to performance cores (2..6 workers) with zero lock contention
 * inside row-strip / CFA-plane loops.
 */
internal object ParallelExec {

    private val threadId = AtomicInteger(1)

    // Tuned for mobile big.LITTLE (e.g., Dimensity 7200 2×A715 + 6×A510): 4 workers keep big cores
    // saturated without straggler tail latency or excessive thermal/battery drain.
    val workerCount: Int = min(4, max(2, Runtime.getRuntime().availableProcessors() / 2))

    private val executor: ExecutorService by lazy {
        Executors.newFixedThreadPool(workerCount) { r ->
            Thread(r, "RawStack-W${threadId.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
    }

    /**
     * Runs [block] over disjoint `[yStart, yEnd)` row slices in parallel.
     * Falls back inline on tiny workloads to avoid scheduling overhead.
     */
    fun parallelRows(height: Int, minRowsForParallel: Int = 48, block: (yStart: Int, yEnd: Int) -> Unit) {
        if (height <= 0) return
        if (height < minRowsForParallel || workerCount <= 1) {
            block(0, height)
            return
        }
        val chunks = min(workerCount, max(1, height / 24))
        if (chunks <= 1) {
            block(0, height)
            return
        }
        val rowsPerChunk = (height + chunks - 1) / chunks
        val tasks = ArrayList<Callable<Unit>>(chunks)
        for (c in 0 until chunks) {
            val y0 = c * rowsPerChunk
            val y1 = min(height, y0 + rowsPerChunk)
            if (y0 >= y1) break
            tasks.add(Callable { block(y0, y1) })
        }
        val futures = executor.invokeAll(tasks)
        for (f in futures) {
            f.get()
        }
    }

    /**
     * Runs [block] for every index in `0 until count` in parallel (e.g., 4 independent CFA planes).
     */
    fun parallelFor(count: Int, block: (index: Int) -> Unit) {
        if (count <= 0) return
        if (count == 1 || workerCount <= 1) {
            for (i in 0 until count) block(i)
            return
        }
        val tasks = ArrayList<Callable<Unit>>(count)
        for (i in 0 until count) {
            tasks.add(Callable { block(i) })
        }
        val futures = executor.invokeAll(tasks)
        for (f in futures) {
            f.get()
        }
    }
}
