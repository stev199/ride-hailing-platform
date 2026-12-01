import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { ApiError } from '../api/types';
import { useAuth } from '../auth/AuthContext';
import type { MeshGatewayCall, MeshGatewayCallList } from '../api/types';
import { can, Perm } from '../rbac/permissions';
import { ForbiddenPerm } from './UsersPage';

/**
 * Part C Stage 5: the admin mesh surface (MESH_READ to view, MESH_ADMIN to
 * revoke). Spec Stage 5 admin tables: one row per accepted gateway call -
 * origin channel (mesh:direct | mesh:gateway_relay), gateway id, hop count,
 * the ordered breadcrumb path, and the ride it created. D49 offset pagination
 * (limit 1..500, server default 25; invalid pagination = 400 verbatim).
 *
 * PRIVACY (spec: "aggregate only, never per-rider data" applies to the DRIVERS'
 * on-screen surface; the ADMIN tables are the spec's own admin-only mesh
 * tables) - the call rows carry NO rider identity: the rider id lives only in
 * the ride itself. The revoke action (MESH_ADMIN, audited mesh_key_revoked
 * server-side) therefore takes the OWNER ID explicitly (the operator gets it
 * from the users/trip surfaces - USERS_READ is held by every MESH holder):
 * subsequent gateway envelopes signed by that owner are rejected with
 * signature_or_key_invalid. Double-confirmed client-side (a security action);
 * 404 mesh_key_not_found / 403 verbatim.
 */
const LIMIT = 25;

export default function MeshPage() {
  const { t } = useTranslation();
  const { user: me, api } = useAuth();
  const canRead = !!me && can(me.role, Perm.MESH_READ);
  const canAdmin = !!me && can(me.role, Perm.MESH_ADMIN);

  const [rows, setRows] = useState<MeshGatewayCall[]>([]);
  const [loaded, setLoaded] = useState(false);
  const [offset, setOffset] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ApiError | null>(null);
  const [expanded, setExpanded] = useState<string | null>(null);

  const load = useCallback(async (off: number) => {
    setBusy(true);
    setError(null);
    try {
      const list: MeshGatewayCallList = await api.listMeshGatewayCalls(LIMIT, off);
      setRows(list.items);
      setLoaded(true);
    } catch (e) {
      setError(e as ApiError);
    } finally {
      setBusy(false);
    }
  }, []);

  useEffect(() => {
    if (canRead) void load(offset);
  }, [canRead, load, offset]);

  if (!canRead) return <ForbiddenPerm perm="MESH_READ" />;

  return (
    <section aria-labelledby="mesh-title">
      <h1 id="mesh-title">{t('mesh.title')}</h1>
      <p className="muted">{t('mesh.subtitle')}</p>

      {error && (
        <p role="alert" data-testid="mesh-error">
          {error.code}: {error.message}
        </p>
      )}

      {loaded && rows.length === 0 && <p>{t('mesh.empty')}</p>}

      {rows.length > 0 && (
        <table data-testid="mesh-table">
          <caption className="srOnly">{t('mesh.title')}</caption>
          <thead>
            <tr>
              <th scope="col">{t('mesh.colChannel')}</th>
              <th scope="col">{t('mesh.colGateway')}</th>
              <th scope="col">{t('mesh.colHops')}</th>
              <th scope="col">{t('mesh.colRide')}</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.id}>
                <td data-testid="mesh-channel">
                  {t(`mesh.channel.${r.originChannel === 'mesh:gateway_relay' ? 'relay' : 'direct'}`)}
                </td>
                <td>
                  <button
                    type="button"
                    onClick={() => setExpanded(expanded === r.id ? null : r.id)}
                    aria-expanded={expanded === r.id}
                    data-testid="mesh-path-toggle"
                  >
                    {r.gatewayId}
                  </button>
                </td>
                <td data-testid="mesh-hopcount">{r.hopCount}</td>
                <td>{r.rideId ?? '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {expanded && (
        <div data-testid="mesh-path">
          <h2>{t('mesh.pathTitle')}</h2>
          <ol>
            {(rows.find((r) => r.id === expanded)?.path ?? []).map((hop, i) => (
              <li key={`${hop}-${i}`}>{hop}</li>
            ))}
          </ol>
          <p className="muted">{t('mesh.pathPrivacy')}</p>
        </div>
      )}

      <nav aria-label={t('mesh.title')} className="pager">
        <button type="button" disabled={offset === 0 || busy} onClick={() => setOffset(Math.max(0, offset - LIMIT))}>
          {t('mesh.prev')}
        </button>
        <button type="button" disabled={rows.length < LIMIT || busy} onClick={() => setOffset(offset + LIMIT)}>
          {t('mesh.next')}
        </button>
      </nav>

      {canAdmin && <RevokeSection busy={busy} setBusy={setBusy} setError={setError} />}
    </section>
  );
}

/** MESH_ADMIN revoke form - the owner id comes from the users/trip surfaces. */
function RevokeSection({
  busy,
  setBusy,
  setError,
}: {
  busy: boolean;
  setBusy: (v: boolean) => void;
  setError: (v: ApiError | null) => void;
}) {
  const { t } = useTranslation();
  const { api } = useAuth();
  const [ownerId, setOwnerId] = useState('');
  const [confirming, setConfirming] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [revokeError, setRevokeError] = useState<ApiError | null>(null);

  const revoke = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.revokeMeshKey(ownerId.trim());
      setNotice(t('mesh.revokeDone', { ownerId: ownerId.trim() }));
      setOwnerId('');
      setConfirming(false);
    } catch (e) {
      // Server errors verbatim (mesh_key_not_found / forbidden / ...).
      setRevokeError(e as ApiError);
    } finally {
      setBusy(false);
    }
  };

  return (
    <section aria-labelledby="mesh-revoke-title" data-testid="mesh-revoke">
      <h2 id="mesh-revoke-title">{t('mesh.revokeTitle')}</h2>
      {notice && (
        <p role="status" data-testid="mesh-notice">
          {notice}
        </p>
      )}
      {revokeError && (
        <p role="alert" data-testid="mesh-error">
          {revokeError.code}: {revokeError.message}
        </p>
      )}
      <label>
        {t('mesh.revokeOwnerLabel')}
        <input
          data-testid="revoke-owner"
          value={ownerId}
          onChange={(e) => setOwnerId(e.target.value)}
          placeholder="user-uuid"
        />
      </label>
      {!confirming ? (
        <button type="button" disabled={busy || ownerId.trim().length === 0} onClick={() => setConfirming(true)}>
          {t('mesh.revoke')}
        </button>
      ) : (
        <>
          <p>{t('mesh.revokeBody')}</p>
          <button type="button" disabled={busy} data-testid="revoke-confirm" onClick={() => void revoke()}>
            {t('mesh.revokeConfirm')}
          </button>
          <button type="button" onClick={() => setConfirming(false)}>
            {t('mesh.cancel')}
          </button>
        </>
      )}
    </section>
  );
}
