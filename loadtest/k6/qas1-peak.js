// QAS-1 (성능): 동시 1,000건을 슬롯 40개에 던져 접수 응답과 최종 결과 시간을 잰다.
//
//   k6 run -e BASE_URL=http://<ALB 주소> -e SUMMARY_FILE=results/qas1-1.json qas1-peak.js
//
// 목표(설계서): 접수 응답 p95 <= 300 ms, 최종 결과 p95 <= 3 s, 유실 0, 이중 예약 0, 5xx 0.
//
// 동작:
//  - per-vu-iterations: VU 1,000개를 먼저 다 만들어 두고(k6의 init 단계) 반복을 한꺼번에 시작한다. VU마다 딱 1번.
//  - VU i는 서로 다른 신청자(와 동행)로 POST /reservations 를 한 번 보내고, 202를 받으면
//    GET /tickets/{id} 를 PENDING이 아닐 때까지 폴링한다.
//  - 슬롯 번호 = (VU 번호 - 1) % SLOTS 라서 슬롯마다 USERS/SLOTS건(기본 25건)이 몰린다. 슬롯마다 확정은 1건이어야 한다.
//  - final_latency = POST를 보낸 순간부터 PENDING이 아닌 상태를 처음 본 순간까지.
//    폴링 간격(POLL_INTERVAL_MS)만큼의 오차가 들어간다(기본 200ms).
//  - http_req_duration에는 TCP 연결 시간이 들어가지 않는다(k6는 http_req_connecting을 따로 센다).
//
// 환경 변수 (모두 선택, BASE_URL만 필수):
//   BASE_URL          http://<ALB 주소>
//   USERS             동시 요청 수 (기본 1000)
//   SLOTS             슬롯 수 (기본 40, 방 40개 x 같은 시각)
//   COMPANIONS        신청자 외 동행 수 (기본 1). 서버 min-party-size가 1이면 0으로 줘도 된다
//   DAY_OFFSET        오늘(KST)로부터 며칠 뒤 (기본 1 = 내일, 최대 7)
//   SLOT_HOUR_KST     슬롯 시작 시(KST, 9~21, 기본 10)
//   START_AT          슬롯 시작 시각을 ISO-8601 UTC로 직접 지정 (예: 2026-12-05T01:00:00Z). 주면 위 두 값은 무시
//   RUN_ID            실행 이름. 방 이름과 Idempotency-Key에 들어간다 (기본: 현재 시각 36진수)
//   ROOM_PREFIX       방 이름 접두사 (기본 LT<RUN_ID>). 같은 방·같은 시각을 다시 쓰면 전부 거절되므로 실행마다 달라야 한다
//   STUDENT_BASE      학번 시작 값. 같은 학번이 같은 시각에 두 번 들어가면 MEMBER_TIME_CONFLICT (기본: 실행마다 다른 값)
//   POLL_INTERVAL_MS  폴링 간격 (기본 200)
//   POLL_TIMEOUT_S    이 시간 안에 최종 상태가 안 되면 유실로 센다 (기본 30)
//   SUMMARY_FILE      JSON 요약을 쓸 파일 (기본 qas1-summary.json)
//   CHECK_LATENCY     false로 주면 접수·최종 지연 임계값을 걸지 않는다 (QAS-5처럼 Redis를 내린 채 정합성만 볼 때). 기본 true

import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/+$/, '');
const USERS = intEnv('USERS', 1000);
const SLOTS = intEnv('SLOTS', 40);
const COMPANIONS = intEnv('COMPANIONS', 1);
const DAY_OFFSET = intEnv('DAY_OFFSET', 1);
const SLOT_HOUR_KST = intEnv('SLOT_HOUR_KST', 10);
const POLL_INTERVAL_MS = intEnv('POLL_INTERVAL_MS', 200);
const POLL_TIMEOUT_S = intEnv('POLL_TIMEOUT_S', 30);
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'qas1-summary.json';
const CHECK_LATENCY = (__ENV.CHECK_LATENCY || 'true') !== 'false';

const TARGET_ACCEPT_P95_MS = 300;
const TARGET_FINAL_P95_MS = 3000;
// 슬롯이 SLOTS개이고 신청이 충분하면 확정은 정확히 슬롯 수만큼 나와야 한다.
const EXPECTED_CONFIRMED = Math.min(SLOTS, USERS);

