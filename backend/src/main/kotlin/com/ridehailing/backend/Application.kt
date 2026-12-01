package com.ridehailing.backend

import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.auth.DevInboxOtpProvider
import com.ridehailing.backend.auth.EmailOtpProvider
import com.ridehailing.backend.auth.HttpRemoteTransport
import com.ridehailing.backend.auth.InMemoryDeviceStore
import com.ridehailing.backend.auth.InMemoryUserStore
import com.ridehailing.backend.auth.JwtService
import com.ridehailing.backend.auth.LoginMethodsConfig
import com.ridehailing.backend.auth.OtpChannel
import com.ridehailing.backend.auth.OtpService
import com.ridehailing.backend.auth.PasswordService
import com.ridehailing.backend.auth.SmsGatewayOtpProvider
import com.ridehailing.backend.auth.TelegramBotOtpProvider
import com.ridehailing.backend.auth.UserStore
import com.ridehailing.backend.auth.User
import com.ridehailing.backend.auth.UserStatus
import com.ridehailing.backend.auth.Role
import com.ridehailing.backend.auth.DeviceStore
import com.ridehailing.backend.auth.authRoutes
import com.ridehailing.backend.security.adminSecurityRoutes
import com.ridehailing.backend.security.privacyRoutes
import com.ridehailing.backend.config.ConfigService
import com.ridehailing.backend.config.SignedConfigBundle
import com.ridehailing.backend.config.configRoutes
import com.ridehailing.backend.config.cancellationConfigRoutes
import com.ridehailing.backend.config.promoConfigRoutes
import com.ridehailing.backend.config.schedulingConfigRoutes
import com.ridehailing.backend.config.riderLimitsConfigRoutes
import com.ridehailing.backend.fares.FareService
import com.ridehailing.backend.fares.OsrmClient
import com.ridehailing.backend.fares.fareRoutes
import com.ridehailing.backend.events.EventChain
import com.ridehailing.backend.health.healthRoutes
import com.ridehailing.backend.rides.RideService
import com.ridehailing.backend.rides.InMemoryRideStore
import com.ridehailing.backend.rides.ScheduledRideService
import com.ridehailing.backend.rides.scheduledRideRoutes
import com.ridehailing.backend.rides.rideRoutes
import com.ridehailing.backend.rides.ratingRoutes
import com.ridehailing.backend.rides.chatRoutes
import com.ridehailing.backend.rides.safetyRoutes
import com.ridehailing.backend.mesh.adminMeshRoutes
import com.ridehailing.backend.mesh.meshGatewayRoutes
import com.ridehailing.backend.rides.adminSafetyRoutes
import com.ridehailing.backend.analytics.adminAnalyticsRoutes
import com.ridehailing.backend.support.supportRoutes
import com.ridehailing.backend.support.adminSupportRoutes
import com.ridehailing.backend.notifications.notificationRoutes
import com.ridehailing.backend.notifications.notificationWsRoutes
import com.ridehailing.backend.rides.chatWsRoutes
import com.ridehailing.backend.rides.shareRoutes
import com.ridehailing.backend.rides.adminReportRoutes
import com.ridehailing.backend.rides.driverRoutes
import com.ridehailing.backend.rides.adminLiveRoutes
import com.ridehailing.backend.rides.adminTripRoutes
import com.ridehailing.backend.verification.verificationRoutes
import com.ridehailing.backend.wallet.WalletService
import com.ridehailing.backend.wallet.walletRoutes
import com.ridehailing.backend.wallet.walletConfigRoutes
import com.ridehailing.backend.rbac.AdminService
import com.ridehailing.backend.rbac.adminRoutes
import com.ridehailing.backend.testprofile.testRoutes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

const val BACKEND_VERSION = "0.1.0"

