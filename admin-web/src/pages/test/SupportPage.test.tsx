import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import SupportPage from '../SupportPage';
import { tokenStore } from '../../api/client';
import type { SupportTicketDetail, SupportTicketList } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'support@example.com', displayName: 'Support Admin',
  role: 'ADMIN_SUPPORT', status: 'ACTIVE', locale: 'en',
};

const T_OPEN: SupportTicketList['tickets'][number] = {
  id: 'aaaaaaaa-1111-2222-3333-444444444444', rideId: null, creatorId: 'rider-1', creatorRole: 'RIDER',
  category: 'ISSUE', subject: 'Driver never arrived', status: 'OPEN',
  resolution: null, firstResponseAtEpochSec: null,
  firstResponseDueAtEpochSec: 1764286400, firstResponseBreached: false,
  resolvedAtEpochSec: null, createdAtEpochSec: 1764200000, updatedAtEpochSec: 1764200000,
};

const T_BILLING: SupportTicketList['tickets'][number] = {
  ...T_OPEN,
  id: 'bbbbbbbb-2222-3333-4444-555555555555', creatorId: 'rider-2', category: 'BILLING',
  subject: 'Charged twice', status: 'OPEN', firstResponseBreached: true,
  firstResponseDueAtEpochSec: 1764200100,
};

const T_ANSWERED: SupportTicketList['tickets'][number] = {
  ...T_OPEN,
  id: 'cccccccc-3333-4444-5555-666666666666', creatorId: 'driver-1', creatorRole: 'DRIVER',
  category: 'LOST_ITEM', subject: 'Left my umbrella', status: 'ANSWERED',
  firstResponseAtEpochSec: 1764200500, firstResponseBreached: false,
};

const T_RESOLVED: SupportTicketList['tickets'][number] = {
  ...T_OPEN,
  id: 'dddddddd-4444-5555-6666-777777777777', category: 'ISSUE', subject: 'Wrong pickup',
  status: 'RESOLVED', resolution: 'Refund processed', firstResponseAtEpochSec: 1764200500,
  resolvedAtEpochSec: 1764200900, firstResponseBreached: false,
};

const LIST: SupportTicketList = { tickets: [T_RESOLVED, T_ANSWERED, T_BILLING, T_OPEN], limit: 25, offset: 0 };

const DETAIL_OPEN: SupportTicketDetail = {
  ticket: T_OPEN,
  messages: [
    { id: 'm1', ticketId: T_OPEN.id, senderId: 'rider-1', senderRole: 'RIDER', body: 'I waited 20 minutes.', createdAtEpochSec: 1764200000 },
    { id: 'm2', ticketId: T_OPEN.id, senderId: 'support-9', senderRole: 'ADMIN_SUPPORT', body: 'Investigating now.', createdAtEpochSec: 1764200300 },
  ],
};

const DETAIL_RESOLVED: SupportTicketDetail = {
  ticket: T_RESOLVED,
  messages: [
    { id: 'm1', ticketId: T_RESOLVED.id, senderId: 'rider-1', senderRole: 'RIDER', body: 'Wrong pickup point.', createdAtEpochSec: 1764200000 },
  ],
};

interface FetchCall { url: string; method: string; body?: string }

type FailMode = 'ticket_resolved' | null;