function intEnv(name, dflt) {
  const v = parseInt(__ENV[name], 10);
  return isNaN(v) ? dflt : v;
}

function pad2(n) {
  return n < 10 ? '0' + n : String(n);
}

// ---- 측정값 ----
const finalLatency = new Trend('final_latency', true);      // POST 시작 -> 최종 상태 확인 (ms)
const accepted = new Counter('accepted');                    // 202
const confirmed = new Counter('confirmed');                  // 최종 CONFIRMED (슬롯 태그가 붙는다)
const rejected = new Counter('rejected');                    // 최종 REJECTED 중 정상 사유(SLOT_TAKEN, LOST_FCFS)
const rejectedOther = new Counter('rejected_other');         // 다른 사유의 거절·취소 (MEMBER_TIME_CONFLICT 등: 시험 설정 오류 신호)
const lost = new Counter('lost');                            // 202를 받고도 시간 안에 최종 상태가 안 된 요청
const serverErrors = new Counter('server_errors');           // 5xx (POST와 폴링 모두)
const notAccepted = new Counter('not_accepted');             // 202가 아닌 4xx (400, 401, 409 ...)
const rateLimited = new Counter('rate_limited');             // 429
const serverTaken = new Counter('server_taken_slots');       // teardown: 서버가 점유 중이라고 답한 슬롯 수
const serverDouble = new Counter('server_double_booked');    // teardown: 같은 슬롯이 둘 이상 점유로 보이면 그 초과분

// 슬롯별 확정 수를 요약에 드러내려고 슬롯 번호(01..)마다 임계값을 건다. 1을 넘으면 이중 예약이다.
const thresholds = {
  lost: ['count==0'],
  server_errors: ['count==0'],
  not_accepted: ['count==0'],
  rate_limited: ['count==0'],
  rejected_other: ['count==0'],
  confirmed: ['count==' + EXPECTED_CONFIRMED],
  server_double_booked: ['count==0'],
};
// CHECK_LATENCY=false여도 하위 지표가 요약에 나오도록 아주 큰 값으로 임계값을 걸어 둔다(실패하지 않는다).
thresholds['http_req_duration{name:reserve}'] = ['p(95)<' + (CHECK_LATENCY ? TARGET_ACCEPT_P95_MS : 600000)];
thresholds.final_latency = ['p(95)<' + (CHECK_LATENCY ? TARGET_FINAL_P95_MS : 600000)];
for (let s = 1; s <= SLOTS; s++) {
  thresholds['confirmed{slot:' + pad2(s) + '}'] = ['count<=1'];
}

export const options = {
  scenarios: {
    peak: {
      executor: 'per-vu-iterations',
      vus: USERS,
      iterations: 1,
      maxDuration: '3m',
    },
  },
  thresholds: thresholds,
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'max'],
  discardResponseBodies: false,
};

// ---- 준비: 시각·방·학번을 한 번만 정한다 (VU마다 다르게 계산되면 안 되는 값) ----

// KST 달력으로 dayOffset일 뒤 hour시 정각을 ISO-8601 UTC 문자열로 돌려준다. KST는 UTC+9이고 서머타임이 없다.
function kstSlot(nowMs, dayOffset, hour) {
  const kst = new Date(nowMs + 9 * 3600 * 1000);   // UTC 필드로 읽으면 KST 달력이 된다
  const t = Date.UTC(kst.getUTCFullYear(), kst.getUTCMonth(), kst.getUTCDate() + dayOffset, hour - 9, 0, 0);
  return new Date(t).toISOString().replace('.000Z', 'Z');
}

function auth(studentId) {
  return { Authorization: 'Bearer user:' + studentId, 'Content-Type': 'application/json' };
}

