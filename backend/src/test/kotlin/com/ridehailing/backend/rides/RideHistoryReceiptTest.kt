package com.ridehailing.backend.rides

import com.ridehailing.backend.AuthGraph
import com.ridehailing.backend.auth.Ids
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.module
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.contentType
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway

/**
 * P9-5 history viewer backend: the filterable history queries (rider + driver
 * scope; status/type/date filters; newest first; scope isolation), the PDF
 * receipt gates (participant-only, COMPLETED-only, verbatim 403/409/404; the
 * bytes ARE a PDF 1.4 file), and the route flows (verbatim codes on the filter
 * params; the history literal routes win over /{id} - Ktor first-match).
 * Store contract vs PG rides when reachable (SafetyServiceTest pattern).
 */
class RideHistoryReceiptTest {

    private fun user(role: Role, id: String = Ids.newId()) = User(
        id = id, phone = null, email = null, passwordHash = null,
        displayName = "U-$id", role = role, status = UserStatus.ACTIVE,
        locale = "en", createdAtEpochSec = 0,
    )

    private fun ride(
        riderId: String,
        id: String,
        status: RideStatus = RideStatus.COMPLETED,
        rideType: String = "standard",
        createdAt: Long = 100,
        driverId: String? = null,
    ) = Ride(
        id = id, riderId = riderId, driverId = driverId, city = "monaco",
        rideType = rideType, status = status, paymentMethod = "CASH", note = null,
        pickupLat = 0.0, pickupLon = 0.0, dropoffLat = 0.0, dropoffLon = 0.0,
        pickupName = "Harbor", dropoffName = "Airport",
        quoteJson = "{}", quoteSignature = "sig", quoteAmountMinor = 2500, quoteCurrency = "EUR",
        quoteMode = "upfront_locked", quoteMeteredCapMinor = 1500, quoteIssuedAtEpochSec = 0,
        quoteValidUntilEpochSec = 90, cancelFeeMinor = 0, createdAtEpochSec = createdAt,
        updatedAtEpochSec = createdAt,
    )

    // ------------------------- store contract -------------------------

    companion object {
        // VALID-UUID fixture ids (PG ?::uuid casts; hex letters only - the r46/r47 lesson).
        const val RIDER_1 = "a1000000-0000-0000-0000-00000000a101"
        const val RIDER_2 = "a1000000-0000-0000-0000-00000000a102"
        const val DRIVER_1 = "b2000000-0000-0000-0000-00000000b201"
        const val RIDE_A = "c3000000-0000-0000-0000-00000000c301"
        const val RIDE_B = "c3000000-0000-0000-0000-00000000c302"
        const val RIDE_C = "c3000000-0000-0000-0000-00000000c303"
    }

    private val pgUrl = System.getenv("POSTGRES_URL") ?: "jdbc:postgresql://localhost:5432/ridehailing"
    private val pgUser = System.getenv("POSTGRES_USER") ?: "ridehailing"
    private val pgPassword = System.getenv("POSTGRES_PASSWORD") ?: "test"

    private fun pgAvailable(): Boolean = try {
        DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { it.isValid(3) }
    } catch (_: Exception) {
        false
    }

