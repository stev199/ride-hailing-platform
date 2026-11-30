import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import SafetyPage from '../SafetyPage';
import { tokenStore } from '../../api/client';
import type { SafetyIncident, SafetyIncidentList } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'ops@example.com', displayName: 'Ops Admin',
  role: 'ADMIN_OPS', status: 'ACTIVE', locale: 'en',
};

const SOS_OPEN: SafetyIncident = {
  id: 'aaaaaaaa-1111-2222-3333-444444444444', rideId: 'ride-aaaaaaaa', reporterId: 'rider-1',
  reporterRole: 'RIDER', type: 'SOS', status: 'OPEN',
  contacts: [{ name: 'Mama', phone: '+213555000111' }, { name: 'Brother', phone: '+213555000222' }],
  note: null, ackedAtEpochSec: null, resolution: null, resolvedAtEpochSec: null,
  createdAtEpochSec: 1764200000,
};

const CHECKIN_ALERT: SafetyIncident = {
  ...SOS_OPEN,
  id: 'bbbbbbbb-2222-3333-4444-555555555555', rideId: 'ride-bbbbbbbb', reporterId: 'rider-2',
  type: 'CHECKIN_ALERT', status: 'OPEN',
  contacts: [], note: 'I am not feeling safe, driver left the route',
};

const ACKED: SafetyIncident = {
  ...SOS_OPEN,
  id: 'cccccccc-3333-4444-5555-666666666666', type: 'SOS', status: 'ACK',
  ackedAtEpochSec: 1764200500, contacts: [{ name: 'Mama', phone: '+213555000111' }],
};

const RESOLVED: SafetyIncident = {
  ...CHECKIN_ALERT,
  id: 'dddddddd-4444-5555-6666-777777777777', type: 'CHECKIN_ALERT', status: 'RESOLVED',
  ackedAtEpochSec: 1764200500, resolution: 'Called the rider; false alarm', resolvedAtEpochSec: 1764200900,
};

const LIST: SafetyIncidentList = { incidents: [RESOLVED, ACKED, CHECKIN_ALERT, SOS_OPEN], limit: 25, offset: 0 };

interface FetchCall { url: string; method: string; body?: string }

type FailMode = 'already_acknowledged' | 'already_resolved' | null;