export function setup() {
  if (!BASE_URL) {
    throw new Error('BASE_URL을 주세요. 예: k6 run -e BASE_URL=http://<ALB 주소> qas1-peak.js');
  }
  if (SLOT_HOUR_KST < 9 || SLOT_HOUR_KST > 21) {
    throw new Error('SLOT_HOUR_KST는 운영 시간 안(9~21, 슬롯 1시간)이어야 합니다');
  }
  if (DAY_OFFSET < 0 || DAY_OFFSET > 7) {
    throw new Error('DAY_OFFSET은 0~7 (서버는 오늘부터 7일 뒤까지만 받는다)');
  }
  const now = Date.now();
  const nowSec = Math.floor(now / 1000);
  const runId = __ENV.RUN_ID || nowSec.toString(36);
  const startsAt = __ENV.START_AT || kstSlot(now, DAY_OFFSET, SLOT_HOUR_KST);
  const span = USERS * (1 + COMPANIONS);
  const studentBase = intEnv('STUDENT_BASE', 100000000 + (nowSec % 400000) * span);
  const roomPrefix = __ENV.ROOM_PREFIX || 'LT' + runId;
  const rooms = [];
  for (let s = 1; s <= SLOTS; s++) rooms.push(roomPrefix + '-' + pad2(s));

  // 서버가 떠 있고 규칙이 시험과 맞는지 먼저 본다.
  const pol = http.get(BASE_URL + '/policy', { headers: auth('preflight'), tags: { name: 'preflight' } });
  if (pol.status !== 200) {
    throw new Error('GET /policy가 ' + pol.status + ' 입니다. 서버가 안 떴거나 BASE_URL이 틀렸습니다: ' + pol.body);
  }
  const p = pol.json();
  if (p.minPartySize > 1 + COMPANIONS) {
    throw new Error('서버 최소 인원이 ' + p.minPartySize + '명인데 신청은 ' + (1 + COMPANIONS) + '명입니다. COMPANIONS를 올리세요');
  }
  console.log('서버 정책: ' + p.name + ' v' + p.version + ', 전환 상태 ' + p.phase + ', 최소 인원 ' + p.minPartySize +
    ', 운영 ' + p.openHour + '~' + p.closeHour + '시');
  if (p.phase !== 'ACTIVE') console.warn('정책 전환 중입니다. 결과가 달라질 수 있습니다.');
  console.log('runId=' + runId + ' startsAt=' + startsAt + ' rooms=' + rooms[0] + '..' + rooms[rooms.length - 1] +
    ' studentBase=' + studentBase);
  return { runId: runId, startsAt: startsAt, studentBase: studentBase, rooms: rooms };
}

// ---- VU 한 명의 한 번 ----

export default function (data) {
  const idx = exec.vu.idInTest - 1;                 // 0 .. USERS-1
  const slotNo = (idx % SLOTS) + 1;
  const slotTag = { slot: pad2(slotNo) };
  const user = String(data.studentBase + idx);
  const companions = [];
  for (let c = 1; c <= COMPANIONS; c++) companions.push({ studentId: String(data.studentBase + USERS * c + idx) });

  const body = JSON.stringify({
    roomId: data.rooms[slotNo - 1],
    startsAt: data.startsAt,
    bidAmount: 0,
    companions: companions,
  });
  const headers = auth(user);
  headers['Idempotency-Key'] = data.runId + '-' + idx;

  const t0 = Date.now();
  const res = http.post(BASE_URL + '/reservations', body, { headers: headers, tags: { name: 'reserve' }, timeout: '30s' });

  if (res.status >= 500 || res.status === 0) {
    serverErrors.add(1);
    confirmed.add(0, slotTag);
    return;
  }
  if (res.status === 429) {
    rateLimited.add(1);
    confirmed.add(0, slotTag);
    return;
  }
  if (res.status !== 202) {
    notAccepted.add(1);
    confirmed.add(0, slotTag);
    console.warn('POST ' + res.status + ' user=' + user + ' ' + res.body);
    return;
  }
  accepted.add(1);

  const ticket = res.json();
  let status = ticket.status;
  let detail = ticket.detail;
  const deadline = t0 + POLL_TIMEOUT_S * 1000;
  while (status === 'PENDING' && Date.now() < deadline) {
    sleep((POLL_INTERVAL_MS * (0.8 + 0.4 * Math.random())) / 1000);
    const r = http.get(BASE_URL + '/tickets/' + ticket.ticketId, { headers: headers, tags: { name: 'ticket' }, timeout: '10s' });
    if (r.status >= 500 || r.status === 0) {
      serverErrors.add(1);
      continue;
    }
    if (r.status === 200) {
      const t = r.json();
      status = t.status;
      detail = t.detail;
    }
  }

  if (status === 'PENDING') {
    lost.add(1);
    confirmed.add(0, slotTag);
    console.warn('유실: ' + POLL_TIMEOUT_S + '초 안에 최종 상태가 안 됨 user=' + user + ' ticket=' + ticket.ticketId);
    return;
  }
  finalLatency.add(Date.now() - t0);
  if (status === 'CONFIRMED') {
    confirmed.add(1, slotTag);
  } else {
    confirmed.add(0, slotTag);
    if (status === 'REJECTED' && (detail === 'SLOT_TAKEN' || detail === 'LOST_FCFS')) {
      rejected.add(1);
    } else {
      rejectedOther.add(1);
      console.warn('예상 밖 결과 ' + status + ' ' + detail + ' user=' + user);
    }
  }
}

