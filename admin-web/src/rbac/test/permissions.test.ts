import { describe, expect, it } from 'vitest';
import { ALL_PERMS, PERMISSIONS_BY_ROLE, can, permissionsOf, Perm } from '../permissions';
import { RBAC_FIXTURE } from './rbac-fixture';
import type { Role } from '../../api/types';

const ROLES: Role[] = [
  'RIDER', 'DRIVER', 'ADMIN_SUPER', 'ADMIN_OPS',
  'ADMIN_SUPPORT', 'ADMIN_FINANCE', 'ADMIN_VERIFIER', 'ADMIN_READONLY',
];

describe('RBAC client mirror parity (Rbac.kt)', () => {
  it('covers exactly the 8 roles x 25 perms of the backend matrix (P9-4 added SECURITY_READ/WRITE)', () => {
    expect(Object.keys(PERMISSIONS_BY_ROLE).sort()).toEqual([...ROLES].sort());
    expect(ALL_PERMS).toHaveLength(25);
  });

  it('matches the pinned Rbac.kt fixture byte-for-byte (drift test)', () => {
    for (const role of ROLES) {
      expect(
        permissionsOf(role).map(String).sort(),
        `role ${role} drifted from Rbac.kt`,
      ).toEqual([...RBAC_FIXTURE[role]].sort());
    }
  });

  it('RIDER/DRIVER hold the empty set (driver blindness precursor)', () => {
    expect(permissionsOf('RIDER')).toEqual([]);
    expect(permissionsOf('DRIVER')).toEqual([]);
    expect(can('DRIVER', Perm.USERS_READ)).toBe(false);
  });

  it('ADMIN_SUPER holds every permission', () => {
    expect(permissionsOf('ADMIN_SUPER')).toEqual(ALL_PERMS);
  });

  it('unknown role is safe-empty (never crashes the UI)', () => {
    expect(permissionsOf('NONEXISTENT' as Role)).toEqual([]);
  });

  it('safety is an ops+support surface (P8-6, spec admin §safety)', () => {
    for (const role of ['ADMIN_SUPER', 'ADMIN_OPS', 'ADMIN_SUPPORT'] as Role[]) {
      expect(can(role, Perm.SAFETY_READ), `${role} reads the safety queue`).toBe(true);
      expect(can(role, Perm.SAFETY_WRITE), `${role} acts on the safety queue`).toBe(true);
    }
    for (const role of ['ADMIN_FINANCE', 'ADMIN_VERIFIER', 'ADMIN_READONLY'] as Role[]) {
      expect(can(role, Perm.SAFETY_READ), `${role} is blind to the safety queue`).toBe(false);
      expect(can(role, Perm.SAFETY_WRITE), `${role} is blind to the safety queue`).toBe(false);
    }
  });

  it('support is an ops+support surface (P8-7, spec A-16 support center)', () => {
    for (const role of ['ADMIN_SUPER', 'ADMIN_OPS', 'ADMIN_SUPPORT'] as Role[]) {
      expect(can(role, Perm.SUPPORT_READ), `${role} reads the support inbox`).toBe(true);
      expect(can(role, Perm.SUPPORT_WRITE), `${role} acts on the support inbox`).toBe(true);
    }
    for (const role of ['ADMIN_FINANCE', 'ADMIN_VERIFIER', 'ADMIN_READONLY'] as Role[]) {
      expect(can(role, Perm.SUPPORT_READ), `${role} is blind to the support inbox`).toBe(false);
      expect(can(role, Perm.SUPPORT_WRITE), `${role} is blind to the support inbox`).toBe(false);
    }
  });

  it('analytics is a super+ops+finance+readonly surface (P9-3, spec admin §analytics)', () => {
    for (const role of ['ADMIN_SUPER', 'ADMIN_OPS', 'ADMIN_FINANCE', 'ADMIN_READONLY'] as Role[]) {
      expect(can(role, Perm.ANALYTICS_READ), `${role} reads the analytics summary`).toBe(true);
    }
    for (const role of ['ADMIN_SUPPORT', 'ADMIN_VERIFIER'] as Role[]) {
      expect(can(role, Perm.ANALYTICS_READ), `${role} is blind to the analytics summary`).toBe(false);
    }
  });

  it('security is a super+ops-only surface (P9-4, spec admin §security)', () => {
    for (const role of ['ADMIN_SUPER', 'ADMIN_OPS'] as Role[]) {
      expect(can(role, Perm.SECURITY_READ), `${role} reads the security center`).toBe(true);
      expect(can(role, Perm.SECURITY_WRITE), `${role} acts on the security queue`).toBe(true);
    }
    for (const role of ['ADMIN_SUPPORT', 'ADMIN_FINANCE', 'ADMIN_VERIFIER', 'ADMIN_READONLY'] as Role[]) {
      expect(can(role, Perm.SECURITY_READ), `${role} is blind to the security center`).toBe(false);
      expect(can(role, Perm.SECURITY_WRITE), `${role} is blind to the security center`).toBe(false);
    }
  });
});