/** Registered method map used to compute RFC 9110 Allow headers on 405s (ST204 check). */
private val ROUTE_METHODS: Map<String, String> = mapOf(
    "/health" to "GET",
    "/test/barrier" to "GET",
    "/test/seed" to "POST",
    "/test/otp/latest" to "GET",
    "/v1/auth/register" to "POST",
    "/v1/auth/login/password" to "POST",
    "/v1/auth/otp/request" to "POST",
    "/v1/auth/otp/verify" to "POST",
    "/v1/auth/refresh" to "POST",
    "/v1/auth/logout" to "POST",
    "/v1/me" to "GET",
    "/v1/me/sessions" to "GET",
    "/v1/me/sessions/{familyId}" to "DELETE",
    "/v1/config" to "GET",
    "/v1/admin/config/login-methods" to "GET, PATCH",
    "/v1/admin/config/fares" to "GET, PATCH",
    "/v1/admin/config/wallet" to "GET, PATCH",
    "/v1/admin/config/promos" to "GET, PATCH",
    "/v1/admin/config/cancellation" to "GET, PATCH",
    "/v1/admin/config/scheduling" to "GET, PATCH",
    // P8-4 rider-limits config section (same GET, PATCH surface as the siblings).
    "/v1/admin/config/rider-limits" to "GET, PATCH",
    "/v1/admin/rides" to "GET",
    "/v1/admin/rides/{id}" to "GET",
    "/v1/admin/rides/{id}/cancel" to "POST",
    "/v1/admin/rides/{id}/refund" to "POST",
    "/v1/admin/live" to "GET",
    "/v1/wallet" to "GET",
    "/v1/wallet/transactions" to "GET",
    "/v1/wallet/transfer" to "POST",
    "/v1/admin/users/{id}/wallet-credit" to "POST",
    // P6-1 verification center (round-23: the fuzzer hit these - ST204 TRACE 404s +
    // ST205 wrong Allow from the generic else-fallthrough; every path needs its
    // exact method list here).
    "/v1/verification" to "POST",
    "/v1/verification/me" to "GET",
    "/v1/admin/verification" to "GET",
    "/v1/admin/verification/{id}" to "GET",
    "/v1/admin/verification/{id}/approve" to "POST",
    "/v1/admin/verification/{id}/reject" to "POST",
    "/v1/rides/estimate" to "POST",
    "/v1/rides" to "GET, POST",
    "/v1/rides/{id}" to "GET",
    "/v1/rides/{id}/cancel" to "POST",
    // P8-3 scheduled rides (rider booking-intent surface; dispatch is the poller's job).
    "/v1/scheduled-rides" to "GET, POST",
    "/v1/scheduled-rides/{id}" to "GET, PATCH",
    "/v1/scheduled-rides/{id}/cancel" to "POST",
    // P8-2 ratings + reports (rating/report POST both roles; user rating aggregate GET).
    "/v1/rides/{id}/rating" to "POST",
    "/v1/rides/{id}/report" to "POST",
    "/v1/users/{id}/rating" to "GET",
    "/v1/admin/reports" to "GET",
    "/v1/admin/reports/{id}" to "GET",
    "/v1/admin/reports/{id}/resolve" to "POST",
    // P5 driver flow (round-15: the missing entries made the catch-all answer
    // Allow: GET for the POST-only action paths - schemathesis ST205/ST204).
    "/v1/driver/duty" to "POST",
    "/v1/driver/rides/available" to "GET",
    "/v1/driver/rides" to "GET",
    "/v1/rides/{id}/accept" to "POST",
    "/v1/rides/{id}/arrive" to "POST",
    "/v1/rides/{id}/start" to "POST",
    "/v1/rides/{id}/complete" to "POST",
    "/v1/admin/users" to "GET, POST",
    "/v1/admin/users/{id}" to "GET, PATCH",
    "/v1/admin/users/{id}/reset-password" to "POST",
    "/v1/admin/users/{id}/force-logout" to "POST",
    "/v1/admin/audit" to "GET",
    // P8-7 support (templates documented for the registered-map contract; live paths
    // answer via the allowFor/isKnownRoutePath parameterized rules below).
    "/v1/support/tickets" to "GET, POST",
    "/v1/support/tickets/{id}" to "GET",
    "/v1/support/tickets/{id}/messages" to "POST",
    "/v1/admin/support-tickets" to "GET",
    "/v1/admin/support-tickets/{id}" to "GET",
    "/v1/admin/support-tickets/{id}/messages" to "POST",
    "/v1/admin/support-tickets/{id}/resolve" to "POST",
    // P9-1 notifications (inbox + read receipts + preference center).
    "/v1/notifications" to "GET",
    "/v1/notifications/read-all" to "POST",
    "/v1/notifications/{id}/read" to "POST",
    "/v1/notifications/preferences" to "GET, PUT",
    // P9-4 security center (rider privacy + admin queue).
    "/v1/privacy/export-request" to "POST",
    "/v1/privacy/delete-request" to "POST",
    "/v1/privacy/requests" to "GET",
    "/v1/admin/security/events" to "GET",
    "/v1/admin/security/doc-rechecks" to "POST",
    // P9-5 history + receipt.
    "/v1/rides/history" to "GET",
    "/v1/driver/rides/history" to "GET",
    // Part C Stage 5: mesh gateway (public forward leg + key registration + admin tables).
    "/v1/mesh/gateway" to "POST",
    "/v1/mesh/keys" to "POST",
    "/v1/mesh/keys/backend" to "GET",
    "/v1/admin/mesh/gateway-calls" to "GET",
    "/v1/admin/mesh/gateway-calls/{id}" to "GET",
    "/v1/admin/mesh/keys/{ownerId}/revoke" to "POST",
)

