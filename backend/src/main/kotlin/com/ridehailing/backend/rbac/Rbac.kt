package com.ridehailing.backend.rbac

import com.ridehailing.backend.auth.Role

/**
 * Server-side RBAC (Part B hard constraint 6: "Admin: same REST API, server-side
 * RBAC"; spec Admin section roles: Super Admin, Operations, Support, Finance,
 * Verifier, Read-only, custom roles).
 *
 * One permission per admin capability; roles map to permission SETS (the seam for
 * custom roles later - a custom role is just another set). Enforcement lives in
 * AdminRoutes.withPermission: a valid token of the wrong role is 403 forbidden,
 * a missing/invalid token is 401 unauthorized (never merged - B-04).
 *
 * Driver blindness precursor (spec: "Driver tokens cannot query mesh tables
 * (RBAC tests)"): RIDER/DRIVER hold an EMPTY permission set - every admin route
 * (/v1/admin/...) is 403 for them by construction.
 *
 * P8-2 RBAC choice (documented per the D-decision style): the report workflow is
 * a SUPPORT-CENTER feature (spec A-16), so REPORTS_READ/REPORTS_WRITE go to
 * ADMIN_SUPPORT (the spec's Support role), ADMIN_OPS (operational management,
 * same role that holds TRIPS_WRITE) and ADMIN_SUPER (all). Finance/Verifier/
 * Read-only do NOT see the queue - they are not support-center roles. NOTE for
 * the admin-web half: admin-web/src/rbac rbac-fixture pins this matrix (16->18
 * perms) and must be re-pinned together with the ReportsPage work.
 *
 * P8-6 RBAC choice (same decision style): SAFETY is an OPS+SUPPORT surface (spec
 * admin §safety: incidents need BOTH operational triage AND support follow-up),
 * so SAFETY_READ/SAFETY_WRITE go to ADMIN_OPS, ADMIN_SUPPORT and ADMIN_SUPER.
 * Finance/Verifier/Read-only do NOT see the safety queue. rbac-fixture pins the
 * matrix (18->20 perms) and must be re-pinned with the admin SafetyPage work.
 *
 * P8-7 RBAC choice (same decision style): the support inbox IS the SUPPORT
 * center's home surface (spec A-16), and LOST_ITEM/operational tickets need ops
 * triage too, so SUPPORT_READ/SUPPORT_WRITE go to ADMIN_SUPPORT, ADMIN_OPS and
 * ADMIN_SUPER. Finance/Verifier/Read-only do NOT see the inbox. rbac-fixture
 * pins the matrix (20->22 perms) and must be re-pinned with the admin
 * SupportPage work.
 *
 * P9-3 RBAC choice (same decision style): analytics is a platform-health
 * surface (spec admin §analytics) - revenue belongs to FINANCE, trip rates to
 * OPS, and READ-ONLY observes everything - so ANALYTICS_READ goes to
 * ADMIN_SUPER, ADMIN_OPS, ADMIN_FINANCE and ADMIN_READONLY. SUPPORT (the
 * ticket queue is not a metrics surface) and VERIFIER (documents only) do NOT
 * see it. rbac-fixture pins the matrix (22->23 perms) and must be re-pinned
 * with the admin AnalyticsPage work.
 *
 * P9-4 RBAC choice (same decision style): the security center is a
 * PLATFORM-SECURITY surface (spec admin §security: fraud signals, login
 * anomalies, GDPR fulfillment) - it pairs with SESSIONS_ADMIN/USERS_BAN
 * (both already OPS) and its delete fulfillment is a DESTRUCTIVE user-status
 * change, so SECURITY_READ/SECURITY_WRITE go to ADMIN_SUPER and ADMIN_OPS
 * ONLY. SUPPORT is a queue surface but not the fraud/anomaly one (its queues
 * are REPORTS/SAFETY/SUPPORT); VERIFIER reviews documents, it does not run
 * the privacy queue; FINANCE/READ-ONLY see none of it (read-only does NOT
 * observe queues - the REPORTS/SAFETY/SUPPORT precedent). rbac-fixture pins
 * the matrix (23->25 perms) and must be re-pinned with the admin
 * SecurityPage work.
 */
