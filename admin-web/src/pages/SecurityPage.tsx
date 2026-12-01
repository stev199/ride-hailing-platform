import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import type { ApiError, SecurityEvent, SecurityEventList, SecurityEventType, SecurityStatus } from '../api/types';
import { can, Perm } from '../rbac/permissions';
import { ForbiddenPerm } from './UsersPage';

/**
 * P9-4 security center (SECURITY_READ to view, SECURITY_WRITE to act) - spec
 * admin §security (fraud signals, login anomalies, GDPR-style requests):
 * - GET /v1/admin/security/events (newest first) with OPEN|RESOLVED status
 *   filter CHIPS + a type filter select (all six types; unknown filter = 400
 *   invalid_status / invalid_type, verbatim) and D49 offset pagination (limit
 *   1..500, server default 50).
 * - A row opens GET /v1/admin/security/events/{id} - the full event including
 *   the detail PII surface (device label / client IP / spike key / note). The
 *   event chain never carries these values (PII minimization); this detail read
 *   is the only admin surface for them.
 * - Resolve (SECURITY_WRITE, OPEN only): POST /{id}/resolve with a REQUIRED
 *   resolution (server 400 resolution_required / resolution_too_long; the client
 *   refuses an empty one first - the honest reports-page pattern); 409
 *   already_resolved verbatim (single-winner). Audited server-side.
 * - GDPR delete fulfillment (SECURITY_WRITE, DATA_DELETE_REQUEST + OPEN only):
 *   POST /{id}/fulfill-delete is a REAL account deletion (DELETED + every
 *   session revoked + audited) - double-confirmed client-side (this is the one
 *   destructive button on the page); the event resolves as "account_deleted".
 *   409 not_a_delete_request / 403 self_delete_forbidden / 404 user_not_found /
 *   409 already_resolved, verbatim.
 * - Doc re-check creation (SECURITY_WRITE): POST /v1/admin/security/doc-rechecks
 *   {userId, note?} - queues a DOC_RECHECK follow-up; the re-review itself stays
 *   the P6-1 VERIFIER flow (the form says so); 400 user_not_found verbatim.
 * - RESOLVED rows offer no actions.
 */
const STATUS_FILTERS = ['OPEN', 'RESOLVED'] as const;

const TYPE_FILTERS: SecurityEventType[] = [
  'NEW_DEVICE',
  'NEW_IP',
  'FAILED_LOGIN_SPIKE',
  'DOC_RECHECK',
  'DATA_EXPORT_REQUEST',
  'DATA_DELETE_REQUEST',
];

const PAGE_SIZE = 25;

/** Client-side resolve validation codes (mirrors the documented server value-level codes). */
const RESOLUTION_REQUIRED = 'resolution_required';

function formatDate(epochSec: number): string {
  return new Date(epochSec * 1000).toISOString();
}

