/**
 * API types - mirrors docs/api/openapi.yaml (generator-precise, D49 rules).
 * Nullability follows the contract: `string | null` only where the schema says so.
 */

export type Role =
  | 'RIDER'
  | 'DRIVER'
  | 'ADMIN_SUPER'
  | 'ADMIN_OPS'
  | 'ADMIN_SUPPORT'
  | 'ADMIN_FINANCE'
  | 'ADMIN_VERIFIER'
  | 'ADMIN_READONLY';

export type UserStatus = 'ACTIVE' | 'BANNED_TEMP' | 'BANNED_PERM' | 'DELETED';

/** /v1/me + AuthSuccess.user */
export interface User {
  id: string;
  phone: string | null;
  email: string | null;
  displayName: string;
  role: Role;
  status: UserStatus;
  locale: string;
}

/** AuthSuccess.tokens */
export interface TokenPair {
  accessToken: string;
  refreshToken: string;
  accessExpiresAtEpochSec: number;
}

/** POST /v1/auth/login/password 200 */
export interface AuthSuccess {
  user: User;
  tokens: TokenPair;
  created: boolean;
}

/** /v1/admin/users items (admin shape: createdAtEpochSec added) */
export interface AdminUser {
  id: string;
  phone: string | null;
  email: string | null;
  displayName: string;
  role: Role;
  status: UserStatus;
  locale: string;
  createdAtEpochSec: number;
  /** P9-2: ban reason verbatim; null unless banned. */
  bannedReason?: string | null;
  /** P9-2: end of window for BANNED_TEMP (auto-lifts after it); null for BANNED_PERM. */
  bannedUntilEpochSec?: number | null;
}

/** GET /v1/admin/users 200 */
export interface AdminUserList {
  users: AdminUser[];
  limit: number;
  offset: number;
}

/** GET /v1/admin/audit 200 */
export interface AuditEvent {
  seq: number;
  type: string;
  occurredAt: string;
  payloadJson: string;
  hash: string;
}

export interface AuditTail {
  verifyOk: boolean;
  events: AuditEvent[];
}

/** P1-5a config service (openapi ConfigBundle / ConfigVersion / AdminConfig). */
export interface ChannelState {
  enabled: boolean;
  priority: number;
  devOnly: boolean;
}

export interface LoginMethodsState {
  passwordLoginEnabled: boolean;
  otpAutoRegister: boolean;
  otpChannels: Record<string, ChannelState>;
}

export interface ConfigVersion {
  version: number;
  issuedAtEpochSec: number;
  config: string;
  signature: string;
  changedBy: string;
  change: string;
}

/** GET /v1/admin/config/login-methods 200 */
export interface AdminConfig {
  currentVersion: number;
  loginMethods: LoginMethodsState;
  history: ConfigVersion[];
}

/**
 * P8-3 scheduling section of the signed config bundle (openapi
 * SchedulingConfigSection): the scheduled-ride windows - D75 FULL-REPLACE on PATCH
 * (every key required, additionalProperties false, bounds enforced server-side,
 * 400 invalid_scheduling otherwise).
 */
export interface SchedulingConfig {
  minLeadTimeSec: number;
  maxHorizonDays: number;
  dispatchLeadTimeSec: number;
  maxAttempts: number;
}

/** PATCH /v1/admin/config/scheduling 200 (openapi SchedulingConfigUpdated). */
export interface SchedulingConfigUpdated {
  version: number;
  config: SchedulingConfig;
}

/**
 * P8-4 rider-limits section of the signed config bundle (openapi
 * RiderLimitsConfigSection): the concurrent-trip policy - D75 FULL-REPLACE on PATCH
 * (single key, additionalProperties false, bounds 1..10 enforced server-side,
 * 400 invalid_rider_limits otherwise).
 */
export interface RiderLimitsConfig {
  maxConcurrentTrips: number;
}

/** PATCH /v1/admin/config/rider-limits 200 (openapi RiderLimitsConfigUpdated). */
export interface RiderLimitsConfigUpdated {
  version: number;
  config: RiderLimitsConfig;
}