// ---- 끝난 뒤: 서버가 보는 점유 슬롯 확인 (클라이언트 집계와 별개의 눈) ----

export function teardown(data) {
  const to = new Date(Date.parse(data.startsAt) + 2 * 3600 * 1000).toISOString().replace('.000Z', 'Z');
  const r = http.get(BASE_URL + '/slots?roomId=' + data.rooms.join(',') + '&from=' + data.startsAt + '&to=' + to,
    { headers: auth('verify'), tags: { name: 'verify' } });
  if (r.status !== 200) {
    console.warn('서버 점유 확인 실패: GET /slots ' + r.status);
    return;
  }
  const taken = r.json();
  const seen = {};
  let dup = 0;
  for (let i = 0; i < taken.length; i++) {
    const key = taken[i].roomId + '@' + taken[i].startsAt;
    if (seen[key]) dup++;
    seen[key] = true;
  }
  serverTaken.add(taken.length);
  serverDouble.add(dup);
  console.log('서버 점유 슬롯 ' + taken.length + '개 (중복 ' + dup + ')');
  const q = http.get(BASE_URL + '/queue', { headers: auth('verify'), tags: { name: 'verify' } });
  if (q.status === 200) console.log('접수 큐 남은 수 ' + q.json().depth);
}

// ---- 요약 ----

function metric(data, name) {
  return data.metrics[name] || null;
}

function val(data, name, key) {
  const m = metric(data, name);
  return m && m.values && m.values[key] !== undefined ? m.values[key] : null;
}

function count(data, name) {
  const v = val(data, name, 'count');
  return v === null ? 0 : v;
}

function ms(v) {
  return v === null ? '-' : v.toFixed(1) + ' ms';
}

