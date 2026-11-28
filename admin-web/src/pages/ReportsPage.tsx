import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import type { AdminReport, AdminReportList, ApiError, ReportStatus } from '../api/types';
import { can, Perm } from '../rbac/permissions';
import { ForbiddenPerm } from './UsersPage';

/**
 * P8-2 ride-report support queue (REPORTS_READ to view, REPORTS_WRITE to act):
 * - GET /v1/admin/reports (newest first) with OPEN|RESOLVED status filter CHIPS and
 *   D49 offset pagination (limit 1..500, default 50 - unknown filter = 400
 *   invalid_status, verbatim).
 * - A row opens GET /v1/admin/reports/{id} - the full report plus the resolution
 *   metadata (resolution / resolvedBy / resolvedAt).
 * - Resolve (REPORTS_WRITE): POST /v1/admin/reports/{id}/resolve with a REQUIRED
 *   resolution (1..500 code points server-side; the client refuses an empty one
 *   client-side first - honest wallet-credit pattern). Single-winner: an
 *   already-resolved report answers 409 already_resolved, rendered VERBATIM
 *   (code: message, B-04 policy). Every resolve is audited server-side
 *   (event report.resolved).
 */
const REPORT_FILTERS = ['OPEN', 'RESOLVED'] as const;

const PAGE_SIZE = 25;

/** Client-side resolve validation codes (mirrors the documented server value-level codes). */
const RESOLUTION_REQUIRED = 'resolution_required';

function formatDate(epochSec: number): string {
  return new Date(epochSec * 1000).toISOString();
}