/** PATCH /v1/admin/config/login-methods body (openapi LoginMethodsPatch): absent fields are no-ops; all-absent is 400 empty_patch. */
export interface LoginMethodsPatch {
  passwordLoginEnabled?: boolean;
  otpAutoRegister?: boolean;
  otpChannels?: Record<string, ChannelPatch>;
}

/** Channel patch (openapi ChannelPatch): devOnly is a deployment property, not admin-settable (D37). */
export interface ChannelPatch {
  enabled?: boolean;
  priority?: number;
}

/** Error body per the contract (401/403/404/409/429/400). */
export interface ApiError {
  code: string;
  message: string;
  traceId: string | null;
}

/** Report status (openapi AdminReport.status): the support queue filter is OPEN|RESOLVED. */
export type ReportStatus = 'OPEN' | 'RESOLVED';

/**
 * P8-2 admin report row (openapi AdminReport): the support-queue surface - carries the
 * resolution metadata the participant-facing ReportDto omits. category is the
 * LOST_ITEM|ISSUE|OTHER enum (kept as string union, rendered verbatim on screen).
 */
export interface AdminReport {
  id: string;
  rideId: string;
  reporterId: string;
  category: 'LOST_ITEM' | 'ISSUE' | 'OTHER';
  description: string;
  status: ReportStatus;
  resolution: string | null;
  createdAtEpochSec: number;
  resolvedBy: string | null;
  resolvedAtEpochSec: number | null;
}

/** GET /v1/admin/reports 200 (openapi AdminReportList, D49 offset pagination). */
export interface AdminReportList {
  reports: AdminReport[];
  limit: number;
  offset: number;
}

/** Safety incident status (openapi SafetyIncident.status): the safety queue filter is OPEN|ACK|RESOLVED. */
export type SafetyStatus = 'OPEN' | 'ACK' | 'RESOLVED';

/**
 * P8-6 safety incident (openapi SafetyIncident): carries the SOS-time emergency-contact
 * SNAPSHOT (empty for CHECKIN_ALERT) and the check-in note (null for SOS). T-06
 * minimization: ride.sos / ride.checkin_* events carry only the contact COUNT - this
 * PII becomes readable through the SAFETY_READ GET /{id} detail read alone (B-04:
 * the self-hosted stack has no SMS/VoIP dispatch, so the snapshot IS the notify
 * surface; ops/support reach the contacts offline).
 */
export interface SafetyIncident {
  id: string;
  rideId: string;
  reporterId: string;
  reporterRole: string;
  type: 'SOS' | 'CHECKIN_ALERT';
  status: SafetyStatus;
  contacts: { name: string; phone: string }[];
  note: string | null;
  ackedAtEpochSec: number | null;
  resolution: string | null;
  resolvedAtEpochSec: number | null;
  createdAtEpochSec: number;
}

/** GET /v1/admin/safety-incidents 200 (openapi AdminIncidentList, D49 offset pagination). */
export interface SafetyIncidentList {
  incidents: SafetyIncident[];
  limit: number;
  offset: number;
}

/** Security event status (openapi SecurityEvent.status): the queue filter is OPEN|RESOLVED. */
export type SecurityStatus = 'OPEN' | 'RESOLVED';

/** The six security-event types: detection (anomalies) + workflow (queues). */
export type SecurityEventType =
  | 'NEW_DEVICE'
  | 'NEW_IP'
  | 'FAILED_LOGIN_SPIKE'
  | 'DOC_RECHECK'
  | 'DATA_EXPORT_REQUEST'
  | 'DATA_DELETE_REQUEST';

/**
 * P9-4 security-center queue row (openapi SecurityEvent): ONE append-only queue
 * carries the DETECTION half (NEW_DEVICE/NEW_IP/FAILED_LOGIN_SPIKE - the anomaly
 * list; detail = device label / client IP / spike key, admin-only SECURITY_READ
 * surface) and the WORKFLOW half (DOC_RECHECK, DATA_EXPORT_REQUEST,
 * DATA_DELETE_REQUEST). userId is null for spike events (they key on the
 * ATTEMPTED identifier, which may match no account).
 */
