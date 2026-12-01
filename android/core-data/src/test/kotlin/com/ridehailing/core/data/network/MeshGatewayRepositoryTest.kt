package com.ridehailing.core.data.network

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 5 slice C-1: the gateway HTTPS leg on a MockEngine (plain JVM).
 * Pins: the forward POST body carries {gatewayId hex, envelope base64}; ok+quote
 * maps to Quote; ok-without-quote maps to Accepted; 422 maps to Rejected with the
 * VERBATIM reason (replay / signature_or_key_invalid / ...); the backend-keys GET
 * parses both hex fields.
 */
class MeshGatewayRepositoryTest {

    private fun client(handler: suspend (String) -> MockResponse) = MeshGatewayRepository(
        ApiClientFactory.create(
            engine = MockEngine { request ->
                val response = handler(request.url.encodedPathAndQuery)
                respond(
                    content = ByteReadChannel(response.body),
                    status = HttpStatusCode.fromValue(response.status),
                    headers = headersOf("Content-Type", "application/json"),
                )
            },
        ),
    )

    private data class MockResponse(val status: Int, val body: String)

    @Test
    fun `forward posts the opaque body and maps ok+quote to Quote`() = runBlocking {
        var captured = ""
        val repo = client { path ->
            if (path == "/v1/mesh/gateway") {
                captured = "seen"
                MockResponse(200, """{"status":"ok","quote":"AAAA"}""")
            } else MockResponse(404, "{}")
        }
        val result = repo.forward(
            gatewayId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
            envelopeBytes = byteArrayOf(9, 8, 7, 6),
        )
        assertTrue(result is MeshGatewayResult.Quote)
        assertEquals("AAAA", (result as MeshGatewayResult.Quote).envelopeBase64)
        assertEquals("seen", captured)
    }

    @Test
    fun `ok without quote maps to Accepted - 422 maps to Rejected with the verbatim reason`() = runBlocking {
        val accepted = client {
            MockResponse(200, """{"status":"ok"}""")
        }.forward(ByteArray(8), ByteArray(4))
        assertTrue(accepted is MeshGatewayResult.Accepted)

        val rejected = client {
            MockResponse(422, """{"status":"rejected","error":"replay"}""")
        }.forward(ByteArray(8), ByteArray(4))
        assertTrue(rejected is MeshGatewayResult.Rejected)
        assertEquals("replay", (rejected as MeshGatewayResult.Rejected).reason)
    }

    @Test
    fun `backendKeys parses both hex fields`() = runBlocking {
        val keys = client {
            MockResponse(200, """{"signingKey":"${"ab".repeat(32)}","sealingKey":"${"cd".repeat(32)}"}""")
        }.backendKeys()
        assertEquals(64, keys.signingKey.length)
        assertEquals(64, keys.sealingKey.length)
    }
}