/** Stubbed backend (same harness as ReportsPage.test): /v1/me + the safety endpoints. */
function renderPage(role: string, list: SafetyIncidentList = LIST, fail?: FailMode) {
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
      if (url.includes('/ack')) {
        if (fail === 'already_acknowledged') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'already_acknowledged', message: 'incident already ACK', traceId: null }), { status: 409, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...SOS_OPEN, status: 'ACK', ackedAtEpochSec: 1764200600 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/resolve')) {
        const id = url.split('/v1/admin/safety-incidents/')[1]?.split('/resolve')[0] ?? '';
        if (fail === 'already_resolved') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'already_resolved', message: 'incident already RESOLVED', traceId: null }), { status: 409, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(new Response(JSON.stringify({ ...CHECKIN_ALERT, id, status: 'RESOLVED', resolution: 'Rider confirmed safe', resolvedAtEpochSec: 1764201000 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.match(/\/v1\/admin\/safety-incidents\/[a-f0-9-]+$/)) {
        const id = url.split('/v1/admin/safety-incidents/')[1] ?? '';
        const found = [SOS_OPEN, CHECKIN_ALERT, ACKED, RESOLVED].find((i) => i.id === id) ?? SOS_OPEN;
        return Promise.resolve(new Response(JSON.stringify(found), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/safety-incidents')) {
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/safety']}>
      <AuthProvider>
        <SafetyPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('SafetyPage (P8-6 admin safety queue)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('renders the incident list newest-first with type badges', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    const rows = screen.getAllByTestId(/^safety-row-/);
    expect(rows.length).toBe(4);
    // Newest first: RESOLVED(CHECKIN_ALERT) above ACK above OPEN(CHECKIN_ALERT) above OPEN(SOS).
    expect(rows[0].textContent).toContain('CHECKIN_ALERT');
    expect(rows[3].textContent).toContain('SOS');
  });

  it('row click fetches the detail with the SOS contact snapshot (T-06 PII surface)', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${SOS_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-detail')).toBeTruthy());
    expect(calls.some((c) => c.url.includes(`/v1/admin/safety-incidents/${SOS_OPEN.id}`))).toBe(true);
    expect(screen.getByTestId('safety-detail-title').textContent).toContain('SOS');
    expect(screen.getByTestId('safety-contact-0').textContent).toContain('Mama');
    expect(screen.getByTestId('safety-contact-0').textContent).toContain('+213555000111');
    expect(screen.getByTestId('safety-contact-1').textContent).toContain('Brother');
  });

  it('CHECKIN_ALERT detail shows the note and the honest empty-contacts state', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-detail')).toBeTruthy());
    expect(screen.getByTestId('safety-detail-note').textContent).toContain('not feeling safe');
    expect(screen.getByTestId('safety-contacts-empty').textContent).toContain('No contacts');
  });

  it('status filter chip refetches with the ACK query param; ALL drops it', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    const callsBefore = calls.length;
    await userEvent.click(screen.getByTestId('safety-filter-ack'));
    await waitFor(() => expect(calls.length > callsBefore).toBe(true));
    expect(calls.some((c) => c.url.includes('status=ACK'))).toBe(true);
    await userEvent.click(screen.getByTestId('safety-filter-all'));
    await waitFor(() => expect(calls.length > callsBefore + 1).toBe(true));
    expect(calls.some((c) => c.url.includes('/v1/admin/safety-incidents?limit=25&offset=0'))).toBe(true);
  });

  it('ack posts to /ack and the drawer flips to ACK', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${SOS_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId(`safety-ack-${SOS_OPEN.id}`)).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-ack-${SOS_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-notice')).toBeTruthy());
    expect(calls.some((c) => c.method === 'POST' && c.url.includes(`/v1/admin/safety-incidents/${SOS_OPEN.id}/ack`))).toBe(true);
    expect(screen.getByTestId('safety-detail-title').textContent).toContain('ACK');
  });

  it('resolve posts the required resolution and shows the resolved incident', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-resolution-input')).toBeTruthy());
    await userEvent.type(screen.getByTestId('safety-resolution-input'), 'Rider confirmed safe');
    await userEvent.click(screen.getByTestId(`safety-resolve-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-notice')).toBeTruthy());
    const post = calls.find((c) => c.method === 'POST' && c.url.includes(`/v1/admin/safety-incidents/${CHECKIN_ALERT.id}/resolve`));
    expect(post).toBeTruthy();
    expect(post!.body).toContain('"resolution":"Rider confirmed safe"');
    expect(screen.getByTestId('safety-detail-title').textContent).toContain('RESOLVED');
  });

  it('resolve without a resolution surfaces the honest client-side code, nothing posted', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-resolution-input')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-resolve-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-error')).toBeTruthy());
    expect(screen.getByTestId('safety-error').textContent).toContain('resolution_required');
    expect(calls.some((c) => c.method === 'POST' && c.url.includes('/resolve'))).toBe(false);
  });

  it('already_acknowledged surfaces VERBATIM from the server 409', async () => {
    renderPage('ADMIN_OPS', LIST, 'already_acknowledged');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${SOS_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId(`safety-ack-${SOS_OPEN.id}`)).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-ack-${SOS_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-error')).toBeTruthy());
    expect(screen.getByTestId('safety-error').textContent).toContain('already_acknowledged');
    expect(screen.getByTestId('safety-error').textContent).toContain('incident already ACK');
  });

  it('already_resolved surfaces VERBATIM from the server 409', async () => {
    renderPage('ADMIN_OPS', LIST, 'already_resolved');
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-resolution-input')).toBeTruthy());
    await userEvent.type(screen.getByTestId('safety-resolution-input'), 'duplicate attempt');
    await userEvent.click(screen.getByTestId(`safety-resolve-${CHECKIN_ALERT.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-error')).toBeTruthy());
    expect(screen.getByTestId('safety-error').textContent).toContain('already_resolved');
    expect(screen.getByTestId('safety-error').textContent).toContain('incident already RESOLVED');
  });

  it('RESOLVED rows offer no ack and no resolve (single-winner is server-owned)', async () => {
    renderPage('ADMIN_OPS', { incidents: [RESOLVED], limit: 25, offset: 0 });
    await waitFor(() => expect(screen.getByTestId('safety-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`safety-row-${RESOLVED.id}`));
    await waitFor(() => expect(screen.getByTestId('safety-detail')).toBeTruthy());
    expect(screen.queryByTestId('safety-resolution-input')).toBeNull();
    expect(screen.queryByTestId(`safety-resolve-${RESOLVED.id}`)).toBeNull();
    expect(screen.queryByTestId(`safety-ack-${RESOLVED.id}`)).toBeNull();
    expect(screen.getByTestId('safety-detail-resolution').textContent).toContain('false alarm');
  });

  it('role without SAFETY_READ (ADMIN_READONLY) gets the forbidden notice, no fetch of the queue', async () => {
    const { calls } = renderPage('ADMIN_READONLY');
    await waitFor(() => expect(screen.getByTestId('forbidden-perm')).toBeTruthy());
    expect(screen.queryByTestId('safety-table')).toBeNull();
    expect(calls.some((c) => c.url.includes('/v1/admin/safety-incidents'))).toBe(false);
  });
});
