import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import ConfigPage from '../ConfigPage';
import type { RiderLimitsConfig } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'ops@example.com', displayName: 'Ops Admin',
  role: 'ADMIN_OPS', status: 'ACTIVE', locale: 'en',
};

const LIMITS: RiderLimitsConfig = { maxConcurrentTrips: 3 };

interface FetchCall { url: string; method: string; body: unknown }

/**
 * P8-4 rider-limits editor (scheduling full-replace pattern, inside the config
 * center): the live table, the D75 FULL-REPLACE PATCH body (the single key,
 * integer number) and the verbatim 400 invalid_rider_limits that never burns a
 * version (editor stays open with the rejected values still in the input).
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
      if (url.includes('/v1/admin/config/rider-limits')) {
        if (method === 'PATCH') {
          const r = opts.patchResponder?.() ?? { status: 200, body: { version: 9, config: LIMITS } };
          return Promise.resolve(new Response(JSON.stringify(r.body), { status: r.status, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify(LIMITS), { status: 200, headers: { 'Content-Type': 'application/json' } }));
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

describe('rider limits editor (P8-4, D75 full-replace)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
    sessionStorage.clear();
  });

  it('renders the live limit; save PATCHes the WHOLE section and shows the version', async () => {
    const calls = renderPage();
    await waitFor(() => expect(screen.getByTestId('rider-limits-row-maxConcurrentTrips').textContent).toContain('3'));

    await userEvent.click(screen.getByTestId('rider-limits-edit'));
    const maxTrips = screen.getByTestId('rl-max-concurrent') as HTMLInputElement;
    await userEvent.clear(maxTrips);
    await userEvent.type(maxTrips, '5');
    await userEvent.click(screen.getByTestId('rider-limits-edit-submit'));

    await waitFor(() => expect(screen.getByTestId('rider-limits-notice').textContent).toContain('9'));
    const patch = calls.find((c) => c.method === 'PATCH' && c.url.includes('/v1/admin/config/rider-limits'));
    expect(patch).toBeDefined();
    // D75 FULL-REPLACE: the single key present, integer-typed.
    expect(patch!.body).toEqual({ maxConcurrentTrips: 5 });
    // The refreshed GET shows the accepted value (store is the single truth).
    expect(screen.getByTestId('rider-limits-row-maxConcurrentTrips').textContent).toContain('3');
  });

  it('a 400 invalid_rider_limits surfaces VERBATIM and the editor stays open', async () => {
    renderPage('ADMIN_OPS', {
      patchResponder: () => ({
        status: 400,
        body: { code: 'invalid_rider_limits', message: 'maxConcurrentTrips: 1..10 required', traceId: null },
      }),
    });
    await waitFor(() => expect(screen.getByTestId('rider-limits-edit')).toBeDefined());
    await userEvent.click(screen.getByTestId('rider-limits-edit'));
    const maxTrips = screen.getByTestId('rl-max-concurrent') as HTMLInputElement;
    await userEvent.clear(maxTrips);
    await userEvent.type(maxTrips, '99');
    await userEvent.click(screen.getByTestId('rider-limits-edit-submit'));
    const banner = await screen.findByTestId('rider-limits-edit-error');
    expect(banner.textContent).toContain('invalid_rider_limits');
    expect(banner.textContent).toContain('maxConcurrentTrips');
    // The editor STAYS OPEN on a rejection (the rejected values are still in the
    // inputs; the server never burned a version and the live table is untouched).
    expect(screen.getByTestId('rider-limits-edit-panel')).toBeDefined();
    expect(screen.queryByTestId('rider-limits-table')).toBeNull();
  });

  it('a CONFIG_READ-only role sees the table but no editor', async () => {
    renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('rider-limits-table')).toBeDefined());
    expect(screen.queryByTestId('rider-limits-edit')).toBeNull();
  });
});