export default function ReportsPage() {
  const { user: me, api } = useAuth();
  const { t } = useTranslation();
  const [reports, setReports] = useState<AdminReport[]>([]);
  const [status, setStatus] = useState<ReportStatus | ''>('');
  const [offset, setOffset] = useState(0);
  const [error, setError] = useState<ApiError | null>(null);
  const [busy, setBusy] = useState(false);
  const [loadedOnce, setLoadedOnce] = useState(false);
  const [detail, setDetail] = useState<AdminReport | null>(null);
  const [detailBusy, setDetailBusy] = useState(false);
  const [resolution, setResolution] = useState('');
  const [resolving, setResolving] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const canRead = !!me && can(me.role, Perm.REPORTS_READ);
  const canResolve = !!me && can(me.role, Perm.REPORTS_WRITE);

  const load = useCallback(async () => {
    if (!canRead) return;
    setBusy(true);
    setError(null);
    try {
      const res: AdminReportList = await api.listReports(status, PAGE_SIZE, offset);
      setReports(res.reports);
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
  if (!canRead) return <ForbiddenPerm perm="REPORTS_READ" />;

  const openDetail = async (id: string) => {
    setDetailBusy(true);
    setError(null);
    setNotice(null);
    setResolution('');
    try {
      setDetail(await api.getReport(id));
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setDetailBusy(false);
    }
  };

  const resolveReport = async (id: string) => {
    const why = resolution.trim();
    if (!why) {
      setError({ code: RESOLUTION_REQUIRED, message: t('reports.invalidResolution'), traceId: null });
      return;
    }
    setResolving(true);
    setError(null);
    setNotice(null);
    try {
      const resolved = await api.resolveReport(id, why);
      setDetail(resolved);
      setResolution('');
      setNotice(t('reports.resolved', { id: resolved.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setResolving(false);
    }
  };

  return (
    <div>
      <h1 className="page-title">{t('reports.title')}</h1>
      {error && (
        <div className="error-banner" data-testid="reports-error">
          {error.code}: {error.message}
        </div>
      )}
      {notice && (
        <div className="card" role="status" data-testid="reports-notice">
          {notice}
        </div>
      )}
      <div className="search-row" role="group" aria-label={t('reports.statusFilter')}>
        <button
          onClick={() => {
            setStatus('');
            setOffset(0);
          }}
          data-testid="reports-filter-all"
        >
          {t('reports.allStatuses')}
        </button>
        {REPORT_FILTERS.map((s) => (
          <button
            key={s}
            onClick={() => {
              setStatus(s);
              setOffset(0);
            }}
            data-testid={`reports-filter-${s.toLowerCase()}`}
          >
            {s}
          </button>
        ))}
        {busy && <span className="muted">{t('reports.loading')}</span>}
      </div>
      {loadedOnce && (
        <table className="data" aria-label={t('reports.title')} data-testid="reports-table">
          <thead>
            <tr>
              <th>{t('reports.id')}</th>
              <th>{t('reports.category')}</th>
              <th>{t('reports.status')}</th>
              <th>{t('reports.description')}</th>
              <th>{t('reports.ride')}</th>
              <th>{t('reports.reporter')}</th>
              <th>{t('reports.created')}</th>
            </tr>
          </thead>
          <tbody>
            {reports.map((r) => (
              <tr
                key={r.id}
                onClick={() => void openDetail(r.id)}
                style={{ cursor: 'pointer' }}
                data-testid={`reports-row-${r.id}`}
              >
                <td className="mono">{r.id.slice(0, 8)}…</td>
                <td>
                  <span className="badge">{r.category}</span>
                </td>
                <td>{r.status}</td>
                <td>{r.description.length > 60 ? `${r.description.slice(0, 60)}…` : r.description}</td>
                <td className="mono">{r.rideId.slice(0, 8)}…</td>
                <td className="mono">{r.reporterId.slice(0, 8)}…</td>
                <td>{formatDate(r.createdAtEpochSec)}</td>
              </tr>
            ))}
            {reports.length === 0 && (
              <tr>
                <td colSpan={7} className="muted" data-testid="reports-empty">
                  {t('reports.empty')}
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
          data-testid="reports-prev"
        >
          {t('reports.prev')}
        </button>
        <span className="muted" data-testid="reports-offset">
          {offset}
        </span>
        <button
          onClick={() => setOffset(offset + PAGE_SIZE)}
          disabled={reports.length < PAGE_SIZE}
          data-testid="reports-next"
        >
          {t('reports.next')}
        </button>
      </div>
      {(detail || detailBusy) && (
        <div className="card" role="dialog" aria-label={t('reports.detailTitle')} data-testid="reports-detail">
          {detailBusy && <p className="muted">{t('reports.loading')}</p>}
          {detail && (
            <>
              <h2 style={{ marginTop: 0, fontSize: 14 }} data-testid="reports-detail-title">
                {detail.id} · {detail.category} · {detail.status}
              </h2>
              <p data-testid="reports-detail-description">{detail.description}</p>
              <p className="muted" data-testid="reports-detail-meta">
                {t('reports.ride')}: <span className="mono">{detail.rideId}</span> ·{' '}
                {t('reports.reporter')}: <span className="mono">{detail.reporterId}</span> ·{' '}
                {t('reports.created')}: {formatDate(detail.createdAtEpochSec)}
              </p>
              <p className="muted" data-testid="reports-detail-resolution">
                {t('reports.resolutionLabel')}: {detail.resolution ?? '—'}
                {detail.resolvedAtEpochSec != null && (
                  <>
                    {' · '}
                    {t('reports.resolvedAt')}: {formatDate(detail.resolvedAtEpochSec)}
                  </>
                )}
                {detail.resolvedBy != null && (
                  <>
                    {' · '}
                    {t('reports.resolvedBy')}: <span className="mono">{detail.resolvedBy}</span>
                  </>
                )}
              </p>
              <button onClick={() => setDetail(null)} data-testid="reports-detail-close">
                {t('reports.close')}
              </button>
              {canResolve && detail.status === 'OPEN' && (
                <div style={{ marginTop: 12 }}>
                  <label htmlFor="reports-resolution-input" className="muted">
                    {t('reports.resolutionTextarea')}
                  </label>
                  <textarea
                    id="reports-resolution-input"
                    aria-label={t('reports.resolutionTextarea')}
                    placeholder={t('reports.resolutionPlaceholder')}
                    value={resolution}
                    onChange={(e) => setResolution(e.target.value)}
                    rows={3}
                    style={{ width: '100%' }}
                    data-testid="reports-resolution-input"
                  />
                  <button
                    onClick={() => void resolveReport(detail.id)}
                    disabled={resolving}
                    style={{ marginTop: 8 }}
                    data-testid={`reports-resolve-${detail.id}`}
                  >
                    {t('reports.resolve')}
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
