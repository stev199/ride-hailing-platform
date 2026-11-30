import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import type { ApiError, SafetyIncident, SafetyIncidentList, SafetyStatus } from '../api/types';
import { can, Perm } from '../rbac/permissions';
import { ForbiddenPerm } from './UsersPage';

/**
 * P8-6 safety-incident queue (SAFETY_READ to view, SAFETY_WRITE to act) - the
 * admin half of the rider/driver SOS + check-in feature (spec admin §safety):
 * - GET /v1/admin/safety-incidents (newest first) with OPEN|ACK|RESOLVED status
 *   filter CHIPS and D49 offset pagination (limit 1..500, server default 50 -
 *   unknown filter = 400 invalid_status, verbatim).
 * - A row opens GET /v1/admin/safety-incidents/{id} - the full incident including
 *   the SOS-time emergency-contact SNAPSHOT. T-06 minimization: ride.sos and
 *   ride.checkin_* events carry only the contact COUNT, so this detail read is the
 *   ONLY place the contact PII (name/phone) is exposed.
 * - B-04 honesty: this self-hosted stack has no SMS/VoIP dispatch - the snapshot
 *   IS the notify surface; ops/support reach the contacts offline (the UI says so).
 * - Acknowledge (SAFETY_WRITE, OPEN only): POST /{id}/ack -> 409
 *   already_acknowledged on the single-winner guard, rendered VERBATIM.
 * - Resolve (SAFETY_WRITE, OPEN|ACK): POST /{id}/resolve with a REQUIRED resolution
 *   (server 400 resolution_required/resolution_too_long; the client refuses an
 *   empty one first - honest reports-page pattern); 409 already_resolved verbatim.
 *   Every ack/resolve is audited server-side (event safety.incident_*).
 *   RESOLVED rows offer no actions at all.
 */
const SAFETY_FILTERS = ['OPEN', 'ACK', 'RESOLVED'] as const;

const PAGE_SIZE = 25;

/** Client-side resolve validation codes (mirrors the documented server value-level codes). */
const RESOLUTION_REQUIRED = 'resolution_required';

function formatDate(epochSec: number): string {
  return new Date(epochSec * 1000).toISOString();
}

