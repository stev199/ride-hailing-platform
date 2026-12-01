import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import type { AnalyticsSummary, ApiError } from '../api/types';
import { can, Perm } from '../rbac/permissions';
import { ForbiddenPerm } from './UsersPage';

/**
 * P9-3 admin analytics (ANALYTICS_READ - super+ops+finance+readonly; support/
 * verifier never see the nav entry, the route 403s verbatim anyway) - the web
 * half of the V20 SQL views (spec admin §analytics):
 * - GET /v1/admin/analytics/summary?days=N with a window picker (1..90, default
 *   7; 400 invalid_window rendered VERBATIM). No paid chart services - the
 *   rides-daily chart is plain divs scaled to the max, everything else is tables.
 * - Revenue = CREDIT legs into the platform fee wallet grouped by ledger
 *   ref_type (commission, cancel fees, refunds, admin credits - tips are
 *   commission-free rider->driver legs and honestly absent).
 * - CSV export is CLIENT-side (rides-daily + revenue sections, one file) - no
 *   server export endpoint exists, and the export must not pretend otherwise.
 * - Day/week buckets are UTC (server-side date_trunc); the UI does not localize
 *   buckets (v1 honesty, documented in openapi).
 */

const DAY_CHOICES = [1, 7, 14, 30, 90];

function formatMinor(minor: number): string {
  // Amounts are minor units; the currency rides the ledger rows (EUR on the seed
  // data). The summary carries no currency field - the honest display keeps the
  // raw minor value (no fabricated formatting).
  return minor.toLocaleString('en-US');
}

function ratePercent(rate: number): string {
  return `${(rate * 100).toFixed(1)}%`;
}

