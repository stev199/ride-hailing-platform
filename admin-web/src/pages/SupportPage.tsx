import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuth } from '../auth/AuthContext';
import type { ApiError, SupportMessage, SupportStatus, SupportTicketDetail, SupportTicketList } from '../api/types';
import { can, Perm } from '../rbac/permissions';
import { ForbiddenPerm } from './UsersPage';

/**
 * P8-7 support inbox (SUPPORT_READ to view, SUPPORT_WRITE to act) - the admin
 * half of the rider/driver support tickets (spec admin §support):
 * - GET /v1/admin/support-tickets (newest first) with OPEN|ANSWERED|RESOLVED
 *   status filter CHIPS and D49 offset pagination (PAGE_SIZE 25, server default
 *   25 - unknown filter = 400 invalid_status, verbatim).
 * - SLA honesty: firstResponseDueAtEpochSec + firstResponseBreached arrive
 *   COMPUTED on every read (server derives them from created_at/first_response_at;
 *   nothing is stored) - an OPEN ticket past its 24h first-response window renders
 *   a BREACHED badge, an ANSWERED one shows the first-response time.
 * - A row opens GET /{id} - ticket + full thread (oldest first, role badges).
 * - Reply (SUPPORT_WRITE): POST /{id}/messages - the FIRST admin reply anchors
 *   the SLA (OPEN -> ANSWERED in the response); a participant reply later
 *   re-opens the ticket (the list reload shows it back in OPEN). 409
 *   ticket_resolved / 400 message_required / message_too_long VERBATIM.
 * - Resolve (SUPPORT_WRITE, OPEN|ANSWERED): POST /{id}/resolve with a REQUIRED
 *   resolution (the client refuses an empty one first - honest reports-page
 *   pattern; server 400 resolution_required/resolution_too_long); 409
 *   ticket_resolved verbatim. RESOLVED tickets offer no actions at all.
 */
const SUPPORT_FILTERS = ['OPEN', 'ANSWERED', 'RESOLVED'] as const;

const PAGE_SIZE = 25;

/** Client-side validation codes (mirrors the documented server value-level codes). */
const RESOLUTION_REQUIRED = 'resolution_required';
const MESSAGE_REQUIRED = 'message_required';

function formatDate(epochSec: number): string {
  return new Date(epochSec * 1000).toISOString();
}

