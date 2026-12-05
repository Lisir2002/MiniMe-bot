package com.minibot.kernel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TurnProtocolTest {
    @Test
    fun `active states match cancellable window`() {
        assertTrue(TurnStates.isActive(TurnStates.QUEUED))
        assertTrue(TurnStates.isActive(TurnStates.WAITING_APPROVAL))
        assertFalse(TurnStates.isActive(TurnStates.COMPLETED))
        assertTrue(TurnStates.isTerminal(TurnStates.CANCELLED))
    }

    @Test
    fun `terminal states never transition back`() {
        assertFalse(TurnStateMachine.canTransition(TurnStates.COMPLETED, TurnStates.RUNNING))
        assertFalse(TurnStateMachine.canTransition(TurnStates.CANCELLED, TurnStates.QUEUED))
        assertTrue(TurnStateMachine.canTransition(TurnStates.WAITING_APPROVAL, TurnStates.RUNNING))
        assertTrue(TurnStateMachine.canTransition(TurnStates.RUNNING, TurnStates.CANCELLED))
    }

    @Test
    fun `loop has no cap when limit is zero`() {
        assertTrue(LoopPolicy.shouldContinue(10_000, 0))
        assertFalse(LoopPolicy.shouldContinue(3, 3))
    }
}

class ToolPolicyTest {
    @Test
    fun `read tools are parallel safe writes are not`() {
        assertTrue(ToolPolicy.isParallelSafe(ToolPolicy.FS_READ))
        assertTrue(ToolPolicy.isParallelSafe(ToolPolicy.FS_SEARCH))
        assertFalse(ToolPolicy.isParallelSafe(ToolPolicy.FS_WRITE))
        assertFalse(ToolPolicy.isParallelSafe(ToolPolicy.SHELL_EXEC))
        assertTrue(ToolPolicy.requiresApproval(ToolPolicy.FS_WRITE))
        assertFalse(ToolPolicy.requiresApproval(ToolPolicy.FS_LIST))
    }

    @Test
    fun `batches keep order and group consecutive reads`() {
        val batches = ToolPolicy.batches(
            listOf(
                "1" to ToolPolicy.FS_READ,
                "2" to ToolPolicy.FS_SEARCH,
                "3" to ToolPolicy.FS_WRITE,
                "4" to ToolPolicy.FS_LIST,
                "5" to ToolPolicy.SHELL_EXEC,
            ),
        )
        assertEquals(listOf(listOf("1", "2"), listOf("3"), listOf("4"), listOf("5")), batches)
    }

    @Test
    fun `recovery requeues until retry budget is spent`() {
        assertEquals(TurnRecovery.Action.REQUEUE, TurnRecovery.decide(TurnStates.RUNNING, 0))
        assertEquals(TurnRecovery.Action.REQUEUE, TurnRecovery.decide(TurnStates.WAITING_RUNTIME, 2))
        assertEquals(
            TurnRecovery.Action.INTERRUPT,
            TurnRecovery.decide(TurnStates.RUNNING, TurnRecovery.MAX_RESUMES),
        )
        assertEquals(TurnRecovery.Action.INTERRUPT, TurnRecovery.decide(TurnStates.COMPLETED, 0))
    }
}
