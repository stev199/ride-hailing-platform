/**
 * Client-side mirror of backend/src/main/kotlin/com/ridehailing/backend/rbac/Rbac.kt
 * (P1-3 matrix). This is UX ONLY: it hides/disables nav and actions the server would
 * 403 anyway - the backend (AdminRoutes.withPermission) is the single authority.
 *
 * PARITY RULE: any change here must be mirrored in Rbac.kt in the same task, and the
 * fixture in rbac/test/rbac-fixture.ts re-pinned (test fails loudly on drift by design).
 */
import type { Role } from '../api/types';

export enum Perm {
  USERS_READ = 'USERS_READ',
  USERS_WRITE = 'USERS_WRITE',
  USERS_BAN = 'USERS_BAN',
  USERS_RESET_PASSWORD = 'USERS_RESET_PASSWORD',
  SESSIONS_ADMIN = 'SESSIONS_ADMIN',
  AUDIT_READ = 'AUDIT_READ',
  CONFIG_READ = 'CONFIG_READ',
  CONFIG_WRITE = 'CONFIG_WRITE',
  MESH_READ = 'MESH_READ',
  MESH_ADMIN = 'MESH_ADMIN',
  MONEY_READ = 'MONEY_READ',
  MONEY_WRITE = 'MONEY_WRITE',
  TRIPS_READ = 'TRIPS_READ',
  /** P7-5a: platform trip actions (admin cancel) - mirror of Rbac.kt TRIPS_WRITE. */
  TRIPS_WRITE = 'TRIPS_WRITE',
  VERIFICATION_READ = 'VERIFICATION_READ',
  VERIFICATION_WRITE = 'VERIFICATION_WRITE',
  /** P8-2: ride-report support queue reads - mirror of Rbac.kt REPORTS_READ. */
  REPORTS_READ = 'REPORTS_READ',
  /** P8-2: resolve a ride report (audited) - mirror of Rbac.kt REPORTS_WRITE. */
  REPORTS_WRITE = 'REPORTS_WRITE',
  /** P8-6: read the safety-incident queue (SOS + check-in alerts) - mirror of Rbac.kt SAFETY_READ. */
  SAFETY_READ = 'SAFETY_READ',
  /** P8-6: acknowledge/resolve a safety incident (audited) - mirror of Rbac.kt SAFETY_WRITE. */
  SAFETY_WRITE = 'SAFETY_WRITE',
  /** P8-7: read the support inbox (tickets + threads + SLA timers) - mirror of Rbac.kt SUPPORT_READ. */
  SUPPORT_READ = 'SUPPORT_READ',
  /** P8-7: reply to/resolve a support ticket (audited) - mirror of Rbac.kt SUPPORT_WRITE. */
  SUPPORT_WRITE = 'SUPPORT_WRITE',
  /** P9-3: read the admin analytics summary - mirror of Rbac.kt ANALYTICS_READ. */
  ANALYTICS_READ = 'ANALYTICS_READ',
  /** P9-4: read the security center (anomalies, fraud signals, privacy queue) - mirror of Rbac.kt SECURITY_READ. */
  SECURITY_READ = 'SECURITY_READ',
  /** P9-4: resolve/fulfill security events (incl. GDPR delete fulfillment) - mirror of Rbac.kt SECURITY_WRITE. */
  SECURITY_WRITE = 'SECURITY_WRITE',
}

export const ALL_PERMS: Perm[] = [
  Perm.USERS_READ,
  Perm.USERS_WRITE,
  Perm.USERS_BAN,
  Perm.USERS_RESET_PASSWORD,
  Perm.SESSIONS_ADMIN,
  Perm.AUDIT_READ,
  Perm.CONFIG_READ,
  Perm.CONFIG_WRITE,
  Perm.MESH_READ,
  Perm.MESH_ADMIN,
  Perm.MONEY_READ,
  Perm.MONEY_WRITE,
  Perm.TRIPS_READ,
  Perm.TRIPS_WRITE,
  Perm.VERIFICATION_READ,
  Perm.VERIFICATION_WRITE,
  Perm.REPORTS_READ,
  Perm.REPORTS_WRITE,
  Perm.SAFETY_READ,
  Perm.SAFETY_WRITE,
  Perm.SUPPORT_READ,
  Perm.SUPPORT_WRITE,
  Perm.ANALYTICS_READ,
  Perm.SECURITY_READ,
  Perm.SECURITY_WRITE,
];

const READ_ONLY: Perm[] = [
  Perm.USERS_READ,
  Perm.AUDIT_READ,
  Perm.CONFIG_READ,
  Perm.MESH_READ,
  Perm.MONEY_READ,
  Perm.TRIPS_READ,
  Perm.VERIFICATION_READ,
  Perm.ANALYTICS_READ,
];

/** Byte-for-byte mirror of Rbac.kt BY_ROLE (see fixture test). */
export const PERMISSIONS_BY_ROLE: Record<Role, Perm[]> = {
  RIDER: [],
  DRIVER: [],
  ADMIN_SUPER: [...ALL_PERMS],
  ADMIN_OPS: [
    Perm.USERS_READ,
    Perm.USERS_WRITE,
    Perm.USERS_BAN,
    Perm.USERS_RESET_PASSWORD,
    Perm.SESSIONS_ADMIN,
    Perm.AUDIT_READ,
    Perm.CONFIG_READ,
    Perm.CONFIG_WRITE,
    Perm.MESH_READ,
    Perm.MESH_ADMIN,
    Perm.MONEY_READ,
    Perm.TRIPS_READ,
    Perm.TRIPS_WRITE,
    Perm.VERIFICATION_READ,
    Perm.VERIFICATION_WRITE,
    Perm.REPORTS_READ,
    Perm.REPORTS_WRITE,
    Perm.SAFETY_READ,
    Perm.SAFETY_WRITE,
    Perm.SUPPORT_READ,
    Perm.SUPPORT_WRITE,
    Perm.ANALYTICS_READ,
    Perm.SECURITY_READ,
    Perm.SECURITY_WRITE,
  ],
  ADMIN_SUPPORT: [
    Perm.USERS_READ,
    Perm.USERS_RESET_PASSWORD,
    Perm.SESSIONS_ADMIN,
    Perm.AUDIT_READ,
    Perm.CONFIG_READ,
    Perm.TRIPS_READ,
    Perm.VERIFICATION_READ,
    Perm.REPORTS_READ,
    Perm.REPORTS_WRITE,
    Perm.SAFETY_READ,
    Perm.SAFETY_WRITE,
    Perm.SUPPORT_READ,
    Perm.SUPPORT_WRITE,
  ],
  ADMIN_FINANCE: [
    Perm.USERS_READ,
    Perm.AUDIT_READ,
    Perm.CONFIG_READ,
    Perm.MONEY_READ,
    Perm.MONEY_WRITE,
    Perm.TRIPS_READ,
    Perm.VERIFICATION_READ,
    Perm.ANALYTICS_READ,
  ],
  ADMIN_VERIFIER: [
    Perm.USERS_READ,
    Perm.AUDIT_READ,
    Perm.CONFIG_READ,
    Perm.TRIPS_READ,
    Perm.VERIFICATION_READ,
    Perm.VERIFICATION_WRITE,
  ],
  ADMIN_READONLY: [...READ_ONLY],
};

export function permissionsOf(role: Role): Perm[] {
  return PERMISSIONS_BY_ROLE[role] ?? [];
}

export function can(role: Role, perm: Perm): boolean {
  return permissionsOf(role).includes(perm);
}
