package com.minibot.control.session

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 并发容量：按内存与 CPU 推算名额，以及动态闸门在上限变化时的行为。 */
class TurnCapacityTest {

    private fun planner(
        availableMb: Long,
        cpus: Int = 4,
        cap: Int = 4,
    ) = TurnCapacityPlanner(
        maxTurnsCap = cap,
        memAvailableReader = { availableMb },
        cpuReader = { cpus },
    )

    @Test
    fun plan_twoTurnsForOneGigabyteContainersOnSmallHost() {
        // 3.6G 宿主、可用 2.6G、容器 1G：保留 1G 后按 0.6 折算，正好放 2 轮。
        val plan = planner(availableMb = 2_600).plan(1_024)
        assertEquals(2, plan.limit)
        assertEquals("ok", plan.reason)
    }

    @Test
    fun plan_oneTurnForTwoGigabyteContainers() {
        val plan = planner(availableMb = 2_600).plan(2_048)
        assertEquals(1, plan.limit)
    }

    @Test
    fun plan_zeroWhenMemoryBelowFloor() {
        val plan = planner(availableMb = 700).plan(1_024)
        assertEquals(0, plan.limit)
        assertEquals("available_memory_below_floor", plan.reason)
    }

    @Test
    fun plan_cappedByCpuCores() {
        // 内存足够但没有核可用时，不能放开更多轮次。
        val plan = planner(availableMb = 32_000, cpus = 2).plan(1_024)
        assertEquals(2, plan.limit)
    }

    @Test
    fun plan_cappedByMaxTurns() {
        val plan = planner(availableMb = 64_000, cpus = 16, cap = 4).plan(1_024)
        assertEquals(4, plan.limit)
    }

    @Test
    fun gate_waitsWhenLimitZeroAndWakesAfterRaise() = runBlocking {
        val gate = DynamicTurnGate(0)
        val waiter = async {
            gate.acquire()
            gate.running
        }
        delay(50)
        assertTrue(waiter.isActive, "上限为 0 时不应放行")
        gate.updateLimit(1)
        assertEquals(1, waiter.await())
        gate.release()
        assertEquals(0, gate.running)
    }

    @Test
    fun gate_loweringLimitDoesNotKillRunningTurn() = runBlocking {
        val gate = DynamicTurnGate(2)
        gate.acquire()
        gate.acquire()
        gate.updateLimit(1)
        assertEquals(2, gate.running)
        val blocked = async { gate.acquire() }
        delay(50)
        assertTrue(blocked.isActive, "超出新上限的入场应等待")
        // 释放一个之后仍在上限上（1 轮在跑），等待者不能进场。
        gate.release()
        delay(50)
        assertTrue(blocked.isActive, "达到上限时不应放行")
        // 再释放一个，等到名额真正空出来才进场。
        gate.release()
        blocked.await()
        assertEquals(1, gate.running)
    }
}
