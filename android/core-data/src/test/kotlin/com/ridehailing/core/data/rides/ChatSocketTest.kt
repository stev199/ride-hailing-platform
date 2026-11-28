package com.ridehailing.core.data.rides

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P8-5 WS gateway contract on plain JVM: the frame decoder and the ws(s) URL builder
 * are pure - they pin the backend ChatWs.kt envelope (message = full ChatMessageDto
 * JSON without a "type" key; pong/error control frames) and the token+after query
 * auth (clients cannot always set WS headers). The socket itself needs a live server:
 * backend ChatWsTest + the instrumented cell cover the wire end to end.
 */
class ChatSocketTest {

    private val messageJson =
        """{"id":"m-1","rideId":"srv-1","senderId":"u1","senderRole":"RIDER","seq":1,""" +
            """"body":"hello","createdAtEpochSec":1732540800}"""

    @Test
    fun parse_messageFrame_decodesTheFullDto() {
        val frame = ChatFrameParser.parse(messageJson)
        assertEquals(ChatFrame.Message::class, frame!!::class)
        val msg = (frame as ChatFrame.Message).message
        assertEquals("m-1", msg.id)
        assertEquals(1L, msg.seq)
        assertEquals("RIDER", msg.senderRole)
        assertEquals("hello", msg.body)
    }

    @Test
    fun parse_pongFrame() {
        assertEquals(ChatFrame.Pong, ChatFrameParser.parse("""{"type":"pong","code":null}"""))
    }

    @Test
    fun parse_errorFrame_carriesTheCode() {
        val frame = ChatFrameParser.parse("""{"type":"error","code":"unsupported_frame"}""")
        assertEquals(ChatFrame.Error("unsupported_frame"), frame)
    }

    @Test
    fun parse_unknownControlFrame_isForwardSafelyIgnored() {
        assertNull(ChatFrameParser.parse("""{"type":"typing","code":null}"""))
    }

    @Test
    fun parse_garbage_isNull() {
        assertNull(ChatFrameParser.parse("not json at all"))
        assertNull(ChatFrameParser.parse("""{"seq":"not-a-number"}"""))
    }

    @Test
    fun url_httpBase_upgradesToWs_andCarriesTokenAndAfter() {
        assertEquals(
            "ws://10.0.2.2:8080/v1/ws/chat/srv-1?token=tok-1&after=7",
            ChatSocketUrl.of("http://10.0.2.2:8080", "srv-1", "tok-1", 7),
        )
    }

    @Test
    fun url_httpsBase_upgradesToWss_andTrimsTrailingSlash() {
        assertEquals(
            "wss://api.example.com/v1/ws/chat/srv-1?token=t&after=0",
            ChatSocketUrl.of("https://api.example.com/", "srv-1", "t", 0),
        )
    }

    @Test
    fun url_alreadyWsBase_passesThrough() {
        assertEquals(
            "ws://localhost:8080/v1/ws/chat/r?token=t&after=1",
            ChatSocketUrl.of("ws://localhost:8080", "r", "t", 1),
        )
    }
}
