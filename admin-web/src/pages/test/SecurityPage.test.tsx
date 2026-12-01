import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import SecurityPage from '../SecurityPage';
import { tokenStore } from '../../api/client';
import type { SecurityEvent, SecurityEventList } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'ops@example.com', displayName: 'Ops Admin',
  role: 'ADMIN_OPS', status: 'ACTIVE', locale: 'en',
};

const NEW_IP: SecurityEvent = {
  id: 'aaaaaaaa-1111-2222-3333-444444444444', type: 'NEW_IP', userId: 'rider-1',
  detail: '203.0.113.9', status: 'OPEN', resolution: null, resolvedAtEpochSec: null,
  createdAtEpochSec: 1764200000,
};

const SPIKE: SecurityEvent = {
  id: 'bbbbbbbb-2222-3333-4444-555555555555', type: 'FAILED_LOGIN_SPIKE', userId: null,
  detail: 'stuff-target@example.com x5 in 600s', status: 'OPEN', resolution: null,
  resolvedAtEpochSec: null, createdAtEpochSec: 1764200300,
};

const DELETE_REQUEST: SecurityEvent = {
  id: 'cccccccc-3333-4444-5555-666666666666', type: 'DATA_DELETE_REQUEST', userId: 'rider-2',
  detail: 'leaving the platform', status: 'OPEN', resolution: null, resolvedAtEpochSec: null,
  createdAtEpochSec: 1764200600,
};

const RESOLVED_RECHECK: SecurityEvent = {
  id: 'dddddddd-4444-5555-6666-777777777777', type: 'DOC_RECHECK', userId: 'driver-9',
  detail: 'license expiry follows up', status: 'RESOLVED', resolution: 're-reviewed and approved',
  resolvedAtEpochSec: 1764200900, createdAtEpochSec: 1764200100,
};

const LIST: SecurityEventList = { events: [DELETE_REQUEST, SPIKE, RESOLVED_RECHECK, NEW_IP], limit: 25, offset: 0 };

interface FetchCall { url: string; method: string; body?: string }

type FailMode = 'already_resolved' | 'not_a_delete_request' | 'user_not_found' | null;