function csvEscape(value: string): string {
  return /[",\n]/.test(value) ? `"${value.replace(/"/g, '""')}"` : value;
}

function downloadCsv(summary: AnalyticsSummary): void {
  const lines: string[] = [];
  lines.push('# rides-daily');
  lines.push('day,rides,completed,cancelled');
  for (const r of summary.ridesDaily) lines.push(`${csvEscape(r.day)},${r.rides},${r.completed},${r.cancelled}`);
  lines.push('');
  lines.push('# revenue-by-ref-type');
  lines.push('refType,creditedMinor,transactions');
  for (const r of summary.revenueByRefType) {
    lines.push(`${csvEscape(r.refType)},${r.creditedMinor},${r.transactions}`);
  }
  lines.push('');
  lines.push('# rides-per-driver');
  lines.push('driverId,rides');
  for (const r of summary.ridesPerDriver) lines.push(`${csvEscape(r.driverId)},${r.rides}`);
  const blob = new Blob([lines.join('\n')], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `analytics-summary-${summary.days}d.csv`;
  a.click();
  URL.revokeObjectURL(url);
}

export default function AnalyticsPage() {
  const { user: me, api } = useAuth();
  const { t } = useTranslation();
  const [days, setDays] = useState(7);
  const [summary, setSummary] = useState<AnalyticsSummary | null>(null);
  const [error, setError] = useState<ApiError | null>(null);
  const [busy, setBusy] = useState(false);

  const canRead = !!me && can(me.role, Perm.ANALYTICS_READ);

  const load = useCallback(async () => {
    if (!canRead) return;
    setBusy(true);
    setError(null);
    try {
      setSummary(await api.getAnalyticsSummary(days));
      setError(null);
    } catch (err) {
      setError(err as ApiError);
      setSummary(null);
    } finally {
      setBusy(false);
    }
  }, [api, canRead, days]);

  useEffect(() => {
    void load();
  }, [load]);

  if (!me) return null;
  if (!canRead) return <ForbiddenPerm perm="ANALYTICS_READ" />;

  const maxDaily = summary ? Math.max(1, ...summary.ridesDaily.map((r) => r.rides)) : 1;

  return (
    <section className="page">
      <h1>{t('analytics.title')}</h1>
      <p className="muted">{t('analytics.subtitle')}</p>

      <div className="toolbar" style={{ display: 'flex', gap: 8, alignItems: 'center', marginBottom: 12 }}>
        <label htmlFor="analytics-days">{t('analytics.windowLabel')}</label>
        <select
          id="analytics-days"
          data-testid="analytics-days"
          value={days}
          onChange={(e) => setDays(Number(e.target.value))}
        >
          {DAY_CHOICES.map((d) => (
            <option key={d} value={d}>{d}</option>
          ))}
        </select>
        <button data-testid="analytics-reload" onClick={() => void load()} disabled={busy}>
          {t('analytics.reload')}
        </button>
        {summary && (
          <button data-testid="analytics-csv" onClick={() => downloadCsv(summary)} disabled={busy}>
            {t('analytics.exportCsv')}
          </button>
        )}
        {busy && <span data-testid="analytics-busy">{t('analytics.loading')}</span>}
      </div>

      {error && (
        <p className="error" data-testid="analytics-error" role="alert">
          {error.code}: {error.message}
        </p>
      )}

      {summary && (
        <div data-testid="analytics-summary">
          <p className="muted" data-testid="analytics-generated">
            {t('analytics.generatedAt', { sec: summary.generatedAtEpochSec })}
          </p>

          <div style={{ display: 'flex', gap: 16, marginBottom: 16 }}>
            <div className="card" data-testid="analytics-active">
              <strong>{summary.activeRiders}</strong> {t('analytics.activeRiders')}
            </div>
            <div className="card">
              <strong>{summary.activeDrivers}</strong> {t('analytics.activeDrivers')}
            </div>
          </div>

          <h2>{t('analytics.ridesDaily')}</h2>
          {summary.ridesDaily.length === 0 ? (
            <p className="muted" data-testid="analytics-daily-empty">{t('analytics.empty')}</p>
          ) : (
            <div data-testid="analytics-daily-bars" style={{ display: 'flex', alignItems: 'flex-end', gap: 6, height: 120 }}>
              {summary.ridesDaily.map((row) => (
                <div
                  key={row.day}
                  data-testid={`analytics-daily-${row.day}`}
                  title={`${row.day}: ${row.rides}`}
                  style={{
                    width: 28,
                    height: `${Math.round((row.rides / maxDaily) * 100)}%`,
                    minHeight: 4,
                    background: 'var(--accent, #2563eb)',
                    display: 'flex',
                    alignItems: 'flex-end',
                    justifyContent: 'center',
                    color: '#fff',
                    fontSize: 10,
                  }}
                >
                  {row.rides}
                </div>
              ))}
            </div>
          )}
          <table data-testid="analytics-daily-table">
            <thead>
              <tr>
                <th>{t('analytics.day')}</th>
                <th>{t('analytics.rides')}</th>
                <th>{t('analytics.completed')}</th>
                <th>{t('analytics.cancelled')}</th>
              </tr>
            </thead>
            <tbody>
              {summary.ridesDaily.map((row) => (
                <tr key={row.day} data-testid={`analytics-daily-row-${row.day}`}>
                  <td>{row.day}</td>
                  <td>{row.rides}</td>
                  <td>{row.completed}</td>
                  <td>{row.cancelled}</td>
                </tr>
              ))}
            </tbody>
          </table>

          <h2>{t('analytics.ridesWeekly')}</h2>
          <table data-testid="analytics-weekly-table">
            <thead>
              <tr>
                <th>{t('analytics.week')}</th>
                <th>{t('analytics.rides')}</th>
              </tr>
            </thead>
            <tbody>
              {summary.ridesWeekly.map((row) => (
                <tr key={row.week}>
                  <td>{row.week}</td>
                  <td>{row.rides}</td>
                </tr>
              ))}
            </tbody>
          </table>

          <h2>{t('analytics.statusRates')}</h2>
          {summary.statusRates.length === 0 ? (
            <p className="muted">{t('analytics.empty')}</p>
          ) : (
            <table data-testid="analytics-status-table">
              <thead>
                <tr>
                  <th>{t('analytics.status')}</th>
                  <th>{t('analytics.count')}</th>
                  <th>{t('analytics.rate')}</th>
                </tr>
              </thead>
              <tbody>
                {summary.statusRates.map((row) => (
                  <tr key={row.status} data-testid={`analytics-status-${row.status}`}>
                    <td>{row.status}</td>
                    <td>{row.count}</td>
                    <td>{ratePercent(row.rate)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          <h2>{t('analytics.revenue')}</h2>
          {summary.revenueByRefType.length === 0 ? (
            <p className="muted">{t('analytics.revenueEmpty')}</p>
          ) : (
            <table data-testid="analytics-revenue-table">
              <thead>
                <tr>
                  <th>{t('analytics.refType')}</th>
                  <th>{t('analytics.creditedMinor')}</th>
                  <th>{t('analytics.transactions')}</th>
                </tr>
              </thead>
              <tbody>
                {summary.revenueByRefType.map((row) => (
                  <tr key={row.refType} data-testid={`analytics-revenue-${row.refType}`}>
                    <td>{row.refType}</td>
                    <td>{formatMinor(row.creditedMinor)}</td>
                    <td>{row.transactions}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          <h2>{t('analytics.ridesPerDriver')}</h2>
          {summary.ridesPerDriver.length === 0 ? (
            <p className="muted">{t('analytics.empty')}</p>
          ) : (
            <table data-testid="analytics-drivers-table">
              <thead>
                <tr>
                  <th>{t('analytics.driverId')}</th>
                  <th>{t('analytics.rides')}</th>
                </tr>
              </thead>
              <tbody>
                {summary.ridesPerDriver.map((row) => (
                  <tr key={row.driverId}>
                    <td>{row.driverId.slice(0, 8)}</td>
                    <td>{row.rides}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {!summary.ridesDaily.length && <p className="muted">{t('analytics.empty')}</p>}
        </div>
      )}
    </section>
  );
}
