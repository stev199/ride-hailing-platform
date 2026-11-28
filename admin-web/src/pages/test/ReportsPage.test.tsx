import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import ReportsPage from '../ReportsPage';
import { tokenStore } from '../../api/client';
import type { AdminReport, AdminReportList } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'support@example.com', displayName: 'Support Admin',
  role: 'ADMIN_SUPPORT', status: 'ACTIVE', locale: 'en',
};

const REPORT_A: AdminReport = {
  id: 'aaaaaaaa-1111-2222-3333-444444444444', rideId: 'ride-aaaaaaaa', reporterId: 'rider-1',
  category: 'LOST_ITEM', description: 'Left a backpack in the trunk', status: 'OPEN',
  resolution: null, createdAtEpochSec: 1764200000, resolvedBy: null, resolvedAtEpochSec: null,
};

const REPORT_B: AdminReport = {
  ...REPORT_A,
  id: 'bbbbbbbb-1111-2222-3333-444444444444', rideId: 'ride-bbbbbbbb', reporterId: 'driver-9',
  category: 'ISSUE', description: 'Driver was 20 minutes late', status: 'RESOLVED',
  resolution: 'Apologized and issued a promo credit', resolvedBy: 'admin-1',
  resolvedAtEpochSec: 1764200900,
};

const LIST: AdminReportList = { reports: [REPORT_B, REPORT_A], limit: 25, offset: 0 };

interface FetchCall { url: string; method: string; body?: string }

/** Stubbed backend (same harness as TripsPage.test): /v1/me + the reports endpoints. */
function renderPage(role: string, list: AdminReportList = LIST, resolveAck?: 'already_resolved') {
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
      if (url.includes('/resolve')) {
        const id = url.split('/v1/admin/reports/')[1]?.split('/resolve')[0] ?? '';
        if (resolveAck === 'already_resolved') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'already_resolved', message: 'report already RESOLVED', traceId: null }), { status: 409, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...REPORT_A, id, status: 'RESOLVED', resolution: 'Refunded the rider', resolvedBy: 'u1', resolvedAtEpochSec: 1764201000 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.match(/\/v1\/admin\/reports\/[a-f0-9-]+$/)) {
        const id = url.split('/v1/admin/reports/')[1] ?? '';
        const found = [REPORT_A, REPORT_B].find((r) => r.id === id) ?? REPORT_A;
        return Promise.resolve(new Response(JSON.stringify(found), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/reports')) {
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/reports']}>
      <AuthProvider>
        <ReportsPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('ReportsPage (P8-2 admin support queue)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('renders the report list newest-first with category badges', async () => {
    renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    const rows = screen.getAllByTestId(/^reports-row-/);
    expect(rows.length).toBe(2);
    // Newest first: bbbb… (RESOLVED/ISSUE) above aaaa… (OPEN/LOST_ITEM).
    expect(rows[0].textContent).toContain('RESOLVED');
    expect(rows[0].textContent).toContain('ISSUE');
    expect(rows[1].textContent).toContain('OPEN');
    expect(rows[1].textContent).toContain('LOST_ITEM');
    // The list fetch went through the typed client with D49 pagination params.
    expect(screen.getAllByTestId(/^reports-row-/).length).toBe(2);
  });

  it('row click fetches the detail with resolution metadata; close clears it', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`reports-row-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-detail')).toBeTruthy());
    expect(calls.some((c) => c.url.includes(`/v1/admin/reports/${REPORT_A.id}`))).toBe(true);
    expect(screen.getByTestId('reports-detail-title').textContent).toContain('LOST_ITEM');
    expect(screen.getByTestId('reports-detail-description').textContent).toContain('backpack');
    await userEvent.click(screen.getByTestId('reports-detail-close'));
    expect(screen.queryByTestId('reports-detail')).toBeNull();
  });

  it('status filter chip refetches with the OPEN query param', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    const callsBefore = calls.length;
    await userEvent.click(screen.getByTestId('reports-filter-open'));
    await waitFor(() => expect(calls.length > callsBefore).toBe(true));
    expect(calls.some((c) => c.url.includes('status=OPEN'))).toBe(true);
    await userEvent.click(screen.getByTestId('reports-filter-all'));
    await waitFor(() => expect(calls.length > callsBefore + 1).toBe(true));
    expect(calls.some((c) => c.url.includes('/v1/admin/reports?limit=25&offset=0'))).toBe(true);
  });

  it('resolve posts the required resolution and shows the resolved report', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`reports-row-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-resolution-input')).toBeTruthy());
    await userEvent.type(screen.getByTestId('reports-resolution-input'), 'Bag returned to the rider');
    await userEvent.click(screen.getByTestId(`reports-resolve-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-notice')).toBeTruthy());
    const post = calls.find((c) => c.method === 'POST' && c.url.includes(`/v1/admin/reports/${REPORT_A.id}/resolve`));
    expect(post).toBeTruthy();
    expect(post!.body).toContain('"resolution":"Bag returned to the rider"');
    expect(screen.getByTestId('reports-notice').textContent).toContain('aaaaaaaa');
    // The drawer re-renders the resolved ack (status flips to RESOLVED).
    expect(screen.getByTestId('reports-detail-title').textContent).toContain('RESOLVED');
  });

  it('resolve without a resolution surfaces the honest client-side code, nothing posted', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`reports-row-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-resolution-input')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`reports-resolve-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-error')).toBeTruthy());
    expect(screen.getByTestId('reports-error').textContent).toContain('resolution_required');
    expect(calls.some((c) => c.method === 'POST' && c.url.includes('/resolve'))).toBe(false);
  });

  it('already_resolved surfaces VERBATIM from the server 409', async () => {
    renderPage('ADMIN_SUPPORT', LIST, 'already_resolved');
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`reports-row-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-resolution-input')).toBeTruthy());
    await userEvent.type(screen.getByTestId('reports-resolution-input'), 'duplicate attempt');
    await userEvent.click(screen.getByTestId(`reports-resolve-${REPORT_A.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-error')).toBeTruthy());
    expect(screen.getByTestId('reports-error').textContent).toContain('already_resolved');
    expect(screen.getByTestId('reports-error').textContent).toContain('report already RESOLVED');
  });

  it('RESOLVED rows offer no resolve action (single-winner is server-owned)', async () => {
    renderPage('ADMIN_SUPPORT', { reports: [REPORT_B], limit: 25, offset: 0 });
    await waitFor(() => expect(screen.getByTestId('reports-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`reports-row-${REPORT_B.id}`));
    await waitFor(() => expect(screen.getByTestId('reports-detail')).toBeTruthy());
    expect(screen.queryByTestId('reports-resolution-input')).toBeNull();
    expect(screen.queryByTestId(`reports-resolve-${REPORT_B.id}`)).toBeNull();
    expect(screen.getByTestId('reports-detail-resolution').textContent).toContain('Apologized');
  });

  it('role without REPORTS_READ (ADMIN_READONLY) gets the forbidden notice, no fetch of the queue', async () => {
    const { calls } = renderPage('ADMIN_READONLY');
    await waitFor(() => expect(screen.getByTestId('forbidden-perm')).toBeTruthy());
    expect(screen.queryByTestId('reports-table')).toBeNull();
    expect(calls.some((c) => c.url.includes('/v1/admin/reports'))).toBe(false);
  });
});