export default function SecurityPage() {
  const { user: me, api } = useAuth();
  const { t } = useTranslation();
  const [events, setEvents] = useState<SecurityEvent[]>([]);
  const [status, setStatus] = useState<SecurityStatus | ''>('');
  const [type, setType] = useState<SecurityEventType | ''>('');
  const [offset, setOffset] = useState(0);
  const [error, setError] = useState<ApiError | null>(null);
  const [busy, setBusy] = useState(false);
  const [loadedOnce, setLoadedOnce] = useState(false);
  const [detail, setDetail] = useState<SecurityEvent | null>(null);
  const [detailBusy, setDetailBusy] = useState(false);
  const [resolution, setResolution] = useState('');
  const [acting, setActing] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [recheckUser, setRecheckUser] = useState('');
  const [recheckNote, setRecheckNote] = useState('');

  const canRead = !!me && can(me.role, Perm.SECURITY_READ);
  const canWrite = !!me && can(me.role, Perm.SECURITY_WRITE);

  const load = useCallback(async () => {
    if (!canRead) return;
    setBusy(true);
    setError(null);
    try {
      const res: SecurityEventList = await api.listSecurityEvents(status, type, PAGE_SIZE, offset);
      setEvents(res.events);
      setLoadedOnce(true);
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setBusy(false);
    }
  }, [api, canRead, offset, status, type]);

  useEffect(() => {
    void load();
  }, [load]);

  if (!me) return null;
  if (!canRead) return <ForbiddenPerm perm="SECURITY_READ" />;

  const openDetail = async (id: string) => {
    setDetailBusy(true);
    setError(null);
    setNotice(null);
    setResolution('');
    setConfirmDelete(false);
    try {
      setDetail(await api.getSecurityEvent(id));
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setDetailBusy(false);
    }
  };

  const resolveEvent = async (id: string) => {
    const why = resolution.trim();
    if (!why) {
      setError({ code: RESOLUTION_REQUIRED, message: t('security.invalidResolution'), traceId: null });
      return;
    }
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const resolved = await api.resolveSecurityEvent(id, why);
      setDetail(resolved);
      setResolution('');
      setNotice(t('security.resolved', { id: resolved.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  const fulfillDelete = async (id: string) => {
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const deleted = await api.fulfillPrivacyDelete(id);
      setDetail(deleted);
      setConfirmDelete(false);
      setNotice(t('security.fulfilled', { id: deleted.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  const submitRecheck = async () => {
    const uid = recheckUser.trim();
    if (!uid) {
      setError({ code: 'user_not_found', message: t('security.recheckUserRequired'), traceId: null });
      return;
    }
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const created = await api.createDocRecheck(uid, recheckNote.trim());
      setRecheckUser('');
      setRecheckNote('');
      setNotice(t('security.recheckCreated', { id: created.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  const isDeleteRequest = detail?.type === 'DATA_DELETE_REQUEST';

  return (
    <div>
      <h1 className="page-title">{t('security.title')}</h1>
      {error && (
        <div className="error-banner" data-testid="security-error">
          {error.code}: {error.message}
        </div>
      )}
      {notice && (
        <div className="card" role="status" data-testid="security-notice">
          {notice}
        </div>
      )}
      <div className="search-row" role="group" aria-label={t('security.statusFilter')}>
        <button
          onClick={() => {
            setStatus('');
            setOffset(0);
          }}
          data-testid="security-filter-all"
        >
          {t('security.allStatuses')}
        </button>
        {STATUS_FILTERS.map((s) => (
          <button
            key={s}
            onClick={() => {
              setStatus(s);
              setOffset(0);
            }}
            data-testid={`security-filter-${s.toLowerCase()}`}
          >
            {s}
          </button>
        ))}
        <select
          aria-label={t('security.typeFilter')}
          value={type}
          onChange={(e) => {
            setType(e.target.value as SecurityEventType | '');
            setOffset(0);
          }}
          data-testid="security-type-select"
        >
          <option value="">{t('security.allTypes')}</option>
          {TYPE_FILTERS.map((tp) => (
            <option key={tp} value={tp}>
              {tp}
            </option>
          ))}
        </select>
        {busy && <span className="muted">{t('security.loading')}</span>}
      </div>
      {loadedOnce && (
        <table className="data" aria-label={t('security.title')} data-testid="security-table">
          <thead>
            <tr>
              <th>{t('security.id')}</th>
              <th>{t('security.type')}</th>
              <th>{t('security.status')}</th>
              <th>{t('security.user')}</th>
              <th>{t('security.detail')}</th>
              <th>{t('security.created')}</th>
            </tr>
          </thead>
          <tbody>
            {events.map((e) => (
              <tr
                key={e.id}
                onClick={() => void openDetail(e.id)}
                style={{ cursor: 'pointer' }}
                data-testid={`security-row-${e.id}`}
              >
                <td className="mono">{e.id.slice(0, 8)}…</td>
                <td>
                  <span className="badge">{e.type}</span>
                </td>
                <td>{e.status}</td>
                <td className="mono">{e.userId ? `${e.userId.slice(0, 8)}…` : '—'}</td>
                <td className="mono">{e.detail ?? '—'}</td>
                <td>{formatDate(e.createdAtEpochSec)}</td>
              </tr>
            ))}
            {events.length === 0 && (
              <tr>
                <td colSpan={6} className="muted" data-testid="security-empty">
                  {t('security.empty')}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      )}
      <div className="search-row">
        <button
          onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}
          disabled={offset === 0}
          data-testid="security-prev"
        >
          {t('security.prev')}
        </button>
        <span className="muted" data-testid="security-offset">
          {offset}
        </span>
        <button
          onClick={() => setOffset(offset + PAGE_SIZE)}
          disabled={events.length < PAGE_SIZE}
          data-testid="security-next"
        >
          {t('security.next')}
        </button>
      </div>
      {(detail || detailBusy) && (
        <div className="card" role="dialog" aria-label={t('security.detailTitle')} data-testid="security-detail">
          {detailBusy && <p className="muted">{t('security.loading')}</p>}
          {detail && (
            <>
              <h2 style={{ marginTop: 0, fontSize: 14 }} data-testid="security-detail-title">
                {detail.id} · {detail.type} · {detail.status}
              </h2>
              <p className="muted" data-testid="security-detail-meta">
                {t('security.user')}: <span className="mono">{detail.userId ?? '—'}</span> ·{' '}
                {t('security.created')}: {formatDate(detail.createdAtEpochSec)}
                {detail.resolvedAtEpochSec != null && (
                  <>
                    {' · '}
                    {t('security.resolvedAt')}: {formatDate(detail.resolvedAtEpochSec)}
                  </>
                )}
              </p>
              {detail.detail != null && (
                <p data-testid="security-detail-detail">
                  {t('security.detail')}: <span className="mono">{detail.detail}</span>
                </p>
              )}
              <p className="muted" data-testid="security-detail-resolution">
                {t('security.resolutionLabel')}: {detail.resolution ?? '—'}
              </p>
              <button onClick={() => setDetail(null)} data-testid="security-detail-close">
                {t('security.close')}
              </button>
              {canWrite && detail.status === 'OPEN' && (
                <div style={{ marginTop: 12 }}>
                  <label htmlFor="security-resolution-input" className="muted">
                    {t('security.resolutionTextarea')}
                  </label>
                  <textarea
                    id="security-resolution-input"
                    aria-label={t('security.resolutionTextarea')}
                    placeholder={t('security.resolutionPlaceholder')}
                    value={resolution}
                    onChange={(e) => setResolution(e.target.value)}
                    rows={3}
                    style={{ width: '100%' }}
                    data-testid="security-resolution-input"
                  />
                  <button
                    onClick={() => void resolveEvent(detail.id)}
                    disabled={acting}
                    style={{ marginTop: 8 }}
                    data-testid={`security-resolve-${detail.id}`}
                  >
                    {t('security.resolve')}
                  </button>
                </div>
              )}
              {canWrite && isDeleteRequest && detail.status === 'OPEN' && (
                <div style={{ marginTop: 12 }} data-testid="security-fulfill-section">
                  <p className="muted" style={{ fontSize: 12 }}>
                    {t('security.fulfillWarning')}
                  </p>
                  {!confirmDelete ? (
                    <button
                      onClick={() => setConfirmDelete(true)}
                      disabled={acting}
                      data-testid={`security-fulfill-arm-${detail.id}`}
                    >
                      {t('security.fulfillArm')}
                    </button>
                  ) : (
                    <>
                      <button
                        onClick={() => void fulfillDelete(detail.id)}
                        disabled={acting}
                        data-testid={`security-fulfill-confirm-${detail.id}`}
                      >
                        {t('security.fulfillConfirm')}
                      </button>
                      <button
                        onClick={() => setConfirmDelete(false)}
                        disabled={acting}
                        style={{ marginLeft: 8 }}
                        data-testid="security-fulfill-cancel"
                      >
                        {t('security.cancel')}
                      </button>
                    </>
                  )}
                </div>
              )}
            </>
          )}
        </div>
      )}
      {canWrite && (
        <div className="card" style={{ marginTop: 16 }} data-testid="security-recheck-form">
          <h2 style={{ marginTop: 0, fontSize: 14 }}>{t('security.recheckTitle')}</h2>
          <p className="muted" style={{ fontSize: 12 }}>
            {t('security.recheckNote')}
          </p>
          <label htmlFor="security-recheck-user" className="muted">
            {t('security.recheckUser')}
          </label>
          <input
            id="security-recheck-user"
            value={recheckUser}
            onChange={(e) => setRecheckUser(e.target.value)}
            data-testid="security-recheck-user-input"
          />
          <label htmlFor="security-recheck-note" className="muted">
            {t('security.recheckNoteLabel')}
          </label>
          <input
            id="security-recheck-note"
            value={recheckNote}
            onChange={(e) => setRecheckNote(e.target.value)}
            data-testid="security-recheck-note-input"
          />
          <button
            onClick={() => void submitRecheck()}
            disabled={acting}
            style={{ marginTop: 8 }}
            data-testid="security-recheck-submit"
          >
            {t('security.recheckSubmit')}
          </button>
        </div>
      )}
    </div>
  );
}
