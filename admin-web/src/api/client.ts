import type {
  AnalyticsSummary,
  MeshGatewayCallList,
  AdminReport,
  AdminReportList,
  ApiError,
  ReportStatus,
  SafetyIncident,
  SafetyIncidentList,
  SafetyStatus,
  SecurityEvent,
  SecurityEventList,
  SecurityEventType,
  SecurityStatus,
  SupportStatus,
  SupportTicketDetail,
  SupportTicketList,
} from './types';

/**
 * Token storage policy (P1-4, D67):
 * - access token: memory only (module state) + sessionStorage mirror so a reload
 *   re-hydrates without waiting for a refresh round-trip;
 * - refresh token: localStorage (the admin session survives a browser restart by
 *   design; logout clears it and the backend revokes the family).
 * XSS is the threat - React escapes by default and we render no user HTML.
 */
const REFRESH_KEY = 'admin.refreshToken';
const ACCESS_KEY = 'admin.accessToken';

export const tokenStore = {
  getRefresh(): string | null {
    return localStorage.getItem(REFRESH_KEY);
  },
  setRefresh(v: string): void {
    localStorage.setItem(REFRESH_KEY, v);
  },
  clearRefresh(): void {
    localStorage.removeItem(REFRESH_KEY);
  },
  getAccess(): string | null {
    return sessionStorage.getItem(ACCESS_KEY);
  },
  setAccess(v: string): void {
    sessionStorage.setItem(ACCESS_KEY, v);
  },
  clearAccess(): void {
    sessionStorage.removeItem(ACCESS_KEY);
  },
};

export interface ApiClientOptions {
  baseUrl: string;
  /** Called when a request comes back 401 even after one refresh attempt. */
  onAuthLost: () => void;
  /** Refresh call factory to break the import cycle (AuthContext supplies it). */
  refresh: () => Promise<boolean>;
}

export class ApiClient {
  private readonly baseUrl: string;
  private readonly onAuthLost: () => void;
  private readonly refresh: () => Promise<boolean>;
  private refreshInFlight: Promise<boolean> | null = null;

  constructor(opts: ApiClientOptions) {
    this.baseUrl = opts.baseUrl.replace(/\/$/, '');
    this.onAuthLost = opts.onAuthLost;
    this.refresh = opts.refresh;
  }

  /** Raw fetch with bearer auth and ONE shared refresh retry on 401. */
  async request<T>(path: string, init?: RequestInit): Promise<T> {
    const doFetch = (token: string | null): Promise<Response> =>
      fetch(`${this.baseUrl}${path}`, {
        ...init,
        headers: {
          'Content-Type': 'application/json',
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
          ...init?.headers,
        },
      });

    let res = await doFetch(tokenStore.getAccess());
    if (res.status === 401 && tokenStore.getRefresh() && !path.startsWith('/v1/auth/')) {
      // Single-flight refresh: concurrent 401s share one rotation call.
      this.refreshInFlight ??= this.refresh().finally(() => {
        this.refreshInFlight = null;
      });
      const ok = await this.refreshInFlight;
      if (ok) {
        res = await doFetch(tokenStore.getAccess());
      }
    }
    if (res.status === 401) {
      this.onAuthLost();
      throw await this.errorOf(res);
    }
    if (!res.ok) {
      throw await this.errorOf(res);
    }
    if (res.status === 204) return undefined as T;
    return (await res.json()) as T;
  }

  private async errorOf(res: Response): Promise<ApiError> {
    try {
      const body = (await res.json()) as ApiError;
      if (body && typeof body.code === 'string') return body;
    } catch {
      // fall through to generic
    }
    return { code: 'http_error', message: `HTTP ${res.status}`, traceId: null };
  }

  get<T>(path: string): Promise<T> {
    return this.request<T>(path, { method: 'GET' });
  }

