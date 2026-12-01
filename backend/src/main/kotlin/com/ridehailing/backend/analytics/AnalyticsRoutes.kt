package com.ridehailing.backend.analytics

import com.ridehailing.backend.ErrorDto
import com.ridehailing.backend.auth.AuthService
import com.ridehailing.backend.rbac.Perm
import com.ridehailing.backend.rbac.withPermission
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

/**
 * P9-3 admin analytics routes (spec admin §analytics). RBAC ANALYTICS_READ
 * (super+ops+finance+readonly, Rbac.kt - support/verifier are 403 by design).
 *
 * - GET /v1/admin/analytics/summary?days=N -> 200 AnalyticsSummary; 400
 *   invalid_window (N not an integer or outside 1..90); 401/403 per the guard.
 *
 * UTC day/week buckets; rolling window (now - days*86400); revenue = CREDIT
 * legs into the platform fee wallet grouped by ledger ref_type (commission,
 * cancel fees, refunds, admin credits - tips are commission-free and
 * honestly absent). No pagination: the window bounds every list.
 */
fun Route.adminAnalyticsRoutes(service: AuthService, analytics: AnalyticsService) {
    route("/v1/admin/analytics") {
        get("/summary") {
            call.withPermission(service, Perm.ANALYTICS_READ) { _ ->
                val raw = call.request.queryParameters["days"]
                if (raw != null) {
                    val days = raw.toIntOrNull()
                    if (days == null || days < AnalyticsService.MIN_DAYS || days > AnalyticsService.MAX_DAYS) {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            ErrorDto(
                                code = "invalid_window",
                                message = "days must be an integer in ${AnalyticsService.MIN_DAYS}..${AnalyticsService.MAX_DAYS}",
                            ),
                        )
                        return@withPermission
                    }
                }
                val days = raw?.toIntOrNull() ?: AnalyticsService.DEFAULT_DAYS
                val summary = analytics.summary(
                    days = days,
                    nowEpochSec = System.currentTimeMillis() / 1000,
                )
                call.respond(HttpStatusCode.OK, summary)
            }
        }
    }
}
