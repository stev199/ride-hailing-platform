import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import AnalyticsPage from '../AnalyticsPage';
import { tokenStore } from '../../api/client';
import type { AnalyticsSummary } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'finance@example.com', displayName: 'Finance Admin',
  role: 'ADMIN_FINANCE', status: 'ACTIVE', locale: 'en',
};

const SUMMARY: AnalyticsSummary = {
  days: 7,
  generatedAtEpochSec: 1796090400,
  ridesDaily: [
    { day: '2026-11-30', rides: 4, completed: 3, cancelled: 1 },
    { day: '2026-12-01', rides: 2, completed: 2, cancelled: 0 },
  ],
  ridesWeekly: [{ week: '2026-W49', rides: 6 }],
  statusRates: [
    { status: 'COMPLETED', count: 5, rate: 0.833 },
    { status: 'CANCELLED_BY_RIDER', count: 1, rate: 0.167 },
  ],
  revenueByRefType: [
    { refType: 'ride.completed', creditedMinor: 4000, transactions: 2 },
    { refType: 'ride.cancelled', creditedMinor: 500, transactions: 1 },
  ],
  activeRiders: 3,
  activeDrivers: 2,
  ridesPerDriver: [
    { driverId: 'aaaaaaaa-1111-2222-3333-444444444444', rides: 4 },
    { driverId: 'bbbbbbbb-2222-3333-4444-555555555555', rides: 2 },
  ],
};

interface FetchCall { url: string; method: string }

/**
 * Stubbed backend (same harness as SafetyPage.test): /v1/me + the analytics
 * summary. `fail='invalid_window'` answers 400 invalid_window verbatim.
 */
function renderPage(role: string, summary: AnalyticsSummary = SUMMARY, fail?: 'invalid_window') {
  const calls: FetchCall[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn().mockImplementation((url: string, init?: { method?: string }) => {
      const method = init?.method ?? 'GET';
      calls.push({ url, method });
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
      if (url.includes('/v1/admin/analytics/summary')) {
        if (fail === 'invalid_window') {
          return Promise.resolve(
            new Response(JSON.stringify({ code: 'invalid_window', message: 'days must be an integer in 1..90', traceId: null }), { status: 400, headers: { 'Content-Type': 'application/json' } }),
          );
        }
        const days = Number(url.split('days=')[1] ?? '7');
        return Promise.resolve(new Response(JSON.stringify({ ...summary, days }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/analytics']}>
      <AuthProvider>
        <AnalyticsPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('AnalyticsPage (P9-3 admin analytics)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('renders the summary sections for ANALYTICS_READ roles (ops)', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('analytics-summary')).toBeTruthy());
    // The default window fetches days=7.
    expect((screen.getByTestId('analytics-days') as HTMLSelectElement).value).toBe('7');
    expect(screen.getByTestId('analytics-daily-bars').textContent).toContain('4');
    expect(screen.getByTestId('analytics-daily-table').textContent).toContain('2026-11-30');
    expect(screen.getByTestId('analytics-weekly-table').textContent).toContain('2026-W49');
    expect(screen.getByTestId('analytics-status-COMPLETED').textContent).toContain('83.3%');
    expect(screen.getByTestId('analytics-revenue-ride.completed').textContent).toContain('4,000');
    expect(screen.getByTestId('analytics-drivers-table').textContent).toContain('aaaaaaaa');
    expect(screen.getByTestId('analytics-active').textContent).toContain('3');
  });

  it('readonly admins read analytics too (the P9-3 grant), no fetch for support', async () => {
    const ro = renderPage('ADMIN_READONLY');
    await waitFor(() => expect(ro.calls.length).toBeGreaterThan(0));
    // r51 (run 46588317973 flake): readonly HOLDS ANALYTICS_READ, so the page also
    // fetches the summary AFTER the boot fetch - unstubbing on the first call raced
    // that second fetch (it re-fired into the NEXT phase's stub and polluted the
    // no-fetch assertion). Wait for the summary to RENDER: every ro fetch is done.
    await waitFor(() => expect(screen.getByTestId('analytics-summary')).toBeTruthy());
    vi.unstubAllGlobals();

    // Support/verifier are 403 server-side: the client mirrors with ForbiddenPerm and NO fetch.
    const calls: FetchCall[] = [];
    vi.stubGlobal(
      'fetch',
      vi.fn().mockImplementation((url: string) => {
        calls.push({ url, method: 'GET' });
        if (url.includes('/v1/me')) {
          return Promise.resolve(new Response(JSON.stringify({ ...ADMIN, role: 'ADMIN_SUPPORT' }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
        }
        if (url.includes('/v1/auth/refresh')) {
          return Promise.resolve(
            new Response(
              JSON.stringify({ tokens: { accessToken: 'at', refreshToken: 'rt', accessExpiresAtEpochSec: 1 } }),
              { status: 200, headers: { 'Content-Type': 'application/json' } },
            ),
          );
        }
        return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
      }),
    );
    render(
      <MemoryRouter initialEntries={['/analytics']}>
        <AuthProvider>
          <AnalyticsPage />
        </AuthProvider>
      </MemoryRouter>,
    );
    await waitFor(() => expect(screen.getByText(/ANALYTICS_READ/)).toBeTruthy());
    expect(calls.every((c) => !c.url.includes('/v1/admin/analytics'))).toBe(true);
  });

  it('changing the window refetches with the picked days', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('analytics-summary')).toBeTruthy());
    await userEvent.selectOptions(screen.getByTestId('analytics-days'), '30');
    await waitFor(() => expect(calls.some((c) => c.url.includes('days=30'))).toBe(true));
  });

  it('invalid_window renders the verbatim server error, no summary', async () => {
    // The server is the authority: the picker only offers 1..90, but a crafted
    // URL state (or a stale bookmark) must render the 400 verbatim anyway.
    const { calls } = renderPage('ADMIN_OPS', SUMMARY, 'invalid_window');
    await waitFor(() => expect(screen.getByTestId('analytics-error')).toBeTruthy());
    expect(screen.getByTestId('analytics-error').textContent).toContain('invalid_window');
    expect(screen.getByTestId('analytics-error').textContent).toContain('days must be an integer in 1..90');
    expect(screen.queryByTestId('analytics-summary')).toBeNull();
    expect(calls.some((c) => c.url.includes('/v1/admin/analytics/summary'))).toBe(true);
  });

  it('CSV export downloads rides-daily + revenue + drivers sections', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('analytics-summary')).toBeTruthy());
    const blobs: Blob[] = [];
    let downloadName = '';
    const urlSpy = vi.spyOn(URL, 'createObjectURL').mockImplementation((blob: Blob | MediaSource) => {
      blobs.push(blob as Blob);
      return 'blob:mock';
    });
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined);
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      downloadName = this.download;
    });
    await userEvent.click(screen.getByTestId('analytics-csv'));
    expect(blobs.length).toBe(1);
    expect(downloadName).toBe('analytics-summary-7d.csv');
    // jsdom's Blob lacks .text() - read through FileReader.
    const text = await new Promise<string>((resolve) => {
      const fr = new FileReader();
      fr.onload = () => resolve(fr.result as string);
      fr.readAsText(blobs[0]);
    });
    expect(text).toContain('# rides-daily');
    expect(text).toContain('day,rides,completed,cancelled');
    expect(text).toContain('2026-11-30,4,3,1');
    expect(text).toContain('# revenue-by-ref-type');
    expect(text).toContain('ride.completed,4000,2');
    expect(text).toContain('# rides-per-driver');
    urlSpy.mockRestore();
    clickSpy.mockRestore();
  });
});