/** Stubbed backend (same harness as SafetyPage.test): /v1/me + the support endpoints. */
function renderPage(role: string, list: SupportTicketList = LIST, fail?: FailMode) {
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
      if (url.includes('/messages')) {
        if (fail === 'ticket_resolved') {
          return Promise.resolve(new Response(JSON.stringify({ code: 'ticket_resolved', message: 'ticket already RESOLVED', traceId: null }), { status: 409, headers: { 'Content-Type': 'application/json' } }));
        }
        return Promise.resolve(
          new Response(
            JSON.stringify({
              ticket: { ...T_OPEN, status: 'ANSWERED', firstResponseAtEpochSec: 1764200600 },
              messages: [...DETAIL_OPEN.messages, { id: 'm3', ticketId: T_OPEN.id, senderId: 'u1', senderRole: 'ADMIN_SUPPORT', body: 'Refund issued, sorry for the delay.', createdAtEpochSec: 1764200600 }],
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url.includes('/resolve')) {
        return Promise.resolve(
          new Response(
            JSON.stringify({
              ticket: { ...T_OPEN, status: 'RESOLVED', resolution: 'Duplicate refund processed', resolvedAtEpochSec: 1764201000 },
              messages: DETAIL_OPEN.messages,
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } },
          ),
        );
      }
      if (url.match(/\/v1\/admin\/support-tickets\/[a-f0-9-]+$/)) {
        const id = url.split('/v1/admin/support-tickets/')[1] ?? '';
        const found =
          id === T_RESOLVED.id ? DETAIL_RESOLVED : { ticket: T_OPEN, messages: DETAIL_OPEN.messages };
        return Promise.resolve(new Response(JSON.stringify(found), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/support-tickets')) {
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      return Promise.resolve(new Response(JSON.stringify({ code: 'not_found', message: 'x', traceId: null }), { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  localStorage.setItem('admin.refreshToken', 'rt');
  sessionStorage.setItem('admin.accessToken', 'at');
  render(
    <MemoryRouter initialEntries={['/support']}>
      <AuthProvider>
        <SupportPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { calls };
}

describe('SupportPage (P8-7 admin support inbox)', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    tokenStore.clearAccess();
    tokenStore.clearRefresh();
  });

  it('renders the ticket list newest-first with category badges', async () => {
    renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    const rows = screen.getAllByTestId(/^support-row-/);
    expect(rows.length).toBe(4);
    expect(rows[0].textContent).toContain('Wrong pickup');
    expect(rows[3].textContent).toContain('Driver never arrived');
  });

  it('renders the computed SLA: breached badge on the stale OPEN ticket, dash on RESOLVED', async () => {
    renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    expect(screen.getByTestId(`support-sla-${T_BILLING.id}`).textContent).toContain('SLA BREACHED');
    expect(screen.getByTestId(`support-sla-${T_OPEN.id}`).textContent).not.toContain('SLA BREACHED');
    expect(screen.getByTestId(`support-sla-${T_RESOLVED.id}`).textContent).toContain('—');
  });

  it('row click fetches the detail with the full thread (role badges, oldest first)', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-detail')).toBeTruthy());
    expect(calls.some((c) => c.url.includes(`/v1/admin/support-tickets/${T_OPEN.id}`))).toBe(true);
    expect(screen.getByTestId('support-detail-title').textContent).toContain('ISSUE');
    expect(screen.getByTestId('support-msg-0').textContent).toContain('I waited 20 minutes.');
    expect(screen.getByTestId('support-msg-1').textContent).toContain('ADMIN_SUPPORT');
    // Ride link is optional - absent here, no crash.
    expect(screen.getByTestId('support-detail-subject').textContent).toContain('Driver never arrived');
  });

  it('status filter chip refetches with the ANSWERED query param; ALL drops it', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    const callsBefore = calls.length;
    await userEvent.click(screen.getByTestId('support-filter-answered'));
    await waitFor(() => expect(calls.length > callsBefore).toBe(true));
    expect(calls.some((c) => c.url.includes('status=ANSWERED'))).toBe(true);
    await userEvent.click(screen.getByTestId('support-filter-all'));
    await waitFor(() => expect(calls.length > callsBefore + 1).toBe(true));
    expect(calls.some((c) => c.url.includes('/v1/admin/support-tickets?limit=25&offset=0'))).toBe(true);
  });

  it('admin reply posts {body} and the drawer flips OPEN -> ANSWERED (SLA anchored)', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId(`support-send-${T_OPEN.id}`)).toBeTruthy());
    await userEvent.type(screen.getByTestId('support-reply-input'), 'Refund issued, sorry for the delay.');
    await userEvent.click(screen.getByTestId(`support-send-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-notice')).toBeTruthy());
    const post = calls.find((c) => c.method === 'POST' && c.url.includes(`/v1/admin/support-tickets/${T_OPEN.id}/messages`));
    expect(post).toBeTruthy();
    expect(post!.body).toContain('"body":"Refund issued, sorry for the delay."');
    expect(screen.getByTestId('support-detail-title').textContent).toContain('ANSWERED');
    expect(screen.getByTestId('support-msg-2').textContent).toContain('Refund issued');
  });

  it('empty reply surfaces the honest client-side code, nothing posted', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId(`support-send-${T_OPEN.id}`)).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-send-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-error')).toBeTruthy());
    expect(screen.getByTestId('support-error').textContent).toContain('message_required');
    expect(calls.some((c) => c.method === 'POST' && c.url.includes('/messages'))).toBe(false);
  });

  it('ticket_resolved surfaces VERBATIM from the server 409 on reply', async () => {
    renderPage('ADMIN_SUPPORT', LIST, 'ticket_resolved');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId(`support-send-${T_OPEN.id}`)).toBeTruthy());
    await userEvent.type(screen.getByTestId('support-reply-input'), 'hello?');
    await userEvent.click(screen.getByTestId(`support-send-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-error')).toBeTruthy());
    expect(screen.getByTestId('support-error').textContent).toContain('ticket_resolved');
    expect(screen.getByTestId('support-error').textContent).toContain('ticket already RESOLVED');
  });

  it('resolve posts the required resolution and shows the resolved ticket', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-resolution-input')).toBeTruthy());
    await userEvent.type(screen.getByTestId('support-resolution-input'), 'Duplicate refund processed');
    await userEvent.click(screen.getByTestId(`support-resolve-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-notice')).toBeTruthy());
    const post = calls.find((c) => c.method === 'POST' && c.url.includes(`/v1/admin/support-tickets/${T_OPEN.id}/resolve`));
    expect(post).toBeTruthy();
    expect(post!.body).toContain('"resolution":"Duplicate refund processed"');
    expect(screen.getByTestId('support-detail-title').textContent).toContain('RESOLVED');
  });

  it('resolve without a resolution is refused client-side, nothing posted', async () => {
    const { calls } = renderPage('ADMIN_SUPPORT');
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-resolution-input')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-resolve-${T_OPEN.id}`));
    await waitFor(() => expect(screen.getByTestId('support-error')).toBeTruthy());
    expect(screen.getByTestId('support-error').textContent).toContain('resolution_required');
    expect(calls.some((c) => c.method === 'POST' && c.url.includes('/resolve'))).toBe(false);
  });

  it('RESOLVED tickets offer no reply and no resolve (terminal is server-owned)', async () => {
    renderPage('ADMIN_SUPPORT', { tickets: [T_RESOLVED], limit: 25, offset: 0 });
    await waitFor(() => expect(screen.getByTestId('support-table')).toBeTruthy());
    await userEvent.click(screen.getByTestId(`support-row-${T_RESOLVED.id}`));
    await waitFor(() => expect(screen.getByTestId('support-detail')).toBeTruthy());
    expect(screen.queryByTestId('support-reply-input')).toBeNull();
    expect(screen.queryByTestId(`support-send-${T_RESOLVED.id}`)).toBeNull();
    expect(screen.queryByTestId('support-resolution-input')).toBeNull();
    expect(screen.queryByTestId(`support-resolve-${T_RESOLVED.id}`)).toBeNull();
    expect(screen.getByTestId('support-detail-resolution').textContent).toContain('Refund processed');
  });

  it('role without SUPPORT_READ (ADMIN_READONLY) gets the forbidden notice, no fetch of the inbox', async () => {
    const { calls } = renderPage('ADMIN_READONLY');
    await waitFor(() => expect(screen.getByTestId('forbidden-perm')).toBeTruthy());
    expect(screen.queryByTestId('support-table')).toBeNull();
    expect(calls.some((c) => c.url.includes('/v1/admin/support-tickets'))).toBe(false);
  });
});