export interface SecurityEvent {
  id: string;
  type: SecurityEventType;
  userId: string | null;
  detail: string | null;
  status: SecurityStatus;
  resolution: string | null;
  resolvedAtEpochSec: number | null;
  createdAtEpochSec: number;
}

/** GET /v1/admin/security/events 200 (openapi SecurityEventList, D49 offset pagination). */
export interface SecurityEventList {
  events: SecurityEvent[];
  limit: number;
  offset: number;
}

/** GET /v1/privacy/requests 200 (openapi PrivacyRequestList) - the rider's own requests. */
export interface PrivacyRequestList {
  requests: SecurityEvent[];
  limit: number;
  offset: number;
}

/** GET /v1/admin/analytics/summary (openapi AnalyticsSummary, P9-3). Rolling window of the last N days (1..90), UTC day/week buckets. */
export interface AnalyticsSummary {
  days: number;
  generatedAtEpochSec: number;
  ridesDaily: RidesDailyRow[];
  ridesWeekly: RidesWeeklyRow[];
  statusRates: StatusRateRow[];
  revenueByRefType: RevenueRow[];
  activeRiders: number;
  activeDrivers: number;
  ridesPerDriver: DriverRidesRow[];
}

export interface RidesDailyRow {
  day: string;
  rides: number;
  completed: number;
  cancelled: number;
}

export interface RidesWeeklyRow {
  week: string;
  rides: number;
}

export interface StatusRateRow {
  status: string;
  count: number;
  rate: number;
}

export interface RevenueRow {
  refType: string;
  creditedMinor: number;
  transactions: number;
}

export interface DriverRidesRow {
  driverId: string;
  rides: number;
}

/** Support ticket status (openapi SupportTicket.status): the inbox filter is OPEN|ANSWERED|RESOLVED. */
export type SupportStatus = 'OPEN' | 'ANSWERED' | 'RESOLVED';

/**
 * P8-7 support ticket (openapi SupportTicket). The SLA timer is COMPUTED, never
 * stored: firstResponseDueAtEpochSec = createdAt + 24h and firstResponseBreached
 * is true only while the ticket is unanswered (OPEN) past due - the values arrive
 * fresh on EVERY list/detail read, so the inbox can render honest timers without
 * a poll-and-store flag.
 */
export interface SupportTicket {
  id: string;
  rideId: string | null;
  creatorId: string;
  creatorRole: string;
  category: 'ISSUE' | 'LOST_ITEM' | 'BILLING' | 'SAFETY' | 'OTHER';
  subject: string;
  status: SupportStatus;
  resolution: string | null;
  firstResponseAtEpochSec: number | null;
  firstResponseDueAtEpochSec: number;
  firstResponseBreached: boolean;
  resolvedAtEpochSec: number | null;
  createdAtEpochSec: number;
  updatedAtEpochSec: number;
}

/** openapi SupportMessage: thread entry, oldest first in the detail payload. */
export interface SupportMessage {
  id: string;
  ticketId: string;
  senderId: string;
  senderRole: string;
  body: string;
  createdAtEpochSec: number;
}

/** GET /v1/admin/support-tickets/{id} + reply/resolve responses (openapi SupportTicketDetail). */
export interface SupportTicketDetail {
  ticket: SupportTicket;
  messages: SupportMessage[];
}

/** GET /v1/admin/support-tickets 200 (openapi SupportTicketList, D49 offset pagination). */
export interface SupportTicketList {
  tickets: SupportTicket[];
  limit: number;
  offset: number;
}

// ---- Part C Stage 5: mesh gateway admin surface (openapi MeshGatewayCall) ----

/** One accepted mesh gateway call (admin-only table, MESH_READ). */
export interface MeshGatewayCall {
  id: string;
  /** Mesh msgId hex (the durable replay guard). */
  msgId: string;
  /** mesh:direct | mesh:gateway_relay */
  originChannel: string;
  gatewayId: string;
  hopCount: number;
  /** Ordered breadcrumb hop hashes (hex). */
  path: string[];
  retries: number;
  failovers: number;
  rideId: string | null;
  createdAtEpochSec: number;
}

/** GET /v1/admin/mesh/gateway-calls 200 (D49 offset pagination). */
export interface MeshGatewayCallList {
  items: MeshGatewayCall[];
}
