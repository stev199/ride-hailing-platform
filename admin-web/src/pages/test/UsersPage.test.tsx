import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import UsersPage from '../UsersPage';
import { tokenStore } from '../../api/client';
import type { AdminUserList } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'admin-1', phone: null, email: 'super@example.com', displayName: 'Super Admin',
  role: 'ADMIN_SUPER', status: 'ACTIVE', locale: 'en',
};

const RIDER: Record<string, unknown> = {
  id: 'rider-aaaaaaaa-1111-2222-3333-444444444444', phone: '33620000001', email: null,
  displayName: 'Ban Target', role: 'RIDER', status: 'ACTIVE', locale: 'en', createdAtEpochSec: 1764200000,
};

const ALREADY_BANNED: Record<string, unknown> = {
  ...RIDER,
  id: 'rider-bbbbbbbb-2222-3333-4444-555555555555', phone: '33620000002', displayName: 'Temp Banned',
  status: 'BANNED_TEMP', bannedReason: 'Chargeback investigation', bannedUntilEpochSec: 1764286400,
};

const LIST: AdminUserList = {
  users: [ALREADY_BANNED, RIDER] as unknown as AdminUserList['users'],
  limit: 20, offset: 0,
};

interface FetchCall { url: string; method: string; body?: string }

type PatchMode = 'ban_reason_required' | 'ok' | null;

/** Stubbed backend (SafetyPage.test harness): /v1/me + the users endpoints. */
function renderPage(list: AdminUserList = LIST, patchMode: PatchMode = 'ok') {
  const calls: FetchCall[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn().mockImplementation((url: string, init?: { method?: string; body?: string }) => {
      const method = init?.method ?? 'GET';
      calls.push({ url, method, body: init?.body });
      if (url.includes('/v1/auth/refresh')) {
        return Promise.resolve(
          new Response(
            JSON.stringify({ tokens: { accessToken: 'at', refreshToken: 'rt', accessExpiresAtEpochSec: 1 } }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url.includes('/v1/me')) {
        return Promise.resolve(new Response(JSON.stringify(ADMIN), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (method === 'PATCH' && url.includes('/v1/admin/users/')) {
        if (patchMode === 'ban_reason_required') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'ban_reason_required', message: 'Validation failed: banReason', traceId: null }), { status: 400, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...RIDER, status: 'BANNED_TEMP', bannedReason: 'Chargeback investigation', bannedUntilEpochSec: 1764286400 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/users')) {
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/users']}>
      <AuthProvider>
        <UsersPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('UsersPage (P9-2 ban moderation)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('shows the ban reason + end of window on banned rows', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('users-table')).toBeTruthy());
    // The reason + until render inside one ban-detail div - assert on its textContent.
    const detail = screen.getByTestId('user-ban-detail-rider-bbbbbbbb-2222-3333-4444-555555555555');
    expect(detail.textContent).toContain('Chargeback investigation');
    expect(detail.textContent).toContain('banned until');
  });

  it('ban flow: client gate refuses an empty reason before the wire', async () => {
    const { calls } = renderPage();
    await waitFor(() => expect(screen.getByTestId('users-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId('user-ban-rider-aaaaaaaa-1111-2222-3333-444444444444'));
    // The preset status is BANNED_TEMP; submit WITHOUT a reason -> client gate, no PATCH.
    await userEvent.click(screen.getByTestId('user-action-submit'));
    await waitFor(() => expect(screen.getByTestId('user-action-error').textContent).toContain('ban_reason_required'));
    expect(calls.filter((c) => c.method === 'PATCH').length).toBe(0);
  });

  it('ban flow: reason + duration ride the PATCH; the server error surfaces verbatim', async () => {
    const { calls } = renderPage(LIST, 'ban_reason_required');
    await waitFor(() => expect(screen.getByTestId('users-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId('user-ban-rider-aaaaaaaa-1111-2222-3333-444444444444'));
    await userEvent.type(screen.getByTestId('ua-ban-reason'), 'Chargeback investigation');
    await userEvent.type(screen.getByTestId('ua-ban-duration'), '60');
    await userEvent.click(screen.getByTestId('user-action-submit'));
    await waitFor(() => expect(screen.getByTestId('user-action-error').textContent).toContain('ban_reason_required'));
    const patch = calls.find((c) => c.method === 'PATCH');
    expect(patch).toBeTruthy();
    const body = JSON.parse(patch!.body!);
    expect(body.status).toBe('BANNED_TEMP');
    expect(body.banReason).toBe('Chargeback investigation');
    expect(body.banDurationMinutes).toBe(60);
  });

  it('lift flow: an ACTIVE status PATCH sends no ban fields and the gate stays quiet', async () => {
    const { calls } = renderPage();
    await waitFor(() => expect(screen.getByTestId('users-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId('user-edit-rider-bbbbbbbb-2222-3333-4444-555555555555'));
    await userEvent.selectOptions(screen.getByTestId('ua-status'), 'ACTIVE');
    await userEvent.click(screen.getByTestId('user-action-submit'));
    await waitFor(() => expect(screen.getByTestId('user-action-notice')?.textContent).toContain('updated'));
    const patch = calls.find((c) => c.method === 'PATCH');
    const body = JSON.parse(patch!.body!);
    expect(body.status).toBe('ACTIVE');
    expect(body.banReason).toBe(null);
    expect(body.banDurationMinutes).toBe(null);
  });

  it('BANNED_PERM hides the duration field (forever has no window)', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('users-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId('user-ban-rider-aaaaaaaa-1111-2222-3333-444444444444'));
    await userEvent.selectOptions(screen.getByTestId('ua-status'), 'BANNED_PERM');
    expect(screen.queryByTestId('ua-ban-duration')).toBeNull();
    expect(screen.getByTestId('ua-ban-reason')).toBeTruthy();
  });
});
