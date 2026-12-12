package com.minibot.control.session

import kotlinx.coroutines.CompletableDeferred
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一次容量计算结果：能同时跑几轮、按什么算出来的。
 *
 * 只在启动者和运维视图里用，不参与业务逻辑判断。
 */
data class TurnCapacity(
    /** 允许同时执行的轮次；0 表示内存吃紧，暂时一个都不放行。 */
    val limit: Int,
    val availableMemMb: Long,
    val cpuCores: Int,
    val containerMemMb: Long,
    val reason: String,
)

/**
 * 按宿主剩余内存、CPU 核数和工作区容器内存档推算能同时跑几轮。
 *
 * 容器限额只能拦住单个容器，拦不住多容器叠加把宿主撑爆：宿主一旦进入全局 OOM，
 * 内核杀的是容器进程，Docker 的 OOMKilled 标记还不会置位，排查时只能看到 137。
 * 所以真正需要限制的是"同时在跑的轮次"，而不是容器内配额。
 */
class TurnCapacityPlanner(
    /** 留给控制面、数据库、浏览器容器的内存；实测这几项常驻约 0.7G，留 1G 有余量。 */
    private val reserveMb: Long = 1_024,
    /** 容器实际占用通常到不了限额，留出膨胀空间后按这个比例折算。 */
    private val safetyFactor: Double = 0.6,
    /** 低于这个可用内存就不再放行新轮次，避免把宿主推到全局 OOM。 */
    private val floorMemMb: Long = 800,
    /** 上限兜底：CPU 核数以外再压一道，防止大机器上一口气放太多轮抢同一条出口。 */
    private val maxTurnsCap: Int = 4,
    private val memAvailableReader: () -> Long = ::readMemAvailableMb,
    private val cpuReader: () -> Int = { Runtime.getRuntime().availableProcessors() },
) {
    fun plan(containerMemMb: Long): TurnCapacity {
        val cpu = cpuReader().coerceAtLeast(1)
        val available = memAvailableReader()
        val perTurnMb = (containerMemMb.coerceIn(256, 65_536) * safetyFactor).toLong().coerceAtLeast(1)
        if (available < floorMemMb) {
            return TurnCapacity(
                limit = 0,
                availableMemMb = available,
                cpuCores = cpu,
                containerMemMb = containerMemMb,
                reason = "available_memory_below_floor",
            )
        }
        val usable = (available - reserveMb).coerceAtLeast(0)
        val byMemory = (usable / perTurnMb).toInt()
        val limit = minOf(cpu, maxTurnsCap, byMemory).coerceAtLeast(0)
        return TurnCapacity(
            limit = limit,
            availableMemMb = available,
            cpuCores = cpu,
            containerMemMb = containerMemMb,
            reason = if (limit == 0) "reserve_exceeds_available" else "ok",
        )
    }
}

/** 读取宿主可用内存；非 Linux 或读取失败时按 4G 处理，宁可保守也不把并发放大。 */
internal fun readMemAvailableMb(): Long {
    val text = runCatching { Files.readString(Paths.get("/proc/meminfo")) }.getOrNull()
        ?: return 4_096
    val line = text.lineSequence().firstOrNull { it.startsWith("MemAvailable:") } ?: return 4_096
    val kb = line.filter { it.isDigit() }.toLongOrNull() ?: return 4_096
    return kb / 1024
}

/**
 * 可动态调整上限的并发闸门。
 *
 * 上限由 [updateLimit] 按当前内存水位改写，只影响还没进场的轮次：正在跑的不受影响，
 * 上限调低后超出的部分自然等它们跑完再收口。上限允许为 0（内存告急时一个都不放行），
 * 所以不能用协程信号量——它要求至少一个许可。
 *
 * 状态读写都在同一把 JVM 锁里完成，临界区只有几次赋值，不存在协程调度开销问题。
 */
class DynamicTurnGate(initialLimit: Int) {
    private val lock = Any()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    private var active = 0
    private var currentLimit = initialLimit.coerceAtLeast(0)

    /** 当前放行上限。 */
    val limit: Int get() = synchronized(lock) { currentLimit }

    /** 当前正在执行的轮次数。 */
    val running: Int get() = synchronized(lock) { active }

    /**
     * 调整上限。
     *
     * 调高或调低都可能让等待者具备进场条件（例如先降到 0 再恢复），统一在锁内补位。
     */
    fun updateLimit(next: Int) {
        val normalized = next.coerceAtLeast(0)
        val woken = mutableListOf<CompletableDeferred<Unit>>()
        synchronized(lock) {
            currentLimit = normalized
            drainLocked(woken)
        }
        woken.forEach { it.complete(Unit) }
    }

    suspend fun acquire() {
        val waiter = synchronized(lock) {
            if (active < currentLimit) {
                active += 1
                return
            }
            CompletableDeferred<Unit>().also { waiters.addLast(it) }
        }
        waiter.await()
    }

    fun release() {
        val woken = mutableListOf<CompletableDeferred<Unit>>()
        synchronized(lock) {
            if (active > 0) active -= 1
            drainLocked(woken)
        }
        woken.forEach { it.complete(Unit) }
    }

    /** 按当前上限把等待队列里的轮次补进名额；调用方持锁。 */
    private fun drainLocked(woken: MutableList<CompletableDeferred<Unit>>) {
        while (active < currentLimit && waiters.isNotEmpty()) {
            val waiter = waiters.removeFirst()
            active += 1
            woken += waiter
        }
    }
}