internal fun allowFor(path: String): String = when {
    ROUTE_METHODS.containsKey(path) -> ROUTE_METHODS[path]!!
    path.startsWith("/test/barrier") -> "GET"
    path.startsWith("/test/seed") -> "POST"
    path.startsWith("/test/otp/") -> "GET"
    path.startsWith("/v1/me/sessions/") -> "DELETE"
    path.startsWith("/v1/admin/users/") && path.endsWith("/reset-password") -> "POST"
    path.startsWith("/v1/admin/users/") && path.endsWith("/force-logout") -> "POST"
    path.startsWith("/v1/admin/users/") && path.endsWith("/wallet-credit") -> "POST"
    path.startsWith("/v1/admin/users/") -> "GET, PATCH"
    path.startsWith("/v1/wallet/transactions") -> "GET"
    path == "/v1/wallet" -> "GET"
    path == "/v1/wallet/transfer" -> "POST"
    path.startsWith("/v1/admin/config/fares") -> "GET, PATCH"
    path.startsWith("/v1/admin/config/wallet") -> "GET, PATCH"
    path.startsWith("/v1/admin/config/promos") -> "GET, PATCH"
    path.startsWith("/v1/admin/config/cancellation") -> "GET, PATCH"
    path.startsWith("/v1/admin/config/scheduling") -> "GET, PATCH"
    path.startsWith("/v1/admin/config/rider-limits") -> "GET, PATCH"
    path.startsWith("/v1/admin/rides/") && path.endsWith("/cancel") -> "POST"
    path.startsWith("/v1/admin/rides/") && path.endsWith("/refund") -> "POST"
    path.startsWith("/v1/admin/rides") -> "GET"
    // P8-2 admin report queue (resolve POST must precede the generic reports GET).
    path.startsWith("/v1/admin/reports/") && path.endsWith("/resolve") -> "POST"
    path.startsWith("/v1/admin/reports") -> "GET"
    path.startsWith("/v1/rides/") && path.endsWith("/cancel") -> "POST"
    // P8-3 scheduled-ride action path (must precede the generic scheduled-rides rule).
    path.startsWith("/v1/scheduled-rides/") && path.endsWith("/cancel") -> "POST"
    path.startsWith("/v1/scheduled-rides/") -> "GET, PATCH"
    // P8-2 rating/report action paths (must precede the generic /v1/rides/ rule).
    path.startsWith("/v1/rides/") && path.endsWith("/rating") -> "POST"
    path.startsWith("/v1/rides/") && path.endsWith("/report") -> "POST"
    // P8-5 chat/share + P8-6 sos/check-in sub-resources (schemathesis ST205: the
    // generic /v1/rides/ GET rule mis-advertised them - the api-contract job had
    // been skipped on every run since they landed, so the drift stayed invisible).
    path.startsWith("/v1/rides/") && path.endsWith("/chat") -> "GET, POST"
    path.startsWith("/v1/rides/") && path.endsWith("/share") -> "POST"
    path.startsWith("/v1/rides/") && path.endsWith("/sos") -> "POST"
    path.startsWith("/v1/rides/") && path.endsWith("/checkin") -> "POST"
    path.startsWith("/v1/users/") && path.endsWith("/rating") -> "GET"
    // P5 driver action paths (must precede the generic /v1/rides/ rule).
    path.startsWith("/v1/rides/") && path.endsWith("/accept") -> "POST"
    path.startsWith("/v1/rides/") && path.endsWith("/arrive") -> "POST"
    path.startsWith("/v1/rides/") && path.endsWith("/start") -> "POST"
    path.startsWith("/v1/rides/") && path.endsWith("/complete") -> "POST"
    path.startsWith("/v1/driver/duty") -> "POST"
    path.startsWith("/v1/driver/rides/available") -> "GET"
    // P8-5b mid-trip position ping (POST) must precede the generic driver-rides GET.
    path.startsWith("/v1/driver/rides/") && path.endsWith("/position") -> "POST"
    // P9-5 history + receipt GETs (must precede the generic rides/driver rules).
    path == "/v1/driver/rides/history" -> "GET"
    path.startsWith("/v1/driver/rides") -> "GET"
    // Part C Stage 5: parameterized mesh shapes (wire ids resolve like templates).
    path.startsWith("/v1/admin/mesh/gateway-calls/") -> "GET"
    path.startsWith("/v1/admin/mesh/keys/") && path.endsWith("/revoke") -> "POST"
    path.startsWith("/v1/mesh/keys/") -> "GET"
    path == "/v1/rides/history" -> "GET"
    path.startsWith("/v1/rides/") && path.endsWith("/receipt") -> "GET"
    path.startsWith("/v1/rides/") -> "GET"
    path == "/v1/rides" -> "GET, POST"
    path.startsWith("/v1/admin/verification/") && path.endsWith("/approve") -> "POST"
    path.startsWith("/v1/admin/verification/") && path.endsWith("/reject") -> "POST"
    path.startsWith("/v1/admin/verification/") -> "GET"
    path.startsWith("/v1/admin/verification") -> "GET"
    // Exact resources (ST205 wants exactly the documented methods per resource).
    path == "/v1/verification" -> "POST"
    path == "/v1/verification/me" -> "GET"
    // P8-7 support paths (endsWith actions must precede the generic resource rule).
    path.startsWith("/v1/support/tickets/") && path.endsWith("/messages") -> "POST"
    path.startsWith("/v1/support/tickets/") -> "GET"
    path == "/v1/support/tickets" -> "GET, POST"
    path.startsWith("/v1/admin/support-tickets/") && path.endsWith("/resolve") -> "POST"
    path.startsWith("/v1/admin/support-tickets/") && path.endsWith("/messages") -> "POST"
    path.startsWith("/v1/admin/support-tickets/") -> "GET"
    path.startsWith("/v1/admin/audit") -> "GET"
    // P8-6 emergency contacts: {id} DELETE vs the collection GET, POST (ST205).
    path.startsWith("/v1/me/contacts/") -> "DELETE"
    path == "/v1/me/contacts" -> "GET, POST"
    // P8-5c public share snapshot (GET only - POST is undocumented; ST205).
    path.startsWith("/v1/share/") -> "GET"
    // P8-6 admin incident workflow: ack/resolve POSTs precede the {id}/list GETs.
    path.startsWith("/v1/admin/safety-incidents/") && path.endsWith("/ack") -> "POST"
    path.startsWith("/v1/admin/safety-incidents/") && path.endsWith("/resolve") -> "POST"
    path.startsWith("/v1/admin/safety-incidents/") -> "GET"
    path == "/v1/admin/safety-incidents" -> "GET"
    // P9-1 notification paths (read-all must precede the generic /{id}/read rule).
    path == "/v1/notifications/read-all" -> "POST"
    path == "/v1/notifications/preferences" -> "GET, PUT"
    path == "/v1/notifications" -> "GET"
    path.startsWith("/v1/notifications/") && path.endsWith("/read") -> "POST"
    // P9-3 analytics (GET-only summary; unknown /v1/admin/analytics/* shapes stay GET
    // so a future sub-resource cannot silently inherit a POST allowance - ST205).
    path == "/v1/admin/analytics/summary" -> "GET"
    path.startsWith("/v1/admin/analytics") -> "GET"
    // P9-4 security center: fulfill-delete/resolve POSTs precede the {id}/list GETs.
    path.startsWith("/v1/admin/security/events/") && path.endsWith("/fulfill-delete") -> "POST"
    path.startsWith("/v1/admin/security/events/") && path.endsWith("/resolve") -> "POST"
    path.startsWith("/v1/admin/security/events/") -> "GET"
    path == "/v1/admin/security/events" -> "GET"
    path == "/v1/admin/security/doc-rechecks" -> "POST"
    path == "/v1/privacy/export-request" -> "POST"
    path == "/v1/privacy/delete-request" -> "POST"
    path == "/v1/privacy/requests" -> "GET"
    else -> "GET, POST"
}