export default function SafetyPage() {
  const { user: me, api } = useAuth();
  const { t } = useTranslation();
  const [incidents, setIncidents] = useState<SafetyIncident[]>([]);
  const [status, setStatus] = useState<SafetyStatus | ''>('');
  const [offset, setOffset] = useState(0);
  const [error, setError] = useState<ApiError | null>(null);
  const [busy, setBusy] = useState(false);
  const [loadedOnce, setLoadedOnce] = useState(false);
  const [detail, setDetail] = useState<SafetyIncident | null>(null);
  const [detailBusy, setDetailBusy] = useState(false);
  const [resolution, setResolution] = useState('');
  const [acting, setActing] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const canRead = !!me && can(me.role, Perm.SAFETY_READ);
  const canWrite = !!me && can(me.role, Perm.SAFETY_WRITE);

  const load = useCallback(async () => {
    if (!canRead) return;
    setBusy(true);
    setError(null);
    try {
      const res: SafetyIncidentList = await api.listSafetyIncidents(status, PAGE_SIZE, offset);
      setIncidents(res.incidents);
      setLoadedOnce(true);
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setBusy(false);
    }
  }, [api, canRead, offset, status]);

  useEffect(() => {
    void load();
  }, [load]);

  if (!me) return null;
  if (!canRead) return <ForbiddenPerm perm="SAFETY_READ" />;

  const openDetail = async (id: string) => {
    setDetailBusy(true);
    setError(null);
    setNotice(null);
    setResolution('');
    try {
      setDetail(await api.getSafetyIncident(id));
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setDetailBusy(false);
    }
  };

  const ackIncident = async (id: string) => {
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const acked = await api.ackSafetyIncident(id);
      setDetail(acked);
      setNotice(t('safety.acked', { id: acked.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  const resolveIncident = async (id: string) => {
    const why = resolution.trim();
    if (!why) {
      setError({ code: RESOLUTION_REQUIRED, message: t('safety.invalidResolution'), traceId: null });
      return;
    }
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const resolved = await api.resolveSafetyIncident(id, why);
      setDetail(resolved);
      setResolution('');
      setNotice(t('safety.resolved', { id: resolved.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  return (
    <div>
      <h1 className="page-title">{t('safety.title')}</h1>
      {error && (
        <div className="error-banner" data-testid="safety-error">
          {error.code}: {error.message}
        </div>
      )}
      {notice && (
        <div className="card" role="status" data-testid="safety-notice">
          {notice}
        </div>
      )}
      <div className="search-row" role="group" aria-label={t('safety.statusFilter')}>
        <button
          onClick={() => {
            setStatus('');
            setOffset(0);
          }}
          data-testid="safety-filter-all"
        >
          {t('safety.allStatuses')}
        </button>
        {SAFETY_FILTERS.map((s) => (
          <button
            key={s}
            onClick={() => {
              setStatus(s);
              setOffset(0);
            }}
            data-testid={`safety-filter-${s.toLowerCase()}`}
          >
            {s}
          </button>
        ))}
        {busy && <span className="muted">{t('safety.loading')}</span>}
      </div>
      {loadedOnce && (
        <table className="data" aria-label={t('safety.title')} data-testid="safety-table">
          <thead>
            <tr>
              <th>{t('safety.id')}</th>
              <th>{t('safety.type')}</th>
              <th>{t('safety.status')}</th>
              <th>{t('safety.ride')}</th>
              <th>{t('safety.reporter')}</th>
              <th>{t('safety.created')}</th>
            </tr>
          </thead>
          <tbody>
            {incidents.map((i) => (
              <tr
                key={i.id}
                onClick={() => void openDetail(i.id)}
                style={{ cursor: 'pointer' }}
                data-testid={`safety-row-${i.id}`}
              >
                <td className="mono">{i.id.slice(0, 8)}…</td>
                <td>
                  <span className="badge">{i.type}</span>
                </td>
                <td>{i.status}</td>
                <td className="mono">{i.rideId.slice(0, 8)}…</td>
                <td className="mono">
                  {i.reporterId.slice(0, 8)}… · {i.reporterRole}
                </td>
                <td>{formatDate(i.createdAtEpochSec)}</td>
              </tr>
            ))}
            {incidents.length === 0 && (
              <tr>
                <td colSpan={6} className="muted" data-testid="safety-empty">
                  {t('safety.empty')}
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
          data-testid="safety-prev"
        >
          {t('safety.prev')}
        </button>
        <span className="muted" data-testid="safety-offset">
          {offset}
        </span>
        <button
          onClick={() => setOffset(offset + PAGE_SIZE)}
          disabled={incidents.length < PAGE_SIZE}
          data-testid="safety-next"
        >
          {t('safety.next')}
        </button>
      </div>
      {(detail || detailBusy) && (
        <div className="card" role="dialog" aria-label={t('safety.detailTitle')} data-testid="safety-detail">
          {detailBusy && <p className="muted">{t('safety.loading')}</p>}
          {detail && (
            <>
              <h2 style={{ marginTop: 0, fontSize: 14 }} data-testid="safety-detail-title">
                {detail.id} · {detail.type} · {detail.status}
              </h2>
              <p className="muted" data-testid="safety-detail-meta">
                {t('safety.ride')}: <span className="mono">{detail.rideId}</span> ·{' '}
                {t('safety.reporter')}: <span className="mono">{detail.reporterId}</span> (
                {detail.reporterRole}) · {t('safety.created')}: {formatDate(detail.createdAtEpochSec)}
              </p>
              {detail.note != null && (
                <p data-testid="safety-detail-note">
                  {t('safety.note')}: {detail.note}
                </p>
              )}
              <div data-testid="safety-detail-contacts">
                <p className="muted" style={{ marginBottom: 4 }}>
                  {t('safety.contactsTitle')}
                </p>
                {detail.contacts.length === 0 ? (
                  <p className="muted" data-testid="safety-contacts-empty">
                    {t('safety.contactsEmpty')}
                  </p>
                ) : (
                  <ul style={{ margin: '0 0 8px', paddingLeft: 20 }}>
                    {detail.contacts.map((c, idx) => (
                      <li key={`${c.name}-${idx}`} data-testid={`safety-contact-${idx}`}>
                        {t('safety.contactName')}: {c.name} · {t('safety.contactPhone')}: <span className="mono">{c.phone}</span>
                      </li>
                    ))}
                  </ul>
                )}
                {detail.contacts.length > 0 && (
                  <p className="muted" style={{ fontSize: 12 }}>
                    {t('safety.contactsSnapshotNote')}
                  </p>
                )}
              </div>
              <p className="muted" data-testid="safety-detail-resolution">
                {t('safety.resolutionLabel')}: {detail.resolution ?? '—'}
                {detail.ackedAtEpochSec != null && (
                  <>
                    {' · '}
                    {t('safety.ackedAt')}: {formatDate(detail.ackedAtEpochSec)}
                  </>
                )}
                {detail.resolvedAtEpochSec != null && (
                  <>
                    {' · '}
                    {t('safety.resolvedAt')}: {formatDate(detail.resolvedAtEpochSec)}
                  </>
                )}
              </p>
              <button onClick={() => setDetail(null)} data-testid="safety-detail-close">
                {t('safety.close')}
              </button>
              {canWrite && detail.status === 'OPEN' && (
                <button
                  onClick={() => void ackIncident(detail.id)}
                  disabled={acting}
                  style={{ marginLeft: 8 }}
                  data-testid={`safety-ack-${detail.id}`}
                >
                  {t('safety.ack')}
                </button>
              )}
              {canWrite && (detail.status === 'OPEN' || detail.status === 'ACK') && (
                <div style={{ marginTop: 12 }}>
                  <label htmlFor="safety-resolution-input" className="muted">
                    {t('safety.resolutionTextarea')}
                  </label>
                  <textarea
                    id="safety-resolution-input"
                    aria-label={t('safety.resolutionTextarea')}
                    placeholder={t('safety.resolutionPlaceholder')}
                    value={resolution}
                    onChange={(e) => setResolution(e.target.value)}
                    rows={3}
                    style={{ width: '100%' }}
                    data-testid="safety-resolution-input"
                  />
                  <button
                    onClick={() => void resolveIncident(detail.id)}
                    disabled={acting}
                    style={{ marginTop: 8 }}
                    data-testid={`safety-resolve-${detail.id}`}
                  >
                    {t('safety.resolve')}
                  </button>
                </div>
              )}
            </>
          )}
        </div>
      )}
    </div>
  );
}
