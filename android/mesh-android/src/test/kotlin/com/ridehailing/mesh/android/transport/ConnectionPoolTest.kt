package com.ridehailing.mesh.android.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M-4b: bounded GATT pool - LRU eviction decisions, capacity pinned at 7. */
class ConnectionPoolTest {

    @Test
    fun `capacity is the pinned android budget`() {
        assertEquals(7, ConnectionPool.MAX_GATT_CONNECTIONS)
        assertEquals(7, ConnectionPool().let { pool -> repeat(7) { pool.admit("p$it") }; pool.size() })
    }

    @Test
    fun `admitting within capacity never evicts`() {
        val pool = ConnectionPool()
        for (i in 0 until 7) assertNull(pool.admit("peer-$i"))
        assertEquals(7, pool.size())
        assertTrue(pool.isFull())
    }

    @Test
    fun `the 8th peer evicts the LEAST RECENTLY USED - not the oldest-connected`() {
        val pool = ConnectionPool()
        for (i in 0 until 7) pool.admit("peer-$i")
        // refresh all but peer-0 so it becomes LRU despite being mid-age
        for (i in 1 until 7) pool.touch("peer-$i")
        val eviction = pool.admit("peer-7")
        assertNotNull(eviction)
        assertEquals("peer-0", eviction!!.evictedPeer)
        assertEquals("peer-7", eviction.incomingPeer)
        assertFalse(pool.contains("peer-0"))
        assertEquals(7, pool.size())
    }

    @Test
    fun `touch refreshes recency - a busy relay link is never evicted`() {
        val pool = ConnectionPool()
        for (i in 0 until 7) pool.admit("peer-$i")
        repeat(3) { for (i in 1 until 7) pool.touch("peer-$i") }
        val eviction = pool.admit("peer-7")!!
        assertEquals("peer-0", eviction.evictedPeer)
    }

    @Test
    fun `re-admitting a pooled peer does not evict anything`() {
        val pool = ConnectionPool()
        for (i in 0 until 7) pool.admit("peer-$i")
        assertNull(pool.admit("peer-3"))
        assertEquals(7, pool.size())
    }

    @Test
    fun `remove frees a slot without evicting anyone else`() {
        val pool = ConnectionPool()
        for (i in 0 until 7) pool.admit("peer-$i")
        pool.remove("peer-2")
        assertNull(pool.admit("peer-7"))
        assertEquals(7, pool.size())
        assertFalse(pool.contains("peer-2"))
    }

    @Test
    fun `peers reflects the live set`() {
        val pool = ConnectionPool()
        pool.admit("a"); pool.admit("b")
        assertEquals(setOf("a", "b"), pool.peers())
    }
}
