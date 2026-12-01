// P11-4 load test (Phase 11): the SELF-HOSTED stack under a realistic
// concurrent mix - booking + chat + WebSocket streaming together, not in
// isolation. Runs against the compose TEST stack (backend :8080) in the
// nightly backend-nightly job (grafana/k6 docker image, --network host).
//
// Per iteration, one VU (= one rider) does the FULL lifecycle:
//   1. create a ride          POST /v1/rides                (201)
//   2. send two chat messages POST /v1/rides/{id}/chat      (201)
//   3. open the live trip socket, PING->PONG + stream the first messages
//                             GET  /v1/ws/chat/{rideId}?token=...
//   4. cancel the ride        POST /v1/rides/{id}/cancel    (200 - frees the
//      P8-4 per-rider concurrent-trip cap so the next iteration is clean)
//
// Thresholds are the quality bar for a single-host runner (backend + PG share
// 2-4 vCPU with the k6 process): booking p95 < 3s, chat p95 < 2s, error rate
// < 5%, the WS ping/pong round-trip works under load. They pin REGRESSIONS,
// not absolutes (a laptop SUT is not a prod fleet - documented residual risk
// in docs/reports/phase11-perf-a11y-review.md).
import http from 'k6/http';
import ws from 'k6/ws';
import { check, sleep, fail } from 'k6';
import { Trend, Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';

const bookingP95 = new Trend('booking_create_ms', true);
const chatP95 = new Trend('chat_send_ms', true);
const cancelP95 = new Trend('booking_cancel_ms', true);
const wsRoundTrip = new Trend('ws_ping_pong_ms', true);
const wsChecks = new Rate('ws_checks_ok');

export const options = {
  scenarios: {
    mixed: {
      executor: 'ramping-vus',
      startVUs: 1,
      stages: [
        { duration: '45s', target: 8 },
        { duration: '60s', target: 16 },
        { duration: '15s', target: 0 },
      ],
      gracefulRampDown: '10s',
    },
  },
  thresholds: {
    booking_create_ms: ['p(95)<3000'],
    chat_send_ms: ['p(95)<2000'],
    booking_cancel_ms: ['p(95)<2000'],
    'http_req_failed{scenario:mixed}': ['rate<0.05'],
    ws_checks_ok: ['rate>0.95'],
  },
  discardResponseBodies: false,
};

const PASSWORD = 'load-e2e-pass-42';
const riders = [];

function post(path, body, token, name) {
  const params = {
    headers: { 'Content-Type': 'application/json' },
    tags: { name, scenario: 'mixed' },
  };
  if (token) params.headers.Authorization = `Bearer ${token}`;
  return http.post(`${BASE_URL}${path}`, body, params);
}

function registerRider(phone) {
  const r = post(
    '/v1/auth/register',
    JSON.stringify({ displayName: `Load ${phone}`, password: PASSWORD, phone }),
    null,
    'register',
  );
  if (r.status !== 201 && r.status !== 409) fail(`register ${phone} -> ${r.status}: ${r.body}`);
  const l = post(
    '/v1/auth/login/password',
    JSON.stringify({ identifier: phone, password: PASSWORD }),
    null,
    'login',
  );
  if (l.status !== 200) fail(`login ${phone} -> ${l.status}`);
  return JSON.parse(l.body).tokens.accessToken;
}

export function setup() {
  // One dedicated rider per planned VU (peak 16) + spares: unique phones, so
  // the P8-4 concurrent-trip cap never throttles the mix, and every response
  // code in the run is a TRUE signal (no expected 409 noise).
  // Phone budget: E.164 max 15 digits - the booking cell's shape (+3776 + 10)
  // is proven; a compact 6-digit seed + 2-digit index keeps the same envelope
  // (run 46740012526 lesson: a 16-digit phone dies 400 invalid_phone in setup).
  const seed = Math.floor(Date.now() / 1000) % 1000000;
  for (let i = 0; i < 24; i++) {
    const phone = `+3776${seed}${String(i).padStart(2, '0')}`;
    riders.push({ phone, token: registerRider(phone) });
  }
  return { riders };
}

export default function (data) {
  const rider = data.riders[(__VU - 1) % data.riders.length];
  const auth = { headers: { Authorization: `Bearer ${rider.token}`, 'Content-Type': 'application/json' } };

  // 1. create the ride (the load driver: the same math the app booking flow hits)
  const createStart = Date.now();
  const created = http.post(
    `${BASE_URL}/v1/rides`,
    JSON.stringify({
      pickupLat: 43.7384 + (__ITER % 10) * 0.0005,
      pickupLon: 7.4246,
      dropoffLat: 43.7543,
      dropoffLon: 7.4312,
      city: 'monaco',
      rideType: 'standard',
      paymentMethod: 'CASH',
      pickupName: 'Load Harbor',
      dropoffName: 'Load Airport',
    }),
    Object.assign(auth, { tags: { name: 'booking_create', scenario: 'mixed' } }),
  );
  bookingP95.add(Date.now() - createStart);
  if (!check(created, { 'booking 201': (r) => r.status === 201 })) {
    fail(`booking_create -> ${created.status}: ${created.body.slice(0, 200)}`);
  }
  const rideId = JSON.parse(created.body).id;

  // 2. chat: two sends on the fresh ride (participant-only write path)
  for (let n = 0; n < 2; n++) {
    const start = Date.now();
    const sent = post(
      `/v1/rides/${rideId}/chat`,
      JSON.stringify({ body: `load-${__VU}-${__ITER}-${n}` }),
      rider.token,
      'chat_send',
    );
    chatP95.add(Date.now() - start);
    check(sent, { 'chat 201': (r) => r.status === 201 });
  }

  // 3. WS: connect with the token query param, ping -> pong, see our messages
  //    stream back (the store is the truth; the socket is the transport).
  const wsStart = Date.now();
  let pongSeen = false;
  let streamSeen = false;
  ws.connect(`${BASE_URL.replace('http', 'ws')}/v1/ws/chat/${rideId}?token=${rider.token}`, null, (socket) => {
    socket.on('message', (text) => {
      if (text.indexOf('"pong"') !== -1) pongSeen = true;
      if (text.indexOf(`load-${__VU}-${__ITER}-0`) !== -1) streamSeen = true;
    });
    socket.on('open', () => socket.send(JSON.stringify({ type: 'ping' })));
    socket.setTimeout(() => {
      wsRoundTrip.add(Date.now() - wsStart);
      wsChecks.add(pongSeen && streamSeen);
      socket.close();
    }, 4000);
  });
  check(null, { 'ws pong+stream under 4s': () => pongSeen && streamSeen });

  // 4. cancel -> frees the P8-4 per-rider cap; also exercises the cancel math
  const cancelStart = Date.now();
  const cancelled = post(`/v1/rides/${rideId}/cancel`, '{}', rider.token, 'booking_cancel');
  cancelP95.add(Date.now() - cancelStart);
  check(cancelled, { 'cancel 200': (r) => r.status === 200 });

  sleep(1);
}