  post<T>(path: string, body?: unknown): Promise<T> {
    return this.request<T>(path, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body) });
  }

  patch<T>(path: string, body?: unknown): Promise<T> {
    return this.request<T>(path, { method: 'PATCH', body: body === undefined ? undefined : JSON.stringify(body) });
  }

  // ---- P8-2 ride-report support queue (REPORTS_READ / REPORTS_WRITE surfaces) ----

  /**
   * GET /v1/admin/reports - newest first, optional OPEN|RESOLVED status filter
   * (unknown filter = 400 invalid_status server-side) + D49 offset pagination
   * (limit 1..500, default 50).
   */
  listReports(status: ReportStatus | '', limit: number, offset: number): Promise<AdminReportList> {
    const q = new URLSearchParams({ limit: String(limit), offset: String(offset) });
    if (status) q.set('status', status);
    return this.get<AdminReportList>(`/v1/admin/reports?${q.toString()}`);
  }

  /** GET /v1/admin/reports/{id} - one report in full (404 report_not_found verbatim). */
  getReport(id: string): Promise<AdminReport> {
    return this.get<AdminReport>(`/v1/admin/reports/${id}`);
  }

  /** POST /v1/admin/reports/{id}/resolve {resolution} - 409 already_resolved verbatim. */
  resolveReport(id: string, resolution: string): Promise<AdminReport> {
    return this.post<AdminReport>(`/v1/admin/reports/${id}/resolve`, { resolution });
  }

  // ---- P8-6 safety-incident queue (SAFETY_READ / SAFETY_WRITE surfaces) ----

  /**
   * GET /v1/admin/safety-incidents - newest first, optional OPEN|ACK|RESOLVED status
   * filter (unknown filter = 400 invalid_status server-side) + D49 offset pagination
   * (limit 1..500, server default 50).
   */
  listSafetyIncidents(status: SafetyStatus | '', limit: number, offset: number): Promise<SafetyIncidentList> {
    const q = new URLSearchParams({ limit: String(limit), offset: String(offset) });
    if (status) q.set('status', status);
    return this.get<SafetyIncidentList>(`/v1/admin/safety-incidents?${q.toString()}`);
  }

  /** GET /v1/admin/safety-incidents/{id} - one incident incl. the contact snapshot (404 incident_not_found verbatim). */
  getSafetyIncident(id: string): Promise<SafetyIncident> {
    return this.get<SafetyIncident>(`/v1/admin/safety-incidents/${id}`);
  }

  /** POST /v1/admin/safety-incidents/{id}/ack - single-winner guard answers 409 already_acknowledged verbatim. */
  ackSafetyIncident(id: string): Promise<SafetyIncident> {
    return this.post<SafetyIncident>(`/v1/admin/safety-incidents/${id}/ack`, {});
  }

  /** POST /v1/admin/safety-incidents/{id}/resolve {resolution} - 409 already_resolved verbatim. */
  resolveSafetyIncident(id: string, resolution: string): Promise<SafetyIncident> {
    return this.post<SafetyIncident>(`/v1/admin/safety-incidents/${id}/resolve`, { resolution });
  }

  // ---- Part C Stage 5: mesh gateway admin surface (MESH_READ / MESH_ADMIN) ----

  /** GET /v1/admin/mesh/gateway-calls - newest first, D49 offset pagination (limit 1..500, server default 25). */
  listMeshGatewayCalls(limit: number, offset: number): Promise<MeshGatewayCallList> {
    return this.get<MeshGatewayCallList>(`/v1/admin/mesh/gateway-calls?limit=${limit}&offset=${offset}`);
  }

  /** POST /v1/admin/mesh/keys/{ownerId}/revoke - 404 mesh_key_not_found verbatim, audited server-side. */
  revokeMeshKey(ownerId: string): Promise<{ status: string; ownerId: string }> {
    return this.post(`/v1/admin/mesh/keys/${ownerId}/revoke`, {});
  }

  // ---- P9-4 security center (SECURITY_READ / SECURITY_WRITE surfaces) ----

  /**
   * GET /v1/admin/security/events - newest first, optional OPEN|RESOLVED status
   * filter (unknown = 400 invalid_status verbatim) + type filter (unknown = 400
   * invalid_type) + D49 offset pagination (limit 1..500, server default 50).
   */
  listSecurityEvents(status: SecurityStatus | '', type: SecurityEventType | '', limit: number, offset: number): Promise<SecurityEventList> {
    const q = new URLSearchParams({ limit: String(limit), offset: String(offset) });
    if (status) q.set('status', status);
    if (type) q.set('type', type);
    return this.get<SecurityEventList>(`/v1/admin/security/events?${q.toString()}`);
  }

  /** GET /v1/admin/security/events/{id} - one event incl. the detail PII surface (404 security_event_not_found verbatim). */
  getSecurityEvent(id: string): Promise<SecurityEvent> {
    return this.get<SecurityEvent>(`/v1/admin/security/events/${id}`);
  }

  /** POST /v1/admin/security/events/{id}/resolve {resolution} - 409 already_resolved verbatim. */
  resolveSecurityEvent(id: string, resolution: string): Promise<SecurityEvent> {
    return this.post<SecurityEvent>(`/v1/admin/security/events/${id}/resolve`, { resolution });
  }

  /**
   * POST /v1/admin/security/events/{id}/fulfill-delete - REAL account deletion
   * (DELETED + sessions revoked + audited); the event resolves as "account_deleted".
   * 404 security_event_not_found / 409 not_a_delete_request / already_resolved /
   * 403 self_delete_forbidden / 404 user_not_found, all verbatim. (409, not 400,
   * for a wrong-type event since r52e - ST202 run 46591227124.)
   */
  fulfillPrivacyDelete(id: string): Promise<SecurityEvent> {
    return this.post<SecurityEvent>(`/v1/admin/security/events/${id}/fulfill-delete`, {});
  }

  /** POST /v1/admin/security/doc-rechecks {userId, note?} - 400 user_not_found verbatim. */
  createDocRecheck(userId: string, note: string): Promise<SecurityEvent> {
    return this.post<SecurityEvent>('/v1/admin/security/doc-rechecks', { userId, note });
  }

  // ---- P9-3 analytics (ANALYTICS_READ surface) ----

  /**
   * GET /v1/admin/analytics/summary?days=N - the platform aggregates over a rolling
   * window (1..90; server default 7; out-of-range/unparseable = 400 invalid_window,
   * verbatim). No pagination: the window bounds every list.
   */
  getAnalyticsSummary(days: number): Promise<AnalyticsSummary> {
    return this.get<AnalyticsSummary>(`/v1/admin/analytics/summary?days=${days}`);
  }

  // ---- P8-7 support inbox (SUPPORT_READ / SUPPORT_WRITE surfaces) ----

  /**
   * GET /v1/admin/support-tickets - newest first, optional OPEN|ANSWERED|RESOLVED
   * status filter (unknown filter = 400 invalid_status server-side) + D49 offset
   * pagination (limit 1..500, server default 25). SLA fields arrive COMPUTED.
   */
  listSupportTickets(status: SupportStatus | '', limit: number, offset: number): Promise<SupportTicketList> {
    const q = new URLSearchParams({ limit: String(limit), offset: String(offset) });
    if (status) q.set('status', status);
    return this.get<SupportTicketList>(`/v1/admin/support-tickets?${q.toString()}`);
  }

  /** GET /v1/admin/support-tickets/{id} - ticket + full thread (404 ticket_not_found verbatim). */
  getSupportTicket(id: string): Promise<SupportTicketDetail> {
    return this.get<SupportTicketDetail>(`/v1/admin/support-tickets/${id}`);
  }

  /**
   * POST /v1/admin/support-tickets/{id}/messages {body} - the FIRST admin reply
   * anchors the 24h first-response SLA (OPEN -> ANSWERED); 409 ticket_resolved
   * and 400 message_required/message_too_long arrive VERBATIM.
   */
  replySupportTicket(id: string, body: string): Promise<SupportTicketDetail> {
    return this.post<SupportTicketDetail>(`/v1/admin/support-tickets/${id}/messages`, { body });
  }

  /** POST /v1/admin/support-tickets/{id}/resolve {resolution} - 409 ticket_resolved verbatim. */
  resolveSupportTicket(id: string, resolution: string): Promise<SupportTicketDetail> {
    return this.post<SupportTicketDetail>(`/v1/admin/support-tickets/${id}/resolve`, { resolution });
  }
}