export function handleSummary(data) {
  const acc = 'http_req_duration{name:reserve}';
  const accP95 = val(data, acc, 'p(95)');
  const finP95 = val(data, 'final_latency', 'p(95)');
  const perSlot = [];
  let doubleBooked = 0;
  for (let s = 1; s <= SLOTS; s++) {
    const c = count(data, 'confirmed{slot:' + pad2(s) + '}');
    perSlot.push({ slot: pad2(s), confirmed: c });
    if (c > 1) doubleBooked += c - 1;
  }
  const totals = {
    requested: count(data, 'iterations'),
    accepted_202: count(data, 'accepted'),
    confirmed: count(data, 'confirmed'),
    rejected: count(data, 'rejected'),
    rejected_other: count(data, 'rejected_other'),
    lost: count(data, 'lost'),
    server_errors_5xx: count(data, 'server_errors'),
    not_accepted_4xx: count(data, 'not_accepted'),
    rate_limited_429: count(data, 'rate_limited'),
  };
  const accounted = totals.confirmed + totals.rejected + totals.rejected_other + totals.lost +
    totals.server_errors_5xx + totals.not_accepted_4xx + totals.rate_limited_429;
  const pass = {
    accept_p95: accP95 !== null && accP95 < TARGET_ACCEPT_P95_MS,
    final_p95: finP95 !== null && finP95 < TARGET_FINAL_P95_MS,
    lost_zero: totals.lost === 0,
    double_booking_zero: doubleBooked === 0 && count(data, 'server_double_booked') === 0,
    errors_5xx_zero: totals.server_errors_5xx === 0,
    confirmed_as_expected: totals.confirmed === EXPECTED_CONFIRMED,
  };
  const report = {
    scenario: 'QAS-1',
    base_url: BASE_URL,
    users: USERS,
    slots: SLOTS,
    targets: { accept_p95_ms: TARGET_ACCEPT_P95_MS, final_p95_ms: TARGET_FINAL_P95_MS },
    accept_latency_ms: {
      avg: val(data, acc, 'avg'), med: val(data, acc, 'med'), p90: val(data, acc, 'p(90)'),
      p95: accP95, max: val(data, acc, 'max'),
    },
    final_latency_ms: {
      avg: val(data, 'final_latency', 'avg'), med: val(data, 'final_latency', 'med'),
      p90: val(data, 'final_latency', 'p(90)'), p95: finP95, max: val(data, 'final_latency', 'max'),
    },
    totals: totals,
    accounted: accounted,
    confirmed_per_slot: perSlot,
    double_booked_client: doubleBooked,
    server_taken_slots: count(data, 'server_taken_slots'),
    server_double_booked: count(data, 'server_double_booked'),
    pass: pass,
    k6_metrics: data.metrics,
  };

  const L = [];
  L.push('');
  L.push('==== QAS-1 결과 (요청 ' + USERS + '건 / 슬롯 ' + SLOTS + '개) ====');
  L.push('접수 응답  p95 ' + ms(accP95) + '  (목표 <= ' + TARGET_ACCEPT_P95_MS + ' ms)  ' + (pass.accept_p95 ? 'PASS' : 'FAIL') +
    '   avg ' + ms(val(data, acc, 'avg')) + '  med ' + ms(val(data, acc, 'med')) + '  max ' + ms(val(data, acc, 'max')));
  L.push('최종 결과  p95 ' + ms(finP95) + '  (목표 <= ' + TARGET_FINAL_P95_MS + ' ms)  ' + (pass.final_p95 ? 'PASS' : 'FAIL') +
    '   avg ' + ms(val(data, 'final_latency', 'avg')) + '  med ' + ms(val(data, 'final_latency', 'med')) +
    '  max ' + ms(val(data, 'final_latency', 'max')));
  L.push('');
  L.push('요청 ' + totals.requested + ' = 확정 ' + totals.confirmed + ' + 거절 ' + totals.rejected + ' + 기타거절 ' + totals.rejected_other +
    ' + 유실 ' + totals.lost + ' + 5xx ' + totals.server_errors_5xx + ' + 4xx ' + totals.not_accepted_4xx +
    ' + 429 ' + totals.rate_limited_429 + '   (합 ' + accounted + ')');
  L.push('확정 ' + totals.confirmed + ' (기대 ' + EXPECTED_CONFIRMED + ')  ' + (pass.confirmed_as_expected ? 'PASS' : 'FAIL') +
    ' | 유실 ' + totals.lost + '  ' + (pass.lost_zero ? 'PASS' : 'FAIL') +
    ' | 5xx ' + totals.server_errors_5xx + '  ' + (pass.errors_5xx_zero ? 'PASS' : 'FAIL'));
  L.push('');
  L.push('슬롯별 확정 수 (1보다 크면 이중 예약):');
  let line = '';
  for (let i = 0; i < perSlot.length; i++) {
    const e = perSlot[i];
    line += e.slot + ':' + e.confirmed + (e.confirmed > 1 ? '!! DOUBLE BOOKING ' : '  ');
    if ((i + 1) % 10 === 0) { L.push('  ' + line); line = ''; }
  }
  if (line) L.push('  ' + line);
  L.push('이중 예약: 클라이언트 집계 ' + doubleBooked + ', 서버 점유 조회 ' + report.server_double_booked +
    ' (서버가 점유로 답한 슬롯 ' + report.server_taken_slots + '개)  ' + (pass.double_booking_zero ? 'PASS' : 'FAIL'));
  L.push('요약 파일: ' + SUMMARY_FILE);
  L.push('');
  return { stdout: L.join('\n'), [SUMMARY_FILE]: JSON.stringify(report, null, 2) };
}