/**
 * True when the path template is REGISTERED in the API (exact map hit or one of the
 * parameterized prefixes). Used by the catch-all route to separate 405 (known path,
 * undeclared method - schemathesis ST204) from 404 (unknown path).
 */
private fun isKnownRoutePath(path: String): Boolean = when {
    // /test/* first: NOT known even though ROUTE_METHODS lists them - in release builds
    // those routes do not exist and the absence proof (HealthAndRoutesTest/AuthRoutesTest)
    // must keep answering 404.
    path.startsWith("/test/") -> false
    ROUTE_METHODS.containsKey(path) -> true
    path.startsWith("/health") -> true
    path.startsWith("/v1/auth/") -> true
    path.startsWith("/v1/me/sessions/") -> true
    path.startsWith("/v1/admin/") -> true
    path.startsWith("/v1/verification") -> true
    path.startsWith("/v1/rides/") -> true
    path.startsWith("/v1/share/") -> true
    path.startsWith("/v1/scheduled-rides/") -> true
    path.startsWith("/v1/me/contacts") -> true
    path.startsWith("/v1/support/") -> true
    path.startsWith("/v1/notifications/") -> true
    path == "/v1/notifications" -> true
    path.startsWith("/v1/users/") -> true
    path.startsWith("/v1/driver/") -> true
    path.startsWith("/v1/privacy/") -> true
    else -> false
}