    @Test
    fun `store contract - history filters agree across in-memory and PG`() {
        val variants = mutableListOf<Pair<String, RideStore>>(
            "in-memory" to InMemoryRideStore() as RideStore,
        )
        if (pgAvailable()) {
            Flyway.configure()
                .dataSource(pgUrl, pgUser, pgPassword)
                .locations("classpath:db/migration")
                .load()
                .migrate()
            // Per-test cleanup (r47b lesson): PG persists across runs; delete the
            // fixture rides + their users (FK order).
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                c.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM rides WHERE id IN ('$RIDE_A','$RIDE_B','$RIDE_C')")
                    st.executeUpdate("DELETE FROM app_user WHERE id IN ('$RIDER_1','$RIDER_2','$DRIVER_1')")
                }
            }
            // PG needs real user rows (rides FK).
            DriverManager.getConnection(pgUrl, pgUser, pgPassword).use { c ->
                listOf(RIDER_1, RIDER_2, DRIVER_1).forEach { uid ->
                    c.prepareStatement(
                        "INSERT INTO app_user (id, display_name, role, status, locale) " +
                            "VALUES (?::uuid, 'history-contract-seed', 'RIDER', 'ACTIVE', 'en') ON CONFLICT (id) DO NOTHING",
                    ).use { ps ->
                        ps.setString(1, uid)
                        ps.executeUpdate()
                    }
                }
            }
            variants.add("postgres" to com.ridehailing.backend.db.PgRideStore { DriverManager.getConnection(pgUrl, pgUser, pgPassword) })
        }
        variants.forEach { (tag, store) ->
            // The driver assignment rides the REAL claim path: PgRideStore.insert does
            // NOT bind driver_id (only claimForDriver does - run 46588317973 lesson),
            // and a claim needs REQUESTED (the state machine's gate) -> insert
            // REQUESTED, claim, then drive to COMPLETED.
            val a = store.insert(ride(RIDER_1, RIDE_A, RideStatus.REQUESTED, "standard", 300))
            val b = store.insert(ride(RIDER_1, RIDE_B, RideStatus.CANCELLED_BY_RIDER, "van", 200))
            val c = store.insert(ride(RIDER_2, RIDE_C, RideStatus.COMPLETED, "standard", 100))
            val claimed = store.claimForDriver(a.id, DRIVER_1, 350, "123456")
            assertTrue(claimed != null && claimed.driverId == DRIVER_1, "[$tag] claim assigns the driver")
            val backToCompleted = store.updateStatus(a.id, RideStatus.COMPLETED, 400)
            assertTrue(backToCompleted != null, "[$tag] claimed ride back to COMPLETED")

            // Rider scope: only the rider's rides, newest first.
            assertEquals(listOf(a.id, b.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, null, null, null, 50, 0).map { it.id }, "[$tag] rider scope newest first")
            assertEquals(listOf(c.id), store.history(RideStore.HistoryScope.RIDER, RIDER_2, null, null, null, null, 50, 0).map { it.id }, "[$tag] scope isolation")

            // Status filter.
            assertEquals(listOf(a.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, RideStatus.COMPLETED, null, null, null, 50, 0).map { it.id }, "[$tag] status filter")

            // Type filter.
            assertEquals(listOf(b.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, "van", null, null, 50, 0).map { it.id }, "[$tag] type filter")

            // Date window (inclusive bounds).
            assertEquals(listOf(a.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, null, 250, null, 50, 0).map { it.id }, "[$tag] from bound")
            assertEquals(listOf(b.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, null, null, 250, 50, 0).map { it.id }, "[$tag] to bound")
            assertEquals(listOf(a.id, b.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, null, 200, 300, 50, 0).map { it.id }, "[$tag] inclusive window")

            // Driver scope.
            assertEquals(listOf(a.id), store.history(RideStore.HistoryScope.DRIVER, DRIVER_1, null, null, null, null, 50, 0).map { it.id }, "[$tag] driver scope")

            // Paging.
            assertEquals(1, store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, null, null, null, 1, 0).size, "[$tag] limit")
            assertEquals(listOf(b.id), store.history(RideStore.HistoryScope.RIDER, RIDER_1, null, null, null, null, 50, 1).map { it.id }, "[$tag] offset")

        }
    }

    // ------------------------- receipt service -------------------------

    private fun service(store: RideStore = InMemoryRideStore()): ReceiptService = ReceiptService(rides = store)

    @Test
    fun `receipt is participant-only and COMPLETED-only`() {
        val store = InMemoryRideStore()
        val rider = user(Role.RIDER, RIDER_1)
        val driver = user(Role.DRIVER, DRIVER_1)
        val outsider = user(Role.RIDER, RIDER_2)
        store.insert(ride(RIDER_1, RIDE_A, RideStatus.COMPLETED, driverId = DRIVER_1))
        store.insert(ride(RIDER_1, RIDE_B, RideStatus.IN_PROGRESS))
        val svc = service(store)

        val ok = svc.receiptFor(rider, RIDE_A)
        assertTrue(ok is ReceiptService.ReceiptResult.Pdf, "rider downloads")
        assertTrue(ok.bytes.decodeToString(0, 8).startsWith("%PDF-1.4"), "the bytes ARE a PDF 1.4 file")
        assertTrue(ok.bytes.decodeToString().contains("RIDE RECEIPT"), "the receipt text renders")
        assertTrue(ok.bytes.decodeToString().contains("25.00"), "the fare amount renders")

        val driverOk = svc.receiptFor(driver, RIDE_A)
        assertTrue(driverOk is ReceiptService.ReceiptResult.Pdf, "the assigned driver downloads too")

        assertEquals(403, (svc.receiptFor(outsider, RIDE_A) as ReceiptService.ReceiptResult.Error).status, "outsider 403")
        assertEquals("receipt_forbidden", (svc.receiptFor(outsider, RIDE_A) as ReceiptService.ReceiptResult.Error).code)
        assertEquals(409, (svc.receiptFor(rider, RIDE_B) as ReceiptService.ReceiptResult.Error).status, "non-terminal 409")
        assertEquals("receipt_not_ready", (svc.receiptFor(rider, RIDE_B) as ReceiptService.ReceiptResult.Error).code)
        assertEquals(404, (svc.receiptFor(rider, "nope") as ReceiptService.ReceiptResult.Error).status, "unknown 404")
    }

    // ------------------------- route flows -------------------------

    private fun withApp(graph: AuthGraph = AuthGraph(), block: suspend (HttpClient, AuthGraph) -> Unit) =
        testApplication {
            application { module(testProfile = false, auth = graph) }
            block(client, graph)
        }

    private fun createUserIn(graph: AuthGraph, phone: String, role: Role): User {
        val user = User(
            id = Ids.newId(), phone = phone, email = null,
            passwordHash = graph.passwords.hash("password-1"),
            displayName = "User ${role.name}", role = role, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        graph.users.insert(user)
        return user
    }

    private suspend fun HttpResponse.json(): kotlinx.serialization.json.JsonObject =
        Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.postLogin(identifier: String, password: String): HttpResponse =
        post("/v1/auth/login/password") {
            contentType(io.ktor.http.ContentType.Application.Json)
            setBody("""{"identifier":"$identifier","password":"$password"}""")
        }

    private suspend fun HttpResponse.token(): String {
        assertEquals(HttpStatusCode.OK, status)
        return Json.parseToJsonElement(bodyAsText()).jsonObject["tokens"]!!
            .jsonObject["accessToken"]!!.jsonPrimitive.content
    }

    @Test
    fun `history routes - literal routes win over the id route, filters validate verbatim`() = withApp { client, graph ->
        createUserIn(graph, "33650000501", Role.RIDER)
        val token = client.postLogin("33650000501", "password-1").token()
        // A ride booked through the API so the id route vs history route distinction is real.
        val booking = client.post("/v1/rides") {
            contentType(io.ktor.http.ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(
                """{"pickupLat":43.7384,"pickupLon":7.4246,"dropoffLat":43.7543,"dropoffLon":7.4312,""" +
                    """"city":"monaco","rideType":"standard","paymentMethod":"CASH"}""",
            )
        }
        assertEquals(HttpStatusCode.Created, booking.status, booking.bodyAsText())

        // The history route answers the LIST (not swallowed by /{id}).
        val list = client.get("/v1/rides/history") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, list.status, list.bodyAsText())
        assertEquals(1, list.json()["rides"]!!.jsonArray.size, "the booked ride is in history")

        // Filters validate verbatim.
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/rides/history?status=WAT") { header(HttpHeaders.Authorization, "Bearer $token") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/rides/history?limit=0") { header(HttpHeaders.Authorization, "Bearer $token") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/rides/history?from=abc") { header(HttpHeaders.Authorization, "Bearer $token") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/rides/history?type=${"x".repeat(33)}") { header(HttpHeaders.Authorization, "Bearer $token") }.status)

        // The empty-filter history is owner-scoped: another rider sees nothing.
        createUserIn(graph, "33650000502", Role.RIDER)
        val otherToken = client.postLogin("33650000502", "password-1").token()
        val otherList = client.get("/v1/rides/history") { header(HttpHeaders.Authorization, "Bearer $otherToken") }
        assertEquals(0, otherList.json()["rides"]!!.jsonArray.size, "owner-scoped history")
    }

    @Test
    fun `receipt route - COMPLETED ride returns a PDF, gates render verbatim`() = withApp { client, graph ->
        val rider = createUserIn(graph, "33650000503", Role.RIDER)
        val riderToken = client.postLogin("33650000503", "password-1").token()
        val ride = graph.rideStore.insert(
            ride(rider.id, RIDE_A, RideStatus.COMPLETED),
        )
        val res = client.get("/v1/rides/${ride.id}/receipt") { header(HttpHeaders.Authorization, "Bearer $riderToken") }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        assertTrue(res.headers["Content-Type"]!!.contains("application/pdf"), "PDF content type")
        assertTrue(res.bodyAsText().startsWith("%PDF-1.4"), "the body is a PDF")

        // Non-terminal 409; outsider 403; unknown 404.
        val pending = graph.rideStore.insert(ride(rider.id, RIDE_B, RideStatus.REQUESTED))
        assertEquals(HttpStatusCode.Conflict, client.get("/v1/rides/${pending.id}/receipt") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)
        createUserIn(graph, "33650000504", Role.RIDER)
        val otherToken = client.postLogin("33650000504", "password-1").token()
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/rides/${ride.id}/receipt") { header(HttpHeaders.Authorization, "Bearer $otherToken") }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/rides/00000000-0000-0000-0000-00000000dead/receipt") { header(HttpHeaders.Authorization, "Bearer $riderToken") }.status)
    }
}
