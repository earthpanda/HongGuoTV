package com.earthpanda.hongguotv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeedBatchPolicyTest {
    @Test fun appendsEachNewItemOnceInServerOrder() {
        val first = appendUniqueFeedItems(listOf("a", "b"), listOf("b", "c", "c", "d")) { it }
        val second = appendUniqueFeedItems(first, listOf("d", "e", "a")) { it }
        assertEquals(listOf("a", "b", "c", "d", "e"), second)
    }

    @Test fun continuesOnlyWithNonemptyPagesAndAdvancingCursor() {
        assertEquals(40L, nextPageOffset(20, 40, true, 20))
        assertNull(nextPageOffset(20, 20, true, 20))
        assertNull(nextPageOffset(20, 40, true, 0))
        assertNull(nextPageOffset(20, 40, false, 20))
    }
}
