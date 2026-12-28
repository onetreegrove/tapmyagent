package com.tapmyagent.android.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConversationLocksTest {
    @Test
    fun oneSlowRestoreDoesNotBlockOtherThreadsOrAllowTwoRefreshesOfTheSameThread() = runTest {
        val locks = ConversationLocks<String>()
        val release = CompletableDeferred<Unit>()
        val restore = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { release.await() } }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { error("cancelled") } }
        cancelled.cancelAndJoin()
        val same = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("a") { "after" } }
        assertFalse(same.isCompleted)
        assertEquals("now", locks.withLock("b") { "now" })
        release.complete(Unit)
        restore.await()
        assertEquals("after", same.await())
    }
}
