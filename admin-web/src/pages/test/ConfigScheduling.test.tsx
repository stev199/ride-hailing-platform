import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import ConfigPage from '../ConfigPage';
import type { SchedulingConfig } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'ops@example.com', displayName: 'Ops Admin',
  role: 'ADMIN_OPS', status: 'ACTIVE', locale: 'en',
};

const SCHED: SchedulingConfig = {
  minLeadTimeSec: 1800,
  maxHorizonDays: 7,
  dispatchLeadTimeSec: 600,
  maxAttempts: 5,
};

interface FetchCall { url: string; method: string; body: unknown }

/**
 * P8-3 scheduling-window editor (fares full-replace pattern, inside the config
 * center): the live table, the D75 FULL-REPLACE PATCH body (all four keys, integer
 * numbers) and the verbatim 400 invalid_scheduling that never burns a version.
 */
function renderPage(role: string = 'ADMIN_OPS', opts: { patchResponder?: () => { status: number; body: unknown } } = {}) {
  const calls: FetchCall[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn().mockImplementation((url: string, init?: { method?: string; body?: string }) => {
      const method = init?.method ?? 'GET';
      calls.push({ url, method, body: init?.body ? JSON.parse(init.body) : null });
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
      if (url.includes('/v1/admin/config/login-methods')) {
        return Promise.resolve(
          new Response(
            JSON.stringify({ currentVersion: 2, loginMethods: { passwordLoginEnabled: true, otpAutoRegister: true, otpChannels: {} }, history: [] }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url.includes('/v1/admin/config/scheduling')) {
        if (method === 'PATCH') {
          const r = opts.patchResponder?.() ?? { status: 200, body: { version: 7, config: SCHED } };
          return Promise.resolve(new Response(JSON.stringify(r.body), { status: r.status, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify(SCHED), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/config']}>
      <AuthProvider>
        <ConfigPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return calls;
}

describe('scheduling windows editor (P8-3, D75 full-replace)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
    sessionStorage.clear();
  });

  it('renders the live windows; save PATCHes the WHOLE section and shows the version', async () => {
    const calls = renderPage();
    await waitFor(() => expect(screen.getByTestId('scheduling-row-minLeadTimeSec').textContent).toContain('1800'));
    expect(screen.getByTestId('scheduling-row-maxHorizonDays').textContent).toContain('7');
    expect(screen.getByTestId('scheduling-row-dispatchLeadTimeSec').textContent).toContain('600');
    expect(screen.getByTestId('scheduling-row-maxAttempts').textContent).toContain('5');

    await userEvent.click(screen.getByTestId('scheduling-edit'));
    const minLead = screen.getByTestId('sched-min-lead') as HTMLInputElement;
    await userEvent.clear(minLead);
    await userEvent.type(minLead, '900');
    await userEvent.click(screen.getByTestId('scheduling-edit-submit'));

    await waitFor(() => expect(screen.getByTestId('scheduling-notice').textContent).toContain('7'));
    const patch = calls.find((c) => c.method === 'PATCH' && c.url.includes('/v1/admin/config/scheduling'));
    expect(patch).toBeDefined();
    // D75 FULL-REPLACE: every key present, integer-typed.
    expect(patch!.body).toEqual({
      minLeadTimeSec: 900,
      maxHorizonDays: 7,
      dispatchLeadTimeSec: 600,
      maxAttempts: 5,
    });
    // The refreshed GET shows the accepted value (store is the single truth).
    expect(screen.getByTestId('scheduling-row-minLeadTimeSec').textContent).toContain('1800');
  });

  it('a 400 invalid_scheduling surfaces VERBATIM and the editor stays open', async () => {
    renderPage('ADMIN_OPS', {
      patchResponder: () => ({
        status: 400,
        body: { code: 'invalid_scheduling', message: 'minLeadTimeSec: 60..86400 required', traceId: null },
      }),
    });
    await waitFor(() => expect(screen.getByTestId('scheduling-edit')).toBeDefined());
    await userEvent.click(screen.getByTestId('scheduling-edit'));
    const minLead = screen.getByTestId('sched-min-lead') as HTMLInputElement;
    await userEvent.clear(minLead);
    await userEvent.type(minLead, '10');
    await userEvent.click(screen.getByTestId('scheduling-edit-submit'));
    const banner = await screen.findByTestId('scheduling-edit-error');
    expect(banner.textContent).toContain('invalid_scheduling');
    expect(banner.textContent).toContain('minLeadTimeSec');
    // The editor STAYS OPEN on a rejection (the rejected values are still in the
    // inputs; the server never burned a version and the live table is untouched).
    expect(screen.getByTestId('scheduling-edit-panel')).toBeDefined();
    expect(screen.queryByTestId('scheduling-table')).toBeNull();
  });

  it('a CONFIG_READ-only role sees the table but no editor', async () => {
    renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('scheduling-table')).toBeDefined());
    expect(screen.queryByTestId('scheduling-edit')).toBeNull();
  });
});