export default function SupportPage() {
  const { user: me, api } = useAuth();
  const { t } = useTranslation();
  const [tickets, setTickets] = useState<SupportTicketList['tickets']>([]);
  const [status, setStatus] = useState<SupportStatus | ''>('');
  const [offset, setOffset] = useState(0);
  const [error, setError] = useState<ApiError | null>(null);
  const [busy, setBusy] = useState(false);
  const [loadedOnce, setLoadedOnce] = useState(false);
  const [detail, setDetail] = useState<SupportTicketDetail | null>(null);
  const [detailBusy, setDetailBusy] = useState(false);
  const [reply, setReply] = useState('');
  const [resolution, setResolution] = useState('');
  const [acting, setActing] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const canRead = !!me && can(me.role, Perm.SUPPORT_READ);
  const canWrite = !!me && can(me.role, Perm.SUPPORT_WRITE);

  const load = useCallback(async () => {
    if (!canRead) return;
    setBusy(true);
    setError(null);
    try {
      const res: SupportTicketList = await api.listSupportTickets(status, PAGE_SIZE, offset);
      setTickets(res.tickets);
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
  if (!canRead) return <ForbiddenPerm perm="SUPPORT_READ" />;

  const openDetail = async (id: string) => {
    setDetailBusy(true);
    setError(null);
    setNotice(null);
    setReply('');
    setResolution('');
    try {
      setDetail(await api.getSupportTicket(id));
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setDetailBusy(false);
    }
  };

  const sendReply = async (id: string) => {
    const body = reply.trim();
    if (!body) {
      setError({ code: MESSAGE_REQUIRED, message: t('support.invalidReply'), traceId: null });
      return;
    }
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const updated = await api.replySupportTicket(id, body);
      setDetail(updated);
      setReply('');
      setNotice(t('support.replied', { id: updated.ticket.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  const resolveTicket = async (id: string) => {
    const why = resolution.trim();
    if (!why) {
      setError({ code: RESOLUTION_REQUIRED, message: t('support.invalidResolution'), traceId: null });
      return;
    }
    setActing(true);
    setError(null);
    setNotice(null);
    try {
      const resolved = await api.resolveSupportTicket(id, why);
      setDetail(resolved);
      setResolution('');
      setNotice(t('support.resolved', { id: resolved.ticket.id.slice(0, 8) }));
      await load();
    } catch (err) {
      setError(err as ApiError);
    } finally {
      setActing(false);
    }
  };

  const threadItem = (m: SupportMessage, idx: number) => (
    <li key={m.id} style={{ marginBottom: 6 }} data-testid={`support-msg-${idx}`}>
      <span className="muted">
        {formatDate(m.createdAtEpochSec)} · <span className="badge">{m.senderRole}</span>{' '}
        <span className="mono">{m.senderId.slice(0, 8)}…</span>
      </span>
      <br />
      {m.body}
    </li>
  );

  return (
    <div>
      <h1 className="page-title">{t('support.title')}</h1>
      {error && (
        <div className="error-banner" data-testid="support-error">
          {error.code}: {error.message}
        </div>
      )}
      {notice && (
        <div className="card" role="status" data-testid="support-notice">
          {notice}
        </div>
      )}
      <div className="search-row" role="group" aria-label={t('support.statusFilter')}>
        <button
          onClick={() => {
            setStatus('');
            setOffset(0);
          }}
          data-testid="support-filter-all"
        >
          {t('support.allStatuses')}
        </button>
        {SUPPORT_FILTERS.map((s) => (
          <button
            key={s}
            onClick={() => {
              setStatus(s);
              setOffset(0);
            }}
            data-testid={`support-filter-${s.toLowerCase()}`}
          >
            {s}
          </button>
        ))}
        {busy && <span className="muted">{t('support.loading')}</span>}
      </div>
      {loadedOnce && (
        <table className="data" aria-label={t('support.title')} data-testid="support-table">
          <thead>
            <tr>
              <th>{t('support.id')}</th>
              <th>{t('support.category')}</th>
              <th>{t('support.subject')}</th>
              <th>{t('support.status')}</th>
              <th>{t('support.sla')}</th>
              <th>{t('support.creator')}</th>
              <th>{t('support.created')}</th>
            </tr>
          </thead>
          <tbody>
            {tickets.map((tk) => (
              <tr
                key={tk.id}
                onClick={() => void openDetail(tk.id)}
                style={{ cursor: 'pointer' }}
                data-testid={`support-row-${tk.id}`}
              >
                <td className="mono">{tk.id.slice(0, 8)}…</td>
                <td>
                  <span className="badge">{tk.category}</span>
                </td>
                <td>{tk.subject}</td>
                <td>{tk.status}</td>
                <td data-testid={`support-sla-${tk.id}`}>
                  {tk.firstResponseBreached && tk.status !== 'RESOLVED' ? (
                    <span className="badge">{t('support.slaBreached')}</span>
                  ) : tk.status === 'RESOLVED' ? (
                    <span className="muted">—</span>
                  ) : (
                    <span className="muted">{t('support.slaOk')}</span>
                  )}
                </td>
                <td className="mono">
                  {tk.creatorId.slice(0, 8)}… · {tk.creatorRole}
                </td>
                <td>{formatDate(tk.createdAtEpochSec)}</td>
              </tr>
            ))}
            {tickets.length === 0 && (
              <tr>
                <td colSpan={7} className="muted" data-testid="support-empty">
                  {t('support.empty')}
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
          data-testid="support-prev"
        >
          {t('support.prev')}
        </button>
        <span className="muted" data-testid="support-offset">
          {offset}
        </span>
        <button
          onClick={() => setOffset(offset + PAGE_SIZE)}
          disabled={tickets.length < PAGE_SIZE}
          data-testid="support-next"
        >
          {t('support.next')}
        </button>
      </div>
      {(detail || detailBusy) && (
        <div className="card" role="dialog" aria-label={t('support.detailTitle')} data-testid="support-detail">
          {detailBusy && <p className="muted">{t('support.loading')}</p>}
          {detail && (
            <>
              <h2 style={{ marginTop: 0, fontSize: 14 }} data-testid="support-detail-title">
                {detail.ticket.id} · {detail.ticket.category} · {detail.ticket.status}
              </h2>
              <p className="muted" data-testid="support-detail-meta">
                {t('support.creator')}: <span className="mono">{detail.ticket.creatorId}</span> (
                {detail.ticket.creatorRole})
                {detail.ticket.rideId != null && (
                  <>
                    {' · '}
                    {t('support.ride')}: <span className="mono">{detail.ticket.rideId}</span>
                  </>
                )}
                {' · '}
                {t('support.created')}: {formatDate(detail.ticket.createdAtEpochSec)}
              </p>
              <p data-testid="support-detail-subject">
                {t('support.subject')}: {detail.ticket.subject}
              </p>
              <p className="muted" data-testid="support-detail-sla">
                {t('support.slaDue')}: {formatDate(detail.ticket.firstResponseDueAtEpochSec)}
                {detail.ticket.firstResponseAtEpochSec != null && (
                  <>
                    {' · '}
                    {t('support.firstResponseAt')}: {formatDate(detail.ticket.firstResponseAtEpochSec)}
                  </>
                )}
                {detail.ticket.firstResponseBreached && detail.ticket.status !== 'RESOLVED' && (
                  <>
                    {' · '}
                    <strong>{t('support.slaBreached')}</strong>
                  </>
                )}
              </p>
              <div data-testid="support-thread">
                <p className="muted" style={{ marginBottom: 4 }}>
                  {t('support.threadTitle')}
                </p>
                <ul style={{ margin: '0 0 8px', paddingLeft: 20 }}>{detail.messages.map(threadItem)}</ul>
              </div>
              {canWrite && detail.ticket.status !== 'RESOLVED' && (
                <div style={{ marginTop: 8 }}>
                  <label htmlFor="support-reply-input" className="muted">
                    {t('support.replyLabel')}
                  </label>
                  <textarea
                    id="support-reply-input"
                    aria-label={t('support.replyLabel')}
                    placeholder={t('support.replyPlaceholder')}
                    value={reply}
                    onChange={(e) => setReply(e.target.value)}
                    rows={3}
                    style={{ width: '100%' }}
                    data-testid="support-reply-input"
                  />
                  <button
                    onClick={() => void sendReply(detail.ticket.id)}
                    disabled={acting}
                    style={{ marginTop: 8 }}
                    data-testid={`support-send-${detail.ticket.id}`}
                  >
                    {t('support.reply')}
                  </button>
                </div>
              )}
              <p className="muted" data-testid="support-detail-resolution">
                {t('support.resolutionLabel')}: {detail.ticket.resolution ?? '—'}
                {detail.ticket.resolvedAtEpochSec != null && (
                  <>
                    {' · '}
                    {t('support.resolvedAt')}: {formatDate(detail.ticket.resolvedAtEpochSec)}
                  </>
                )}
              </p>
              <button onClick={() => setDetail(null)} data-testid="support-detail-close">
                {t('support.close')}
              </button>
              {canWrite && detail.ticket.status !== 'RESOLVED' && (
                <div style={{ marginTop: 12 }}>
                  <label htmlFor="support-resolution-input" className="muted">
                    {t('support.resolutionTextarea')}
                  </label>
                  <textarea
                    id="support-resolution-input"
                    aria-label={t('support.resolutionTextarea')}
                    placeholder={t('support.resolutionPlaceholder')}
                    value={resolution}
                    onChange={(e) => setResolution(e.target.value)}
                    rows={2}
                    style={{ width: '100%' }}
                    data-testid="support-resolution-input"
                  />
                  <button
                    onClick={() => void resolveTicket(detail.ticket.id)}
                    disabled={acting}
                    style={{ marginTop: 8 }}
                    data-testid={`support-resolve-${detail.ticket.id}`}
                  >
                    {t('support.resolve')}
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
