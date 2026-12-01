/**
 * Pinned fixture: copy of Rbac.kt BY_ROLE, re-pinned at the P9-4 security-center
 * commit (previous pins: P9-3 analytics, P8-7 support-inbox, P8-6 safety-queue,
 * P8-2 reports-queue, P6-1 verification-center, P1-3 commit 9db13be, CI run
 * 45286635288). The parity test compares PERMISSIONS_BY_ROLE against THIS
 * table - if backend Rbac.kt changes, the drift test fails and both sides
 * must be updated together.
 * P9-4 re-pin: 23 -> 25 perms (SECURITY_READ/SECURITY_WRITE to ADMIN_SUPER via
 * the full set and ADMIN_OPS; support/verifier/finance/readonly stay without
 * them per Rbac.kt - the security center pairs with SESSIONS_ADMIN/USERS_BAN
 * and read-only does NOT observe queues, the REPORTS/SAFETY/SUPPORT precedent).
 */
import type { Role } from '../../api/types';

export const RBAC_FIXTURE: Record<Role, string[]> = {
  RIDER: [],
  DRIVER: [],
  ADMIN_SUPER: [
    'USERS_READ', 'USERS_WRITE', 'USERS_BAN', 'USERS_RESET_PASSWORD',
    'SESSIONS_ADMIN', 'AUDIT_READ', 'CONFIG_READ', 'CONFIG_WRITE',
    'MESH_READ', 'MESH_ADMIN', 'MONEY_READ', 'MONEY_WRITE', 'TRIPS_READ', 'TRIPS_WRITE',
    'VERIFICATION_READ', 'VERIFICATION_WRITE', 'REPORTS_READ', 'REPORTS_WRITE',
    'SAFETY_READ', 'SAFETY_WRITE', 'SUPPORT_READ', 'SUPPORT_WRITE', 'ANALYTICS_READ',
    'SECURITY_READ', 'SECURITY_WRITE',
  ],
  ADMIN_OPS: [
    'USERS_READ', 'USERS_WRITE', 'USERS_BAN', 'USERS_RESET_PASSWORD',
    'SESSIONS_ADMIN', 'AUDIT_READ', 'CONFIG_READ', 'CONFIG_WRITE',
    'MESH_READ', 'MESH_ADMIN', 'MONEY_READ', 'TRIPS_READ', 'TRIPS_WRITE',
    'VERIFICATION_READ', 'VERIFICATION_WRITE', 'REPORTS_READ', 'REPORTS_WRITE',
    'SAFETY_READ', 'SAFETY_WRITE', 'SUPPORT_READ', 'SUPPORT_WRITE', 'ANALYTICS_READ',
    'SECURITY_READ', 'SECURITY_WRITE',
  ],
  ADMIN_SUPPORT: [
    'USERS_READ', 'USERS_RESET_PASSWORD', 'SESSIONS_ADMIN', 'AUDIT_READ', 'CONFIG_READ',
    'TRIPS_READ', 'VERIFICATION_READ', 'REPORTS_READ', 'REPORTS_WRITE',
    'SAFETY_READ', 'SAFETY_WRITE', 'SUPPORT_READ', 'SUPPORT_WRITE',
  ],
  ADMIN_FINANCE: ['USERS_READ', 'AUDIT_READ', 'CONFIG_READ', 'MONEY_READ', 'MONEY_WRITE', 'TRIPS_READ', 'VERIFICATION_READ', 'ANALYTICS_READ'],
  ADMIN_VERIFIER: ['USERS_READ', 'AUDIT_READ', 'CONFIG_READ', 'TRIPS_READ', 'VERIFICATION_READ', 'VERIFICATION_WRITE'],
  ADMIN_READONLY: ['USERS_READ', 'AUDIT_READ', 'CONFIG_READ', 'MESH_READ', 'MONEY_READ', 'TRIPS_READ', 'VERIFICATION_READ', 'ANALYTICS_READ'],
};
