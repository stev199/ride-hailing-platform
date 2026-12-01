import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import TripsPage from '../TripsPage';
import { tokenStore } from '../../api/client';
import type { TripDetail, TripListResponse } from '../TripsPage';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'ops@example.com', displayName: 'Ops Admin',
  role: 'ADMIN_OPS', status: 'ACTIVE', locale: 'en',
};

const RIDE_A: TripListResponse['rides'][number] = {
  id: 'aaaaaaaa-1111-2222-3333-444444444444', status: 'REQUESTED', city: 'monaco',
  rideType: 'standard', riderId: 'rider-1', driverId: null, origin: 'online',
  paymentMethod: 'CASH', quoteAmountMinor: 1250, quoteCurrency: 'EUR',
  pickupName: 'Harbor', dropoffName: 'Airport', cancelFeeMinor: 0,
  createdAtEpochSec: 1764200000, updatedAtEpochSec: 1764200000,
};

const RIDE_B: TripListResponse['rides'][number] = {
  ...RIDE_A,
  id: 'bbbbbbbb-1111-2222-3333-444444444444', status: 'COMPLETED', driverId: 'driver-9',
};

const LIST: TripListResponse = { rides: [RIDE_B, RIDE_A], limit: 25, offset: 0 };

const DETAIL: TripDetail = {
  ride: RIDE_B,
  timeline: [
    { seq: 1, type: 'ride.requested', occurredAt: '2026-11-27T00:00:00Z', payloadJson: `{"rideId":"${RIDE_B.id}"}` },
    { seq: 2, type: 'ride.accepted', occurredAt: '2026-11-27T00:01:00Z', payloadJson: `{"rideId":"${RIDE_B.id}"}` },
    // P8-5: the new event kinds ride the same chain - deviation carries the 2-decimal
    // STRING distance the backend's RenderGuard pins.
    { seq: 3, type: 'ride.pin_verified', occurredAt: '2026-11-27T00:02:00Z', payloadJson: `{"rideId":"${RIDE_B.id}","driverId":"driver-9"}` },
    { seq: 4, type: 'ride.route_deviation', occurredAt: '2026-11-27T00:05:00Z', payloadJson: `{"rideId":"${RIDE_B.id}","driverId":"driver-9","distanceKm":"2.41"}` },
    { seq: 5, type: 'ride.shared', occurredAt: '2026-11-27T00:06:00Z', payloadJson: `{"rideId":"${RIDE_B.id}","byRole":"RIDER"}` },
    { seq: 6, type: 'ride.completed', occurredAt: '2026-11-27T00:10:00Z', payloadJson: `{"rideId":"${RIDE_B.id}"}` },
  ],
  // P8-5: the persisted rider<->driver transcript rides the SAME detail payload.
  chat: [
    { id: 'm1', rideId: RIDE_B.id, senderId: 'rider-1', senderRole: 'RIDER', seq: 1, body: 'Waiting at the north gate', createdAtEpochSec: 1764200000 },
    { id: 'm2', rideId: RIDE_B.id, senderId: 'driver-9', senderRole: 'DRIVER', seq: 2, body: 'Two minutes away', createdAtEpochSec: 1764200060 },
  ],
};

interface FetchCall { url: string; method: string }

const RIDE_C: TripListResponse['rides'][number] = {
  ...RIDE_A,
  id: 'cccccccc-1111-2222-3333-444444444444', status: 'COMPLETED', paymentMethod: 'WALLET',
  driverId: 'driver-7',
};

const REFUNDABLE_LIST: TripListResponse = { rides: [RIDE_C], limit: 25, offset: 0 };

