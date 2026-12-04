// 스모크: 배포가 제대로 됐는지 본다. 기본은 VU 1명이 한 번 예약하고 조회·취소까지 해 본다.
//
//   k6 run -e BASE_URL=http://<ALB 주소> smoke.js
//
// 연속 모드(QAS-5 Redis 장애 시험, QAS-3 배경 트래픽): DURATION을 주면 그 시간 동안 VUS명이 매초 하나씩 예약한다.
//   k6 run -e BASE_URL=... -e DURATION=10m -e VUS=2 smoke.js
// 연속 모드의 반복마다 새 학번·새 방을 쓰므로 서로 충돌하지 않는다(모두 확정되어야 정상).
//
// 환경 변수: BASE_URL(필수), DURATION, VUS(기본 1), COMPANIONS(기본 1), DAY_OFFSET(기본 1), SLOT_HOUR_KST(기본 10),
//            START_AT, RUN_ID, ROOM_PREFIX, STUDENT_BASE (뜻은 qas1-peak.js와 같다)

import http from 'k6/http';
import exec from 'k6/execution';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/+$/, '');
const DURATION = __ENV.DURATION || '';
const VUS = parseInt(__ENV.VUS || '1', 10);
const COMPANIONS = parseInt(__ENV.COMPANIONS || '1', 10);
const DAY_OFFSET = parseInt(__ENV.DAY_OFFSET || '1', 10);
const SLOT_HOUR_KST = parseInt(__ENV.SLOT_HOUR_KST || '10', 10);

const finalLatency = new Trend('final_latency', true);
const accepted = new Counter('accepted');
const confirmed = new Counter('confirmed');
const notConfirmed = new Counter('not_confirmed');
const serverErrors = new Counter('server_errors');

export const options = {
  scenarios: DURATION
    ? { steady: { executor: 'constant-vus', vus: VUS, duration: DURATION } }
    : { once: { executor: 'per-vu-iterations', vus: 1, iterations: 1, maxDuration: '2m' } },
  thresholds: DURATION
    ? { server_errors: ['count==0'], not_confirmed: ['count==0'], 'http_req_duration{name:reserve}': ['p(95)<300'] }
    : { checks: ['rate==1'], server_errors: ['count==0'] },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'max'],
};

function kstSlot(nowMs, dayOffset, hour) {
  const kst = new Date(nowMs + 9 * 3600 * 1000);
  const t = Date.UTC(kst.getUTCFullYear(), kst.getUTCMonth(), kst.getUTCDate() + dayOffset, hour - 9, 0, 0);
  return new Date(t).toISOString().replace('.000Z', 'Z');
}

function auth(studentId) {
  return { Authorization: 'Bearer user:' + studentId, 'Content-Type': 'application/json' };
}

export function setup() {
  if (!BASE_URL) throw new Error('BASE_URL을 주세요. 예: k6 run -e BASE_URL=http://<ALB 주소> smoke.js');
  const now = Date.now();
  const nowSec = Math.floor(now / 1000);
  const runId = __ENV.RUN_ID || 'sm' + nowSec.toString(36);
  return {
    runId: runId,
    startsAt: __ENV.START_AT || kstSlot(now, DAY_OFFSET, SLOT_HOUR_KST),
    roomPrefix: __ENV.ROOM_PREFIX || 'SM' + runId,
    studentBase: parseInt(__ENV.STUDENT_BASE || String(300000000 + (nowSec % 100000) * 100000), 10),
  };
}

export default function (data) {
  const n = exec.scenario.iterationInTest;           // 모든 VU를 통틀어 0부터 1씩 늘어난다
  const user = String(data.studentBase + n * (1 + COMPANIONS));
  const companions = [];
  for (let c = 1; c <= COMPANIONS; c++) companions.push({ studentId: String(data.studentBase + n * (1 + COMPANIONS) + c) });
  const room = data.roomPrefix + '-' + n;
  const headers = auth(user);
  headers['Idempotency-Key'] = data.runId + '-' + n;

  const once = !DURATION;
  if (once) {
    const pol = http.get(BASE_URL + '/policy', { headers: auth(user), tags: { name: 'policy' } });
    check(pol, { 'GET /policy 200': (r) => r.status === 200 });
  }

  const t0 = Date.now();
  const res = http.post(BASE_URL + '/reservations',
    JSON.stringify({ roomId: room, startsAt: data.startsAt, bidAmount: 0, companions: companions }),
    { headers: headers, tags: { name: 'reserve' }, timeout: '30s' });
  if (res.status >= 500 || res.status === 0) serverErrors.add(1);
  const ok202 = check(res, { 'POST /reservations 202': (r) => r.status === 202 });
  if (!ok202) {
    notConfirmed.add(1);
    console.warn('POST ' + res.status + ' ' + res.body);
    return;
  }
  accepted.add(1);

  const ticket = res.json();
  let status = ticket.status;
  const deadline = t0 + 15000;
  while (status === 'PENDING' && Date.now() < deadline) {
    sleep(0.2);
    const r = http.get(BASE_URL + '/tickets/' + ticket.ticketId, { headers: headers, tags: { name: 'ticket' } });
    if (r.status >= 500 || r.status === 0) serverErrors.add(1);
    if (r.status === 200) status = r.json().status;
  }
  finalLatency.add(Date.now() - t0);
  const isConfirmed = status === 'CONFIRMED';
  (isConfirmed ? confirmed : notConfirmed).add(1);
  check(isConfirmed, { 'ticket 최종 CONFIRMED': (v) => v });

  if (once) {
    const rsv = http.get(BASE_URL + '/reservations/' + ticket.ticketId, { headers: headers, tags: { name: 'reservation' } });
    check(rsv, {
      'GET /reservations/{id} 200': (r) => r.status === 200,
      '예약 상태 CONFIRMED': (r) => r.status === 200 && r.json().status === 'CONFIRMED',
    });
    const slots = http.get(BASE_URL + '/slots?roomId=' + room + '&from=' + data.startsAt +
      '&to=' + new Date(Date.parse(data.startsAt) + 2 * 3600 * 1000).toISOString().replace('.000Z', 'Z'),
      { headers: headers, tags: { name: 'slots' } });
    check(slots, { 'GET /slots에 내 슬롯이 점유로 보임': (r) => r.status === 200 && r.json().length === 1 });
    const q = http.get(BASE_URL + '/queue', { headers: headers, tags: { name: 'queue' } });
    check(q, { 'GET /queue 200': (r) => r.status === 200 });
    const del = http.del(BASE_URL + '/reservations/' + ticket.ticketId, null, { headers: headers, tags: { name: 'cancel' } });
    check(del, { 'DELETE /reservations/{id} 200': (r) => r.status === 200 });
  } else {
    sleep(1);
  }
}
