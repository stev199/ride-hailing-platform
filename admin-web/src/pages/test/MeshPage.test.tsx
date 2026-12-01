import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider } from '../../auth/AuthContext';
import MeshPage from '../MeshPage';
import { tokenStore } from '../../api/client';
import type { MeshGatewayCall, MeshGatewayCallList } from '../../api/types';

const ADMIN: Record<string, unknown> = {
  id: 'u1', phone: null, email: 'ops@example.com', displayName: 'Ops Admin',
  role: 'ADMIN_OPS', status: 'ACTIVE', locale: 'en',
};

const CALL_A: MeshGatewayCall = {
  id: 'aaaaaaaa-1111-2222-3333-444444444444',
  msgId: 'aabbccdd00112233',
  originChannel: 'mesh:direct',
  gatewayId: '0102030405060708',
  hopCount: 2,
  path: ['01020304', 'aabbccdd'],
  retries: 0,
  failovers: 0,
  rideId: 'rrrrrrrr-1111-2222-3333-444444444444',
  createdAtEpochSec: 1764200000,
};

const CALL_B: MeshGatewayCall = {
  ...CALL_A,
  id: 'bbbbbbbb-2222-3333-4444-555555555555',
  msgId: 'ddeeff0044556677',
  originChannel: 'mesh:gateway_relay',
  gatewayId: '9988776655443322',
  hopCount: 1,
  path: ['99887766'],
  rideId: null,
};

const LIST: MeshGatewayCallList = { items: [CALL_A, CALL_B] };

interface FetchCall { url: string; method: string; body?: string }

/** Stubbed backend (same harness as SupportPage.test): /v1/me + the mesh endpoints. */
function renderPage(role: string, list: MeshGatewayCallList | number = LIST, revokeStatus = 200) {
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
        return Promise.resolve(
          new Response(JSON.stringify({ ...ADMIN, role }), { status: 200, headers: { 'Content-Type': 'application/json' } }),
        );
      }
      if (url.includes('/v1/admin/mesh/gateway-calls')) {
        if (typeof list === 'number') {
          return Promise.resolve(
            new Response(
              JSON.stringify({ code: 'invalid_pagination', message: 'limit must be 1..500, offset must be >= 0', traceId: null }),
              { status: list, headers: { 'Content-Type': 'application/json' } },
            ),
          );
        }
        return Promise.resolve(new Response(JSON.stringify(list), { status: 200, headers: { 'Content-Type': 'application/json' } }));
      }
      if (url.includes('/v1/admin/mesh/keys/') && url.endsWith('/revoke')) {
        if (revokeStatus !== 200) {
          return Promise.resolve(
            new Response(
              JSON.stringify({ code: 'mesh_key_not_found', message: 'No mesh key registered for this owner', traceId: null }),
              { status: revokeStatus, headers: { 'Content-Type': 'application/json' } },
            ),
          );
        }
        return Promise.resolve(
          new Response(JSON.stringify({ status: 'revoked', ownerId: 'owner-1' }), { status: 200, headers: { 'Content-Type': 'application/json' } }),
        );
      }
      return Promise.resolve(new Response('{}', { status: 404, headers: { 'Content-Type': 'application/json' } }));
    }),
  );
  tokenStore.setAccess('at');
  tokenStore.setRefresh('rt');
  const utils = render(
    <MemoryRouter initialEntries={['/mesh']}>
      <AuthProvider>
        <MeshPage />
      </AuthProvider>
    </MemoryRouter>,
  );
  return { utils, calls };
}

afterEach(() => {
  vi.unstubAllGlobals();
  tokenStore.clearAccess();
  tokenStore.clearRefresh();
});

describe('MeshPage (Part C Stage 5 admin mesh surface)', () => {
  it('renders gateway calls with origin channel + hop count for an MESH_READ admin', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getAllByTestId('mesh-channel').length).toBe(2));
    expect(screen.getByText('Direct from mesh')).toBeInTheDocument();
    expect(screen.getByText('Via gateway relay')).toBeInTheDocument();
    expect(screen.getAllByTestId('mesh-hopcount')[0]).toHaveTextContent('2');
    // The revoke section exists for MESH_ADMIN holders.
    expect(screen.getByTestId('mesh-revoke')).toBeInTheDocument();
  });

  it('expands the ordered breadcrumb path on gateway tap', async () => {
    const { calls } = renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getAllByTestId('mesh-path-toggle').length).toBe(2));
    await userEvent.click(screen.getAllByTestId('mesh-path-toggle')[0]);
    expect(await screen.findByTestId('mesh-path')).toBeInTheDocument();
    expect(screen.getByText('aabbccdd')).toBeInTheDocument();
    expect(screen.getByText('01020304')).toBeInTheDocument();
    // One list call only - the path is IN the row payload (no per-call fetch).
    expect(calls.filter((c) => c.url.includes('/gateway-calls')).length).toBe(1);
  });

  it('ADMIN_READONLY sees the table but no revoke section (MESH_ADMIN absent)', async () => {
    renderPage('ADMIN_READONLY');
    await waitFor(() => expect(screen.getAllByTestId('mesh-channel').length).toBe(2));
    expect(screen.queryByTestId('mesh-revoke')).not.toBeInTheDocument();
  });

  it('a role without MESH_READ gets ForbiddenPerm (verifier)', async () => {
    renderPage('ADMIN_VERIFIER');
    await waitFor(() => expect(screen.getByText(/MESH_READ/)).toBeInTheDocument());
    expect(screen.queryByTestId('mesh-table')).not.toBeInTheDocument();
  });

  it('pagination violations surface the verbatim 400 code', async () => {
    renderPage('ADMIN_OPS', 400);
    await waitFor(() => expect(screen.getByTestId('mesh-error')).toHaveTextContent('invalid_pagination'));
  });

  it('revoke: confirm flow succeeds and shows the audited notice', async () => {
    renderPage('ADMIN_OPS');
    await waitFor(() => expect(screen.getByTestId('mesh-revoke')).toBeInTheDocument());
    await userEvent.type(screen.getByTestId('revoke-owner'), 'owner-1');
    await userEvent.click(screen.getByRole('button', { name: 'Revoke' }));
    await userEvent.click(screen.getByTestId('revoke-confirm'));
    await waitFor(() => expect(screen.getByTestId('mesh-notice')).toHaveTextContent('owner-1'));
  });

  it('revoke: 404 mesh_key_not_found verbatim when the owner never registered', async () => {
    renderPage('ADMIN_OPS', LIST, 404);
    await waitFor(() => expect(screen.getByTestId('mesh-revoke')).toBeInTheDocument());
    await userEvent.type(screen.getByTestId('revoke-owner'), 'owner-1');
    await userEvent.click(screen.getByRole('button', { name: 'Revoke' }));
    await userEvent.click(screen.getByTestId('revoke-confirm'));
    await waitFor(() => expect(screen.getByTestId('mesh-error')).toHaveTextContent('mesh_key_not_found'));
  });
});
