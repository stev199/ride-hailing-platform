package com.ridehailing.core.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Durable-URL resolver: the bootstrap file body -> current backend URL. */
class BackendUrlResolverTest {
    @Test
    fun pickUrl_firstLineWins() {
        assertEquals(
            "https://x.trycloudflare.com",
            pickBackendUrl("https://x.trycloudflare.com\nstyle_path=/styles/basic-preview/style.json\n"),
        )
    }

    @Test
    fun pickUrl_rejectsGarbage() {
        assertNull(pickBackendUrl(null))
        assertNull(pickBackendUrl(""))
        assertNull(pickBackendUrl("not-a-url"))
        assertNull(pickBackendUrl("ftp://nope"))
    }

    @Test
    fun pickUrl_trimsWhitespace() {
        assertEquals("https://y.trycloudflare.com", pickBackendUrl("  https://y.trycloudflare.com  "))
    }
}