enum class Perm {
    /** List/search/view any user. */
    USERS_READ,
    /** Create users, edit profile fields, assign roles. */
    USERS_WRITE,
    /** Ban/unban/suspend (destructive user status changes). */
    USERS_BAN,
    /** Reset a user's password. */
    USERS_RESET_PASSWORD,
    /** List live sessions of any user; force logout. */
    SESSIONS_ADMIN,
    /** Read the hash-chained audit/event log. */
    AUDIT_READ,
    /** Read runtime configuration (config center later, P1-5). */
    CONFIG_READ,
    /** Change runtime configuration. */
    CONFIG_WRITE,
    /** Read mesh admin tables (origin, hops, gateway, path). */
    MESH_READ,
    /** Mesh admin actions (revocation, force-offline). */
    MESH_ADMIN,
    /** Read money/ledger tables. */
    MONEY_READ,
    /** Manual credit/debit and payout approvals. */
    MONEY_WRITE,
    /** Read trips (admin list + detail + ride timeline). */
    TRIPS_READ,
    /** P7-5a: platform trip actions (admin cancel of any non-terminal ride). */
    TRIPS_WRITE,
    /** Read the driver verification queue/submissions. */
    VERIFICATION_READ,
    /** Approve/reject verification submissions. */
    VERIFICATION_WRITE,
    /** P8-2: read the ride-report support queue (LOST_ITEM/ISSUE/OTHER reports). */
    REPORTS_READ,
    /** P8-2: resolve a ride report (lost-and-found/issue closure, audited). */
    REPORTS_WRITE,
    /** P8-6: read the safety-incident queue (SOS + check-in alerts). */
    SAFETY_READ,
    /** P8-6: acknowledge/resolve a safety incident (audited). */
    SAFETY_WRITE,
    /** P8-7: read the support inbox (tickets + threads + SLA timers). */
    SUPPORT_READ,
    /** P8-7: reply to/resolve a support ticket (audited). */
    SUPPORT_WRITE,
    /** P9-3: read the admin analytics summary (rides/revenue/rates/utilization). */
    ANALYTICS_READ,
    /** P9-4: read the security center (login anomalies, fraud signals, privacy queue). */
    SECURITY_READ,
    /** P9-4: resolve/fulfill security events (incl. GDPR delete fulfillment, audited). */
    SECURITY_WRITE,
}

object Rbac {

    private val READ_ONLY = setOf(
        Perm.USERS_READ, Perm.AUDIT_READ, Perm.CONFIG_READ, Perm.MESH_READ, Perm.MONEY_READ,
        Perm.TRIPS_READ, Perm.VERIFICATION_READ, Perm.ANALYTICS_READ,
    )

    private val BY_ROLE: Map<Role, Set<Perm>> = mapOf(
        // Riders/drivers: no admin permissions at all (driver blindness, spec).
        Role.RIDER to emptySet(),
        Role.DRIVER to emptySet(),
        Role.ADMIN_SUPER to Perm.entries.toSet(),
        Role.ADMIN_OPS to setOf(
            Perm.USERS_READ, Perm.USERS_WRITE, Perm.USERS_BAN, Perm.USERS_RESET_PASSWORD,
            Perm.SESSIONS_ADMIN, Perm.AUDIT_READ, Perm.CONFIG_READ, Perm.CONFIG_WRITE,
            Perm.MESH_READ, Perm.MESH_ADMIN, Perm.MONEY_READ, Perm.TRIPS_READ, Perm.TRIPS_WRITE,
            Perm.VERIFICATION_READ, Perm.VERIFICATION_WRITE, Perm.REPORTS_READ, Perm.REPORTS_WRITE,
            Perm.SAFETY_READ, Perm.SAFETY_WRITE, Perm.SUPPORT_READ, Perm.SUPPORT_WRITE,
            Perm.ANALYTICS_READ, Perm.SECURITY_READ, Perm.SECURITY_WRITE,
        ),
        Role.ADMIN_SUPPORT to setOf(
            Perm.USERS_READ, Perm.USERS_RESET_PASSWORD, Perm.SESSIONS_ADMIN, Perm.AUDIT_READ, Perm.CONFIG_READ,
            Perm.TRIPS_READ, Perm.VERIFICATION_READ, Perm.REPORTS_READ, Perm.REPORTS_WRITE,
            Perm.SAFETY_READ, Perm.SAFETY_WRITE, Perm.SUPPORT_READ, Perm.SUPPORT_WRITE,
        ),
        Role.ADMIN_FINANCE to setOf(
            Perm.USERS_READ, Perm.AUDIT_READ, Perm.CONFIG_READ, Perm.MONEY_READ, Perm.MONEY_WRITE,
            Perm.TRIPS_READ, Perm.VERIFICATION_READ, Perm.ANALYTICS_READ,
        ),
        Role.ADMIN_VERIFIER to setOf(
            Perm.USERS_READ, Perm.AUDIT_READ, Perm.CONFIG_READ, Perm.TRIPS_READ,
            Perm.VERIFICATION_READ, Perm.VERIFICATION_WRITE,
        ),
        Role.ADMIN_READONLY to READ_ONLY,
    )

    /** Permissions granted to [role] (never null; unknown/empty safe). */
    fun permissions(role: Role): Set<Perm> = BY_ROLE[role] ?: emptySet()

    fun can(role: Role, perm: Perm): Boolean = permissions(role).contains(perm)
}
