package com.ridehailing.core.data.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P9-1 WS gateway contract on plain JVM (ChatSocketTest pattern): the frame decoder
 * and the ws(s) URL builder are pure - they pin the backend NotificationWs.kt
 * envelope (push = full NotificationDto JSON without a "type" key; pong/error control
 * frames) and the token query auth. The socket itself needs a live server.
 */
class NotificationSocketTest {

    private val pushJson =
        """{"id":"n-1","category":"SUPPORT","title":"Ticket answered",""" +
            """"body":"Support replied to your ticket.","rideId":null,"ticketId":"t-1",""" +
            """"readAtEpochSec":null,"createdAtEpochSec":1732540800}"""

    @Test
    fun parse_pushFrame_decodesTheFullDto() {
        val frame = NotificationFrameParser.parse(pushJson)
        assertEquals(NotificationFrame.Push::class, frame!!::class)
        val n = (frame as NotificationFrame.Push).notification
        assertEquals("n-1", n.id)
        assertEquals("SUPPORT", n.category)
        assertEquals("t-1", n.ticketId)
        assertNull(n.readAtEpochSec)
    }

    @Test
    fun parse_pongFrame() {
        assertEquals(NotificationFrame.Pong, NotificationFrameParser.parse("""{"type":"pong","code":null}"""))
    }

    @Test
    fun parse_errorFrame_carriesTheCode() {
        val frame = NotificationFrameParser.parse("""{"type":"error","code":"unsupported_frame"}""")
        assertEquals(NotificationFrame.Error("unsupported_frame"), frame)
    }

    @Test
    fun parse_unknownControlFrame_isForwardSafelyIgnored() {
        assertNull(NotificationFrameParser.parse("""{"type":"typing","code":null}"""))
    }

    @Test
    fun parse_garbage_isNull() {
        assertNull(NotificationFrameParser.parse("not json at all"))
        assertNull(NotificationFrameParser.parse("""{"readAtEpochSec":"not-a-number"}"""))
    }

    @Test
    fun url_httpBase_upgradesToWs_andCarriesToken() {
        assertEquals(
            "ws://10.0.2.2:8080/v1/ws/notifications?token=tok-1",
            NotificationSocketUrl.of("http://10.0.2.2:8080", "tok-1"),
        )
        assertEquals(
            "wss://api.example.com/v1/ws/notifications?token=tok-1",
            NotificationSocketUrl.of("https://api.example.com/", "tok-1"),
        )
    }
}