/** Runtime dependency graph for the auth module (P1-2) + admin/RBAC (P1-3). */
class AuthGraph(
    val users: UserStore = InMemoryUserStore(),
    val passwords: PasswordService = PasswordService(),
    val tokens: JwtService = JwtService(),
    val devInbox: DevInboxOtpProvider = DevInboxOtpProvider(),
    val devices: DeviceStore = InMemoryDeviceStore(),
    val eventChain: EventChain = EventChain(),
    // P4-2: rides + ledger (in-memory default, PG in defaultGraph - CI double-verifies).
    val rideStore: com.ridehailing.backend.rides.RideStore = com.ridehailing.backend.rides.InMemoryRideStore(),
    // P8-2 ratings/reports stores (in-memory default, PG in defaultGraph - CI double-verifies).
    val ratingsStore: com.ridehailing.backend.rides.RatingsStore = com.ridehailing.backend.rides.InMemoryRatingsStore(),
    val reportsStore: com.ridehailing.backend.rides.ReportsStore = com.ridehailing.backend.rides.InMemoryReportsStore(),
    val verificationStore: com.ridehailing.backend.verification.VerificationStore =
        com.ridehailing.backend.verification.InMemoryVerificationStore(),
    // P8-3 scheduled rides (in-memory default, PG in defaultGraph - CI double-verifies).
    val scheduledRideStore: com.ridehailing.backend.rides.ScheduledRideStore =
        com.ridehailing.backend.rides.InMemoryScheduledRideStore(),
    // P8-5a rider<->driver chat (in-memory default, PG in defaultGraph - CI double-verifies).
    val chatStore: com.ridehailing.backend.rides.ChatStore =
        com.ridehailing.backend.rides.InMemoryChatStore(),
    // P8-6 safety: emergency contacts + incidents (in-memory default, PG in defaultGraph).
    val contactsStore: com.ridehailing.backend.rides.EmergencyContactStore =
        com.ridehailing.backend.rides.InMemoryEmergencyContactStore(),
    val safetyStore: com.ridehailing.backend.rides.SafetyStore =
        com.ridehailing.backend.rides.InMemorySafetyStore(),
    // P8-7 support tickets + threads (in-memory default, PG in defaultGraph).
    val supportStore: com.ridehailing.backend.support.SupportStore =
        com.ridehailing.backend.support.InMemorySupportStore(),
    // P9-1 notifications + prefs (in-memory default, PG in defaultGraph).
    val notificationStore: com.ridehailing.backend.notifications.NotificationStore =
        com.ridehailing.backend.notifications.InMemoryNotificationStore(),
    // P9-4 security center: event queue + login sightings (in-memory default, PG in defaultGraph).
    val securityEventStore: com.ridehailing.backend.security.SecurityEventStore =
        com.ridehailing.backend.security.InMemorySecurityEventStore(),
    val securitySightingStore: com.ridehailing.backend.security.SecuritySightingStore =
        com.ridehailing.backend.security.InMemorySecuritySightingStore(),
    val ledger: com.ridehailing.backend.ledger.LedgerStore = com.ridehailing.backend.ledger.InMemoryLedgerStore(),
    // P9-3 analytics (in-memory default, PG in defaultGraph): the default port wraps
    // the SAME in-memory ride/ledger instances (the casts hold on the default path -
    // defaultGraph replaces the store wholesale on the PG path).
    val analyticsStore: com.ridehailing.backend.analytics.AnalyticsStore =
        com.ridehailing.backend.analytics.InMemoryAnalyticsStore(
            rides = rideStore as com.ridehailing.backend.rides.InMemoryRideStore,
            ledger = ledger as com.ridehailing.backend.ledger.InMemoryLedgerStore,
        ),
    // Part C Stage 5: mesh gateway registry + admin tables (in-memory default,
    // PG in defaultGraph - CI double-verifies like every other store).
    val meshKeyStore: com.ridehailing.backend.mesh.MeshOriginKeyStore =
        com.ridehailing.backend.mesh.InMemoryMeshOriginKeyStore(),
    val meshCallStore: com.ridehailing.backend.mesh.MeshGatewayCallStore =
        com.ridehailing.backend.mesh.InMemoryMeshGatewayCallStore(),
    val meshIdentity: com.ridehailing.backend.mesh.MeshBackendIdentity =
        com.ridehailing.backend.mesh.MeshBackendIdentity(),
) {
    private val recorder = AuthService.EventChainRecorder { type, payload -> eventChain.append(type, payload) }

    /** P7-1 wallet service (rides on the same ledger the CI PG job double-verifies). */
    val walletService: WalletService by lazy {
        WalletService(
            ledger = ledger,
            users = object : WalletService.UserDirectory {
                override fun byPhone(phone: String) = users.findByPhone(phone)
                override fun byId(id: String) = users.findById(id)
            },
            config = { config.walletConfig },
        )
    }

    /** P1-5a: the live config center - owns LoginMethodsConfig + signed bundle history. */
    val config: ConfigService = ConfigService(
        bundle = SignedConfigBundle.inMemoryDevKeys(),
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    val otp = OtpService(providers = buildProviders(devInbox), loginMethods = { config.loginMethods })

    val service = AuthService(
        users = users,
        passwords = passwords,
        tokens = tokens,
        otp = otp,
        loginMethods = { config.loginMethods },
        eventRecorder = recorder,
        devices = devices,
    )

    val admin = AdminService(
        users = users,
        passwords = passwords,
        tokens = tokens,
        eventRecorder = recorder,
    )

    /** P4-1: fare engine - OSRM for live routes, straight-line fallback when unreachable. */
    val osrm: OsrmClient? = System.getenv("OSRM_URL")?.let { OsrmClient(it) }
        // Default: the compose osrm service port (geo profile); null = straight-line only.
        ?: OsrmClient("http://localhost:5000")

    val fareService = FareService(fares = { config.fares }, osrm = osrm)

    val rideService = RideService(
        store = rideStore,
        fares = { config.fares },
        bundle = config.quoteSigningBundle,
        ledger = ledger,
        walletProvider = { walletService },
        walletConfigProvider = { config.walletConfig },
        promoConfigProvider = { config.promos },
        cancellationConfigProvider = { config.cancellationConfig },
        riderLimitsConfigProvider = { config.riderLimits },
        osrm = osrm,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P8-2 ratings/tips/reports service over the SAME ride store + ledger. */
    val ratingsService = com.ridehailing.backend.rides.RatingsService(
        rides = rideStore,
        ratings = ratingsStore,
        reports = reportsStore,
        ledger = ledger,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P8-5a rider<->driver chat over the SAME ride store (transcript = the sync source). */
    val chatService = com.ridehailing.backend.rides.ChatService(
        rides = rideStore,
        chat = chatStore,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P8-5c trip share: participant mint + PUBLIC PII-free snapshot. */
    val shareService = com.ridehailing.backend.rides.ShareService(
        rides = rideStore,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P8-6 safety: emergency contacts + SOS + check-ins + the admin incident workflow. */
    val safetyService = com.ridehailing.backend.rides.SafetyService(
        rides = rideStore,
        contacts = contactsStore,
        incidents = safetyStore,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P8-7 support: tickets + chat threads + the admin inbox (computed SLA timers). */
    val supportService = com.ridehailing.backend.support.SupportService(
        tickets = supportStore,
        rides = rideStore,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P9-1 notifications: the user-facing projection of the event chain + preference center. */
    val notificationService = com.ridehailing.backend.notifications.NotificationService(
        store = notificationStore,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P9-3 analytics: windowed platform aggregates over the V20 views (PG) / in-memory facts. */
    val analyticsService = com.ridehailing.backend.analytics.AnalyticsService(analyticsStore)

    /** P9-5 ride receipt (COMPLETED-only, participant-only, hand-assembled PDF). */
    val receiptService = com.ridehailing.backend.rides.ReceiptService(rides = rideStore)

    /** Part C Stage 5: the backend mesh-gateway (signature/epoch/replay + decrypt + trip + QUOTE). */
    val meshGatewayService = com.ridehailing.backend.mesh.MeshGatewayService(
        keys = meshKeyStore,
        calls = meshCallStore,
        rideService = rideService,
        rides = rideStore,
        users = users,
        identity = meshIdentity,
        clock = java.time.Clock.systemUTC(),
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P9-4 security center: auth-side detection (NEW_DEVICE/NEW_IP/spike). */
    val securityCenter = com.ridehailing.backend.security.SecurityCenter(
        events = securityEventStore,
        sightings = securitySightingStore,
    )

    /** P9-4 security center queue workflow: privacy requests + doc re-checks + resolve. */
    val securityService = com.ridehailing.backend.security.SecurityService(
        events = securityEventStore,
        users = users,
        admin = admin,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    init {
        // P9-1: ride the event chain - every audited event (ride transitions, ticket
        // answers/resolves, safety ack/resolve) gets its user-facing notification with
        // ZERO edits to the emitting services. Listeners never break the audit chain.
        eventChain.onAppend(
            com.ridehailing.backend.notifications.NotificationEventTap(
                service = notificationService,
                rides = rideStore,
                tickets = supportStore,
                incidents = safetyStore,
            ),
        )
    }
    val verification = com.ridehailing.backend.verification.VerificationService(
        store = verificationStore,
        eventRecorder = { type, payload -> eventChain.append(type, payload) },
    )

    /** P8-3 scheduled-ride service: intent CRUD + the dispatch poller core (dispatchDue). */
    val scheduledRideService: ScheduledRideService by lazy {
        ScheduledRideService(
            store = scheduledRideStore,
            rideService = rideService,
            users = users,
            fares = { config.fares },
            schedulingConfigProvider = { config.schedulingConfig },
            eventRecorder = { type, payload -> eventChain.append(type, payload) },
        )
    }

    /**
     * Bootstrap admin (P1-3): when AUTH_BOOTSTRAP_ADMIN_PHONE + AUTH_BOOTSTRAP_ADMIN_PASSWORD
     * are set and NO admin exists, the first ADMIN_SUPER is created at startup (audited
     * with actorId "system"). Subsequent admins are created BY admins (AdminService guards
     * ADMIN_* role assignment to ADMIN_SUPER). No-op without the env pair.
     */
    fun bootstrapAdminFromEnv() {
        val phone = System.getenv("AUTH_BOOTSTRAP_ADMIN_PHONE") ?: return
        val password = System.getenv("AUTH_BOOTSTRAP_ADMIN_PASSWORD") ?: return
        val anyAdmin = users.search(null, 100, 0).any { it.role.isAdmin }
        if (anyAdmin) return
        val system = User(
            id = "system", phone = null, email = null, passwordHash = null,
            displayName = "system", role = Role.ADMIN_SUPER, status = UserStatus.ACTIVE,
            locale = "en", createdAtEpochSec = 0,
        )
        when (val r = admin.createUser(system, "Bootstrap Admin", phone, null, Role.ADMIN_SUPER, password, null)) {
            is AdminService.CreateResult.Created ->
                eventChain.append("system.admin_bootstrap", mapOf("userId" to r.user.id, "actorId" to "system"))
            else -> throw IllegalStateException("admin bootstrap failed: $r")
        }
    }

    private fun buildProviders(devInbox: DevInboxOtpProvider): Map<OtpChannel, com.ridehailing.backend.auth.OtpProvider> =
        buildMap {
            put(OtpChannel.SMS, devInbox) // dev inbox is the default SMS-transport adapter in dev/test
            System.getenv("SMS_GATEWAY_URL")?.let { url ->
                put(OtpChannel.SMS, SmsGatewayOtpProvider(url, System.getenv("SMS_GATEWAY_TOKEN"), System.getenv("SMS_GATEWAY_SENDER"), HttpRemoteTransport()))
            }
            System.getenv("TELEGRAM_BOT_TOKEN")?.let { token ->
                put(OtpChannel.TELEGRAM, TelegramBotOtpProvider(token, HttpRemoteTransport()))
            }
            System.getenv("SMTP_HOST")?.let { host ->
                put(
                    OtpChannel.EMAIL,
                    EmailOtpProvider(
                        host = host,
                        port = System.getenv("SMTP_PORT")?.toIntOrNull() ?: 587,
                        username = System.getenv("SMTP_USERNAME") ?: "",
                        password = System.getenv("SMTP_PASSWORD") ?: "",
                        fromAddress = System.getenv("SMTP_FROM") ?: "",
                    ),
                )
            }
        }
}

/**
 * Default graph: in-memory unless POSTGRES_URL is set, in which case Flyway migrates
 * (V1+V2) and the PG-backed stores take over (P1-3e). Same ports either way - the
 * route layer and tests are storage-agnostic.
 */
fun defaultGraph(): AuthGraph {
    val url = System.getenv("POSTGRES_URL") ?: return AuthGraph()
    val user = System.getenv("POSTGRES_USER") ?: "ridehailing"
    val password = System.getenv("POSTGRES_PASSWORD") ?: "test"
    val connect = { java.sql.DriverManager.getConnection(url, user, password) }
    // PgEventStore.open runs Flyway (V1+V2) and reloads the persisted chain.
    val events = com.ridehailing.backend.db.PgEventStore.open(url, user, password)
    return AuthGraph(
        users = com.ridehailing.backend.db.PgUserStore(connect),
        devices = com.ridehailing.backend.db.PgDeviceStore(connect),
        eventChain = events,
        ledger = com.ridehailing.backend.db.PgLedgerStore(connect),
        rideStore = com.ridehailing.backend.db.PgRideStore(connect),
        ratingsStore = com.ridehailing.backend.db.PgRatingsStore(connect),
        reportsStore = com.ridehailing.backend.db.PgReportsStore(connect),
        verificationStore = com.ridehailing.backend.db.PgVerificationStore(connect),
        scheduledRideStore = com.ridehailing.backend.db.PgScheduledRideStore(connect),
        chatStore = com.ridehailing.backend.db.PgChatStore(connect),
        contactsStore = com.ridehailing.backend.db.PgEmergencyContactStore(connect),
        safetyStore = com.ridehailing.backend.db.PgSafetyStore(connect),
        supportStore = com.ridehailing.backend.db.PgSupportStore(connect),
        notificationStore = com.ridehailing.backend.db.PgNotificationStore(connect),
        analyticsStore = com.ridehailing.backend.db.PgAnalyticsStore(connect),
        securityEventStore = com.ridehailing.backend.db.PgSecurityEventStore(connect),
        securitySightingStore = com.ridehailing.backend.db.PgSecuritySightingStore(connect),
        meshKeyStore = com.ridehailing.backend.db.PgMeshOriginKeyStore(connect),
        meshCallStore = com.ridehailing.backend.db.PgMeshGatewayCallStore(connect),
    )
}

/**
 * Application module. The test profile enables the /test/ routes (barrier + seed +
 * dev-inbox OTP retrieval) used by cross-actor E2E (D5). A test proves these routes
 * are absent when the profile is off (release builds).
 */
fun Application.module(
    testProfile: Boolean = System.getenv("TEST_PROFILE") == "true",
    auth: AuthGraph = defaultGraph(),
) {
    // P8-5b: self-hosted WS gateway (chat streaming over /v1/ws/chat/{rideId}).
    install(io.ktor.server.websocket.WebSockets)
    install(ContentNegotiation) {
        // Forward-compatible parsing (D46): unknown keys are ignored (schema-valid requests
        // must not 400 on additionalProperties), defaults are ALWAYS encoded so required
        // fields like AuthSuccess.created never vanish from responses.
        json(
            kotlinx.serialization.json.Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            },
        )
    }
    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, _ ->
            call.respond(
                HttpStatusCode.NotFound,
                ErrorDto(code = "not_found", message = "Resource not found"),
            )
        }
        // RFC 9110: 405 must carry Allow listing supported methods (contract-checked by schemathesis ST204).
        status(HttpStatusCode.MethodNotAllowed) { call, _ ->
            val allow = allowFor(call.request.path())
            call.response.headers.append(HttpHeaders.Allow, allow)
            call.respond(HttpStatusCode.MethodNotAllowed, ErrorDto(code = "method_not_allowed", message = "Allowed: $allow"))
        }
        // Missing/unsupported Content-Type on POSTs -> 415 with the documented Error body
        // (schemathesis ST103/ST108; Ktor's default 415 carries no JSON body).
        status(HttpStatusCode.UnsupportedMediaType) { call, _ ->
            call.respond(
                HttpStatusCode.UnsupportedMediaType,
                ErrorDto(code = "unsupported_media_type", message = "Content-Type must be application/json"),
            )
        }
        // Malformed/unreadable request bodies are client errors (schemathesis ST101/ST103):
        // Ktor wraps body-conversion failures in BadRequestException; answer 400, not 500.
        exception<io.ktor.server.plugins.BadRequestException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorDto(code = "invalid_body", message = "Malformed or unreadable request body"),
            )
        }
        // Invalid UTF-8 request bytes escape receiveText() as MalformedInputException
        // (NOT a BadRequestException - schemathesis fuzzing ST101/ST103 caught it as a
        // 500 on the admin ticket-reply path, r47f); a body the server cannot even
        // decode is a client error.
        exception<io.ktor.utils.io.charsets.MalformedInputException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorDto(code = "invalid_body", message = "Malformed or unreadable request body"),
            )
        }
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("UNHANDLED-500", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorDto(code = "internal_error", message = "Internal error"),
            )
        }
    }
    val eventChain = auth.eventChain
    val configBundle = SignedConfigBundle.inMemoryDevKeys()
    auth.bootstrapAdminFromEnv()
    if (!testProfile) {
        // P8-3 dispatch poller (deployment ticker; tests drive dispatchDue directly
        // with an injected clock). Daemon + swallow-per-tick: a failed tick never
        // kills the poller, the next tick retries.
        val poller = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "scheduled-dispatch-poller").apply { isDaemon = true }
        }
        poller.scheduleWithFixedDelay(
            {
                try {
                    auth.scheduledRideService.dispatchDue()
                } catch (_: Exception) {
                    // retried on the next tick
                }
            },
            15, 30, java.util.concurrent.TimeUnit.SECONDS,
        )
    }
    routing {
        healthRoutes(version = BACKEND_VERSION)
        authRoutes(auth.service, auth.securityCenter)
        adminRoutes(auth.service, auth.admin, auth.eventChain)
        configRoutes(auth.config, auth.service)
        fareRoutes(auth.service, auth.fareService, auth.config)
        rideRoutes(auth.service, auth.rideService, auth.config.publicKeyHex(), auth.ratingsService, auth.receiptService, auth.rideStore)
        ratingRoutes(auth.service, auth.ratingsService)
        chatRoutes(auth.service, auth.chatService)
        chatWsRoutes(auth.service, auth.chatService)
        shareRoutes(auth.service, auth.shareService)
        adminReportRoutes(auth.service, auth.ratingsService)
        safetyRoutes(auth.service, auth.safetyService)
        adminSafetyRoutes(auth.service, auth.safetyService)
        driverRoutes(auth.service, auth.rideService, auth.rideStore)
        adminTripRoutes(auth.service, auth.rideStore, auth.eventChain, auth.rideService, auth.walletService, auth.chatService)
        adminLiveRoutes(auth.service, auth.rideService, auth.rideStore)
        meshGatewayRoutes(auth.service, auth.meshGatewayService, auth.meshIdentity, auth.meshKeyStore, auth.eventChain)
        adminMeshRoutes(auth.service, auth.meshCallStore, auth.meshKeyStore, auth.eventChain)
        verificationRoutes(auth.service, auth.verification)
        walletRoutes(auth.service, auth.walletService)
        walletConfigRoutes(auth.service, auth.config)
        promoConfigRoutes(auth.service, auth.config)
        cancellationConfigRoutes(auth.service, auth.config)
        schedulingConfigRoutes(auth.service, auth.config)
        riderLimitsConfigRoutes(auth.service, auth.config)
        scheduledRideRoutes(auth.service, auth.scheduledRideService)
        // P8-7 support: participant tickets/threads + the admin inbox (SUPPORT_READ/WRITE).
        supportRoutes(auth.service, auth.supportService)
        adminSupportRoutes(auth.service, auth.supportService)
        // P9-1 notifications: inbox + read receipts + preference center + live WS.
        notificationRoutes(auth.service, auth.notificationService)
        notificationWsRoutes(auth.service, auth.notificationService, java.time.Clock.systemUTC())
        // P9-3 analytics: the admin summary (ANALYTICS_READ, V20 views on PG).
        adminAnalyticsRoutes(auth.service, auth.analyticsService)
        // P9-4 security center: rider privacy requests + the admin queue (SECURITY_READ/WRITE).
        privacyRoutes(auth.service, auth.securityService)
        adminSecurityRoutes(auth.service, auth.securityService)
        if (testProfile) testRoutes(eventChain, configBundle, auth.devInbox)
        // Catch-all (registered LAST - earlier routes win at equal resolution quality):
        // Ktor answers 404 for a KNOWN path hit with an undeclared method, but the
        // contract expects 405 + Allow (RFC 9110, schemathesis ST204). Known path ->
        // 405 with the computed Allow header; unknown path -> the standard 404 body.
        route("{...}") {
            handle {
                val path = call.request.path()
                if (isKnownRoutePath(path)) {
                    val allow = allowFor(path)
                    // NO Allow append here - the status(HttpStatusCode.MethodNotAllowed)
                    // hook below is the SINGLE header source (round-23: the double append
                    // produced "GET, POST, GET, POST" -> schemathesis ST205).
                    call.respond(
                        HttpStatusCode.MethodNotAllowed,
                        ErrorDto(code = "method_not_allowed", message = "Allowed: $allow"),
                    )
                } else {
                    call.respond(
                        HttpStatusCode.NotFound,
                        ErrorDto(code = "not_found", message = "Resource not found"),
                    )
                }
            }
        }
    }
}

fun main() {
    embeddedServer(Netty, port = 8080, host = "0.0.0.0") { module() }.start(wait = true)
}

@Serializable
data class ErrorDto(val code: String, val message: String, val traceId: String? = null)