/** Stubbed backend (same harness as FaresPage.test): /v1/me + the trips endpoints. */
function renderPage(role: string, list: TripListResponse = LIST) {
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
      if (url.includes('/cancel')) {
        const id = url.split('/v1/admin/rides/')[1]?.split('/cancel')[0] ?? '';
        return Promise.resolve(new Response(JSON.stringify({ rideId: id, status: 'CANCELLED_BY_ADMIN' }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/refund')) {
        const id = url.split('/v1/admin/rides/')[1]?.split('/refund')[0] ?? '';
        return Promise.resolve(new Response(JSON.stringify({ rideId: id, riderGotMinor: 1250, driverDebitedMinor: 1125, commissionReversedMinor: 125 }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/rides/')) {
        return Promise.resolve(new Response(JSON.stringify(DETAIL), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/rides')) {
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/trips']}>
      <AuthProvider>
        <TripsPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('TripsPage (Phase 6 trips admin)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('renders the ride list newest-first with origin badges', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    const rows = screen.getAllByTestId(/^trips-row-/);
    expect(rows.length).toBe(2);
    // Newest first: bbbb… (COMPLETED) above aaaa… (REQUESTED).
    expect(rows[0].textContent).toContain('COMPLETED');
    expect(rows[1].textContent).toContain('REQUESTED');
    // Origin badges: every row shows the Phase-10-constant "online".
    expect(screen.getAllByText('online').length).toBe(2);
  });

  it('row click fetches the detail with the ride.* timeline, close clears it', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`trips-row-${RIDE_B.id}`));
    await waitFor(() => expect(screen.getByTestId('trips-detail')).toBeTruthy());
    expect(calls.some((c) => c.url.includes(`/v1/admin/rides/${RIDE_B.id}`))).toBe(true);
    const timeline = screen.getByTestId('trips-timeline');
    expect(timeline.textContent).toContain('ride.requested');
    expect(timeline.textContent).toContain('ride.completed');
    await userEvent.click(screen.getByTestId('trips-detail-close'));
    expect(screen.queryByTestId('trips-detail')).toBeNull();
  });

  it('P8-5 the detail renders the chat transcript with role badges', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`trips-row-${RIDE_B.id}`));
    await waitFor(() => expect(screen.getByTestId('trips-chat')).toBeTruthy());
    expect(screen.getByTestId('trips-chat-1').textContent).toContain('Waiting at the north gate');
    expect(screen.getByTestId('trips-chat-2').textContent).toContain('Two minutes away');
    // Role badges localize the senderRole enum.
    expect(screen.getByTestId('trips-chat-1').textContent).toContain('Rider');
    expect(screen.getByTestId('trips-chat-2').textContent).toContain('Driver');
  });

  it('P8-5 the timeline summarizes pin_verified / route_deviation / shared', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`trips-row-${RIDE_B.id}`));
    await waitFor(() => expect(screen.getByTestId('trips-detail')).toBeTruthy());
    // The deviation payload's distanceKm rides the human summary.
    expect(screen.getByTestId('trips-event-summary-4').textContent).toContain('2.41');
    expect(screen.getByTestId('trips-event-summary-3').textContent).toContain('Pickup PIN');
    expect(screen.getByTestId('trips-event-summary-5').textContent).toContain('share link');
    // Plain events get NO summary span.
    expect(screen.queryByTestId('trips-event-summary-1')).toBeNull();
  });

  it('status filter + apply refetches with the query params', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    const callsBefore = calls.length;
    await userEvent.selectOptions(screen.getByTestId('trips-status-filter'), 'COMPLETED');
    await userEvent.click(screen.getByTestId('trips-apply'));
    await waitFor(() => expect(calls.length > callsBefore).toBe(true));
    expect(calls.some((c) => c.url.includes('status=COMPLETED'))).toBe(true);
  });

  it('P9-5 history filters (type/from/to) ride the wire after Apply', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    const callsBefore = calls.length;
    await userEvent.type(screen.getByTestId('trips-type-input'), 'van');
    await userEvent.type(screen.getByTestId('trips-from-input'), '1764200000');
    await userEvent.type(screen.getByTestId('trips-to-input'), '1764300000');
    await userEvent.click(screen.getByTestId('trips-apply'));
    await waitFor(() => expect(calls.length > callsBefore).toBe(true));
    const fetched = calls.find((c) => c.url.includes('type=van'));
    expect(fetched).toBeTruthy();
    expect(fetched!.url).toContain('from=1764200000');
    expect(fetched!.url).toContain('to=1764300000');
  });

  it('role without TRIPS_READ (RIDER) gets the forbidden notice, no ride fetch', async () => {
    renderPage('RIDER');
    await waitFor(() => expect(screen.getByTestId('forbidden-perm')).toBeTruthy());
    // No trips call ever leaves the page.
    expect(screen.queryByTestId('trips-table')).toBeNull();
  });

  it('P7-5b ADMIN_OPS sees Cancel on the non-terminal row and cancel posts + refreshes', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    // REQUESTED row: cancel available. COMPLETED row: no cancel (terminal).
    expect(screen.getByTestId(`trips-cancel-${RIDE_A.id}`)).toBeTruthy();
    expect(screen.queryByTestId(`trips-cancel-${RIDE_B.id}`)).toBeNull();
    // ADMIN_OPS has NO MONEY_WRITE -> no refund button anywhere.
    expect(screen.queryByTestId(`trips-refund-${RIDE_B.id}`)).toBeNull();
    await userEvent.click(screen.getByTestId(`trips-cancel-${RIDE_A.id}`));
    await waitFor(() => expect(screen.getByTestId('trips-action-notice')).toBeTruthy());
    expect(calls.some((c) => c.method === 'POST' && c.url.includes(`/v1/admin/rides/${RIDE_A.id}/cancel`))).toBe(true);
    expect(screen.getByTestId('trips-action-notice').textContent).toContain('CANCELLED_BY_ADMIN');
  });

  it('P7-5b ADMIN_READONLY sees no action buttons at all', async () => {
    renderPage('ADMIN_READONLY');
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    expect(screen.queryByTestId(`trips-cancel-${RIDE_A.id}`)).toBeNull();
    expect(screen.queryByTestId('trips-detail-cancel')).toBeNull();
  });

  it('P7-5b ADMIN_FINANCE sees Refund only on COMPLETED WALLET rows; refund posts', async () => {
    const { calls } = renderPage('ADMIN_FINANCE', REFUNDABLE_LIST);
    await waitFor(() => expect(screen.getByTestId('trips-table')).toBeTruthy());
    // COMPLETED WALLET row: refund available, cancel NOT (terminal + no TRIPS_WRITE).
    expect(screen.getByTestId(`trips-refund-${RIDE_C.id}`)).toBeTruthy();
    expect(screen.queryByTestId(`trips-cancel-${RIDE_C.id}`)).toBeNull();
    await userEvent.click(screen.getByTestId(`trips-refund-${RIDE_C.id}`));
    await waitFor(() => expect(screen.getByTestId('trips-action-notice')).toBeTruthy());
    expect(calls.some((c) => c.method === 'POST' && c.url.includes(`/v1/admin/rides/${RIDE_C.id}/refund`))).toBe(true);
  });
});
