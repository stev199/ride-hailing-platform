package com.ridehailing.backend

import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * ST205 guard (r47f): the RFC 9110 `Allow` header on 405/OPTIONS must list EXACTLY
 * the methods documented in docs/api/openapi.yaml for every path. Schemathesis
 * catches this on every api-contract run, but that job had been skipped/cancelled on
 * every push since the P8-5/P8-6 paths landed - 12 paths drifted (the generic
 * allowFor fallback advertised GET, POST for resources that document DELETE or
 * POST-only) and CI stayed red without anybody seeing a backend diff. This test runs
 * on EVERY backend `test` invocation, so the map can never drift from the spec again.
 *
 * The check runs against the TEMPLATED paths ("/v1/rides/{id}/chat") - the rules are
 * segment-shape based (prefix + endsWith), so templated and real request paths resolve
 * identically; the api-contract job still proves the real-wire end to end.
 */
class OpenapiAllowHeaderAlignmentTest {

    private val order = listOf("GET", "POST", "PUT", "PATCH", "DELETE")

    @Suppress("UNCHECKED_CAST")
    private fun openapiPaths(): Map<String, Map<String, Any>> {
        val candidates = listOf(File("../docs/api/openapi.yaml"), File("docs/api/openapi.yaml"))
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("openapi.yaml not found relative to ${File("").absolutePath}")
        val root = Yaml().load(file.inputStream()) as Map<String, Any>
        return root["paths"] as Map<String, Map<String, Any>>
    }

    private fun canonical(methods: Set<String>): String =
        order.filter { it in methods }.joinToString(", ")

    @Test
    fun `allowFor matches the documented methods for every openapi path`() {
        val failures = mutableListOf<String>()
        for ((path, operations) in openapiPaths()) {
            val documented = operations.keys
                .filter { it in listOf("get", "post", "put", "patch", "delete") }
                .map { it.uppercase() }
                .toSet()
            if (documented.isEmpty()) continue // parameters-only entries, WS docs, etc.
            val advertised = allowFor(path).split(",").map { it.trim() }.toSet()
            if (advertised != documented) {
                failures.add("$path: allowFor=${canonical(advertised)} documented=${canonical(documented)}")
            }
        }
        assertEquals(emptyList(), failures, "Allow-header drift vs docs/api/openapi.yaml")
    }

    @Test
    fun `real-request paths resolve identically to their templates`() {
        // Spot-check the parameterized shapes with a REAL segment (the wire form the
        // 405/OPTIONS handler actually sees).
        val samples = mapOf(
            "/v1/rides/6627452c-ea7d-4970-8832-0a1f8f014288/chat" to "GET, POST",
            "/v1/rides/6627452c-ea7d-4970-8832-0a1f8f014288/sos" to "POST",
            "/v1/driver/rides/6627452c-ea7d-4970-8832-0a1f8f014288/position" to "POST",
            "/v1/me/contacts/6627452c-ea7d-4970-8832-0a1f8f014288" to "DELETE",
            "/v1/admin/safety-incidents/6627452c-ea7d-4970-8832-0a1f8f014288/ack" to "POST",
            "/v1/admin/safety-incidents/6627452c-ea7d-4970-8832-0a1f8f014288" to "GET",
            "/v1/share/00000000000000000000000000000000" to "GET",
        )
        for ((real, expected) in samples) {
            assertEquals(expected, allowFor(real), "$real must advertise exactly $expected")
        }
    }
}