/** Stubbed backend (same harness as SafetyPage.test): /v1/me + the security endpoints. */
function renderPage(role: string, list: SecurityEventList = LIST, fail?: FailMode) {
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
        return Promise.resolve(new Response(JSON.stringify({ ...ADMIN, role }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/fulfill-delete')) {
        if (fail === 'not_a_delete_request') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'not_a_delete_request', message: 'not a delete request', traceId: null }), { status: 409, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...DELETE_REQUEST, status: 'RESOLVED', resolution: 'account_deleted', resolvedAtEpochSec: 1764201200 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/doc-rechecks')) {
        if (fail === 'user_not_found') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'user_not_found', message: 'unknown user', traceId: null }), { status: 400, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...RESOLVED_RECHECK, status: 'OPEN', resolution: null, resolvedAtEpochSec: null, id: 'eeeeeeee-5555-6666-7777-888888888888', detail: 'docs pending' }), { status: 201, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/resolve')) {
        const id = url.split('/v1/admin/security/events/')[1]?.split('/resolve')[0] ?? '';
        if (fail === 'already_resolved') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'already_resolved', message: 'event already RESOLVED', traceId: null }), { status: 409, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...NEW_IP, id, status: 'RESOLVED', resolution: 'Investigated - known device', resolvedAtEpochSec: 1764201000 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.match(/\/v1\/admin\/security\/events\/[a-f0-9-]+$/)) {
        const id = url.split('/v1/admin/security/events/')[1] ?? '';
        const found = [NEW_IP, SPIKE, DELETE_REQUEST, RESOLVED_RECHECK].find((e) => e.id === id) ?? NEW_IP;
        return Promise.resolve(new Response(JSON.stringify(found), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/security/events')) {
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/security']}>
      <AuthProvider>
        <SecurityPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('SecurityPage (P9-4 admin security center)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('renders the event queue newest-first with type badges and a null-user spike row', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('security-table')).toBeTruthy());
    const rows = screen.getAllByTestId(/^security-row-/);
    expect(rows.length).toBe(4);
    // Server order (newest first): DELETE(0600), SPIKE(0300), RECHECK(0100), NEW_IP(0000).
    expect(rows[0].textContent).toContain('DATA_DELETE_REQUEST');
    expect(rows[1].textContent).toContain('FAILED_LOGIN_SPIKE');
    expect(rows[3].textContent).toContain('NEW_IP');
    // The spike's detail (the attempted identifier) renders verbatim; its null user is the honest em-dash.
    expect(rows[1].textContent).toContain('stuff-target@example.com');
  });

  it('row click fetches the detail with the PII detail surface (device label / IP / spike key)', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('security-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`security-row-${NEW_IP.id}`));
    await waitFor(() => expect(screen.getByTestId('security-detail')).toBeTruthy());
    expect(calls.some((c) => c.url.endsWith(`/v1/admin/security/events/${NEW_IP.id}`) && c.method === 'GET')).toBe(true);
    expect(screen.getByTestId('security-detail-detail').textContent).toContain('203.0.113.9');
    // OPEN rows expose the resolution textarea for writers.
    expect(screen.getByTestId('security-resolution-input')).toBeTruthy();
  });

  it('resolve requires a resolution client-side BEFORE the wire; 409 already_resolved renders verbatim', async () => {
    const { calls } = renderPage('ADMIN_OPS', LIST, 'already_resolved');
    await waitFor(() => expect(screen.getByTestId('security-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`security-row-${NEW_IP.id}`));
    await waitFor(() => expect(screen.getByTestId('security-detail')).toBeTruthy());
    // Empty resolution: refused client-side, NO POST.
    await userEvent.click(screen.getByTestId(`security-resolve-${NEW_IP.id}`));
    await waitFor(() => expect(screen.getByTestId('security-error').textContent).toContain('resolution_required'));
    const postsAfterEmpty = calls.filter((c) => c.method === 'POST' && c.url.includes('/resolve')).length;
    expect(postsAfterEmpty).toBe(0);
    // Server 409 verbatim.
    await userEvent.type(screen.getByTestId('security-resolution-input'), 'Investigated - known device');
    await userEvent.click(screen.getByTestId(`security-resolve-${NEW_IP.id}`));
    await waitFor(() => expect(screen.getByTestId('security-error').textContent).toContain('already_resolved'));
  });

  it('GDPR fulfill-delete is double-confirmed and the delete-request round-trips', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('security-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`security-row-${DELETE_REQUEST.id}`));
    await waitFor(() => expect(screen.getByTestId('security-fulfill-section')).toBeTruthy());
    // Armed first: the confirm button does not exist before the arm click.
    expect(screen.queryByTestId(`security-fulfill-confirm-${DELETE_REQUEST.id}`)).toBeNull();
    await userEvent.click(screen.getByTestId(`security-fulfill-arm-${DELETE_REQUEST.id}`));
    await userEvent.click(screen.getByTestId(`security-fulfill-confirm-${DELETE_REQUEST.id}`));
    await waitFor(() => expect(screen.getByTestId('security-notice').textContent).toContain('fulfilled'));
    const post = calls.find((c) => c.method === 'POST' && c.url.endsWith('/fulfill-delete'));
    expect(post).toBeTruthy();
    expect(screen.getByTestId('security-detail-resolution').textContent).toContain('account_deleted');
  });

  it('status + type filters refetch with the query params; pagination rides D49', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('security-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId('security-filter-open'));
    await waitFor(() => {
      const list = calls.filter((c) => c.method === 'GET' && c.url.includes('/v1/admin/security/events?'));
      expect(list.some((c) => c.url.includes('status=OPEN'))).toBe(true);
    });
    await userEvent.selectOptions(screen.getByTestId('security-type-select'), 'DATA_DELETE_REQUEST');
    await waitFor(() => {
      const list = calls.filter((c) => c.method === 'GET' && c.url.includes('/v1/admin/security/events?'));
      expect(list.some((c) => c.url.includes('type=DATA_DELETE_REQUEST'))).toBe(true);
    });
    // 4 rows < PAGE_SIZE 25: the D49 next guard disables forward paging (honest UI).
    const next = screen.getByTestId('security-next') as HTMLButtonElement;
    expect(next.disabled).toBe(true);
    expect(screen.getByTestId('security-offset').textContent).toBe('0');
  });

  it('doc-recheck form posts {userId, note}; 400 user_not_found renders verbatim', async () => {
    const { calls } = renderPage('ADMIN_OPS', LIST, 'user_not_found');
    await waitFor(() => expect(screen.getByTestId('security-table')).toBeTruthy());
    await userEvent.type(screen.getByTestId('security-recheck-user-input'), '00000000-0000-0000-0000-00000000dead');
    await userEvent.type(screen.getByTestId('security-recheck-note-input'), 'license expiry');
    await userEvent.click(screen.getByTestId('security-recheck-submit'));
    await waitFor(() => expect(screen.getByTestId('security-error').textContent).toContain('user_not_found'));
    const post = calls.find((c) => c.method === 'POST' && c.url.includes('/doc-rechecks'));
    expect(JSON.parse(post!.body!)).toEqual({ userId: '00000000-0000-0000-0000-00000000dead', note: 'license expiry' });
  });

  it('readonly is blind too (SECURITY_READ is NOT a read-only perm - the queue precedent)', async () => {
    renderPage('ADMIN_READONLY');
    await waitFor(() => expect(screen.getByTestId('forbidden-perm')).toBeTruthy());
    expect(screen.queryByTestId('security-table')).toBeNull();
    expect(screen.queryByTestId('security-recheck-form')).toBeNull();
  });

  it('support is blind (403-by-design): the page renders the forbidden banner and never fetches the queue', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('forbidden-perm')).toBeTruthy());
    expect(screen.queryByTestId('security-table')).toBeNull();
    expect(calls.filter((c) => c.url.includes('/v1/admin/security')).length).toBe(0);
  });
});
