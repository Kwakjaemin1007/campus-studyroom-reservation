// 떠 있는 Spring 서버에 읽기 위주의 요청을 보내 화면이 기대하는 응답 모양인지 확인한다.
//   npm run check:api                      (기본 http://localhost:8080)
//   VITE_API_TARGET=http://192.168.0.5:8080 npm run check:api
// 예약·정책 전환처럼 상태를 바꾸는 요청은 보내지 않는다. 유일한 예외는 존재하지 않는 예약 id 로 보내는 QR 스캔(NOT_FOUND 가 정상)이다.
const base = (process.env.VITE_API_TARGET || process.env.VITE_BACKEND_ORIGIN || 'http://localhost:8080').replace(/\/+$/, '');
const student = 'Bearer user:202400001:0';
const admin = 'Bearer admin:check';

let failed = 0;
function report(ok, name, detail = '') {
  if (!ok) failed++;
  console.log(`${ok ? 'OK  ' : 'FAIL'} ${name}${detail ? `  ${detail}` : ''}`);
}

async function call(method, path, { auth, body } = {}) {
  const headers = { Accept: 'application/json' };
  if (auth) headers.Authorization = auth;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await fetch(base + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await res.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = text;
  }
  return { status: res.status, data };
}

const has = (obj, keys) => obj && typeof obj === 'object' && keys.every((k) => k in obj);

try {
  const now = new Date();
  const from = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate())).toISOString();
  const to = new Date(Date.parse(from) + 86_400_000).toISOString();

  let r = await call('GET', '/policy', { auth: student });
  report(r.status === 200 && has(r.data, ['name', 'version', 'timing', 'phase', 'graceSeconds', 'collectWindowSeconds', 'minPartySize', 'openHour', 'closeHour', 'examPeriods']), 'GET /policy', `status=${r.status}`);
  if (r.status === 200) console.log(`     정책=${r.data.name} v${r.data.version} 판정=${r.data.timing} 유예=${r.data.graceSeconds}s 접수창=${r.data.collectWindowSeconds}s`);

  r = await call('GET', '/policy');
  report(r.status === 401 && typeof r.data?.error === 'string', 'GET /policy (토큰 없음) -> 401 {error}', `status=${r.status}`);

  r = await call('GET', `/slots?roomId=ENG-KC-1&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`, { auth: student });
  report(r.status === 200 && Array.isArray(r.data), 'GET /slots', `status=${r.status}`);

  r = await call('GET', '/credits/me', { auth: student });
  report(r.status === 200 && has(r.data, ['balance', 'held', 'renewsAt']), 'GET /credits/me', `status=${r.status}`);

  r = await call('GET', '/queue', { auth: student });
  report(r.status === 200 && has(r.data, ['depth']), 'GET /queue', `status=${r.status}`);

  r = await call('GET', '/tickets/R-not-exist', { auth: student });
  report(r.status === 200 && r.data?.status === 'PENDING', 'GET /tickets/{모르는 id} -> PENDING', `status=${r.status}`);

  r = await call('GET', '/reservations/R-not-exist', { auth: student });
  report(r.status === 404, 'GET /reservations/{모르는 id} -> 404', `status=${r.status}`);

  r = await call('GET', '/admin/policy', { auth: admin });
  report(r.status === 200 && has(r.data, ['name', 'version']), 'GET /admin/policy (관리자)', `status=${r.status}`);

  r = await call('GET', '/admin/policy', { auth: student });
  report(r.status === 403, 'GET /admin/policy (학생) -> 403', `status=${r.status}`);

  r = await call('GET', '/admin/exam-periods', { auth: admin });
  report(r.status === 200 && Array.isArray(r.data), 'GET /admin/exam-periods', `status=${r.status}`);

  r = await call('GET', '/admin/policy/switch/SW-not-exist', { auth: admin });
  report(r.status === 404, 'GET /admin/policy/switch/{모르는 id} -> 404', `status=${r.status}`);

  r = await call('POST', '/devices/qr/scan', { body: { payload: 'RSV:R-not-exist' } });
  report(r.status === 200 && r.data?.checkedIn === false && r.data?.result === 'NOT_FOUND', 'POST /devices/qr/scan (모르는 예약) -> NOT_FOUND', `status=${r.status}`);

  r = await call('POST', '/devices/qr/scan', { body: { payload: 'garbage' } });
  report(r.status === 400 && typeof r.data?.error === 'string', 'POST /devices/qr/scan (형식 오류) -> 400 {error}', `status=${r.status}`);

  // 브라우저가 Origin 을 붙여 보내는 경우(CORS 설정 확인). 허용 주소는 studyroom.cors.allowed-origins.
  const origin = process.env.CHECK_ORIGIN || 'http://localhost:5173';
  const pre = await fetch(`${base}/reservations`, {
    method: 'OPTIONS',
    headers: { Origin: origin, 'Access-Control-Request-Method': 'POST', 'Access-Control-Request-Headers': 'authorization,content-type,idempotency-key' },
  });
  report(pre.status === 200 && pre.headers.get('access-control-allow-origin') === origin, `CORS 사전 요청 (Origin ${origin})`, `status=${pre.status}`);
  const exposed = (await fetch(`${base}/policy`, { headers: { Origin: origin, Authorization: student } })).headers.get('access-control-expose-headers') ?? '';
  report(/retry-after/i.test(exposed), 'CORS 노출 헤더에 Retry-After', `expose=${exposed || '(없음)'}`);
} catch (e) {
  console.error(`서버(${base})에 연결하지 못했습니다: ${e instanceof Error ? e.message : e}`);
  console.error('먼저 저장소 루트에서 ./gradlew :app:bootRun 으로 서버를 띄워 주세요.');
  process.exit(2);
}

console.log(failed === 0 ? '\n모두 통과' : `\n실패 ${failed}건`);
process.exit(failed === 0 ? 0 : 1);
