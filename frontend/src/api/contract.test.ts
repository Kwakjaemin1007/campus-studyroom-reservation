/// <reference types="node" />
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { createApi } from '@/api';
import { StubSsoSession } from '@/auth/stubSsoSession';

/**
 * 계약 점검: 어댑터가 실제로 보내는 요청이 Spring 컨트롤러 소스에 선언된 것과 맞는지 Spring 없이 확인한다.
 *
 *  1. 어댑터를 기록용 fetch 로 돌려 (메서드, 경로, 쿼리, 헤더, 본문 키)를 모은다.
 *  2. app 모듈 컨트롤러 소스에서 @GetMapping 등과 @RequestHeader/@RequestParam/@RequestBody 를 읽는다.
 *  3. 어댑터가 부르는 모든 요청이 서버에 있는지, 서버의 모든 엔드포인트를 어댑터가 쓰는지 비교한다.
 *  4. dto/backend.ts 의 응답 모양을 core 의 record·enum 과 필드 이름 단위로 비교한다.
 *
 * 소스를 정규식으로 읽으므로 컨트롤러가 지금과 다른 선언 방식을 쓰면(예: @RequestMapping(method=...)) 읽지 못했다고 실패한다.
 * 그때는 이 파일의 parseController 를 고친다. 문서: docs/api-contract.md
 */

const REPO_ROOT = fileURLToPath(new URL('../../../', import.meta.url));
const WEB_DIR = `${REPO_ROOT}app/src/main/java/com/studyroom/app/web/`;
const BOUNDARY_DIR = `${REPO_ROOT}core/src/main/java/com/studyroom/boundary/`;
const hasServerSources = existsSync(WEB_DIR) && existsSync(BOUNDARY_DIR);

/* ───────── 서버 소스 읽기 ───────── */

interface ServerEndpoint {
  readonly method: string;
  /** 클래스 경로를 합친 템플릿. 예: /admin/policy/switch/{switchId} */
  readonly path: string;
  readonly file: string;
  readonly headers: readonly string[];
  readonly params: readonly string[];
  /** @RequestBody 타입 이름(없으면 null) */
  readonly bodyType: string | null;
}

function read(path: string): string {
  return readFileSync(path, 'utf8');
}

function stripComments(src: string): string {
  return src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:"])\/\/.*$/gm, '$1');
}

const MAPPING = /@(Get|Post|Put|Patch|Delete)Mapping\(\s*(?:(?:value|path)\s*=\s*)?"([^"]*)"[^)]*\)/g;

function parseController(file: string): ServerEndpoint[] {
  const src = stripComments(read(`${WEB_DIR}${file}`));
  const classAt = src.search(/\bclass\s+\w+/);
  const prefixMatch = /@RequestMapping\(\s*(?:(?:value|path)\s*=\s*)?"([^"]*)"/.exec(src.slice(0, classAt));
  const prefix = prefixMatch?.[1] ?? '';

  const found: ServerEndpoint[] = [];
  for (const m of src.matchAll(MAPPING)) {
    const start = (m.index ?? 0) + m[0].length;
    const bodyAt = src.indexOf('{', start); // 어노테이션 문자열 안의 {id} 는 위 정규식이 이미 지나갔다
    const signature = src.slice(start, bodyAt);
    const names = (annotation: string) =>
      [...signature.matchAll(new RegExp(`@${annotation}\\(\\s*(?:(?:value|name)\\s*=\\s*)?"([^"]+)"`, 'g'))].map((x) => x[1] as string);
    found.push({
      method: (m[1] as string).toUpperCase(),
      path: prefix + (m[2] as string),
      file,
      headers: names('RequestHeader'),
      params: names('RequestParam'),
      bodyType: /@RequestBody\s+([\w.]+)/.exec(signature)?.[1] ?? null,
    });
  }

  // 읽지 못한 매핑 어노테이션이 있으면 조용히 빠뜨리지 않고 실패시킨다(클래스 위의 @RequestMapping 은 제외).
  const all = [...src.slice(classAt).matchAll(/@(?:Get|Post|Put|Patch|Delete|Request)Mapping\b/g)].length;
  if (all !== found.length) {
    throw new Error(`${file}: 매핑 어노테이션 ${all}개 중 ${found.length}개만 읽었습니다. parseController 가 이 선언 방식을 모릅니다.`);
  }
  return found;
}

function serverEndpoints(): ServerEndpoint[] {
  return readdirSync(WEB_DIR)
    .filter((f) => f.endsWith('Controller.java'))
    .sort()
    .flatMap(parseController);
}

/* ───────── Java record·enum 읽기 ───────── */

/** 깊이 0 의 쉼표로 나눈다(제네릭 안의 쉼표는 무시) */
function splitTop(text: string, sep: string): string[] {
  const out: string[] = [];
  let depth = 0;
  let cur = '';
  for (const ch of text) {
    if ('<([{'.includes(ch)) depth++;
    if ('>)]}'.includes(ch)) depth--;
    if (ch === sep && depth === 0) {
      out.push(cur);
      cur = '';
    } else cur += ch;
  }
  if (cur.trim()) out.push(cur);
  return out.map((s) => s.trim()).filter(Boolean);
}

interface Component {
  readonly name: string;
  readonly type: string;
}

function javaFiles(): string[] {
  const coreMain = `${REPO_ROOT}core/src/main/java/com/studyroom/`;
  // asis(AS-IS 비교용 옛 구조)·sim(비교용 DB 비용 모델)·demo는 서버 API가 아니므로 빼고 읽는다.
  // asis에는 같은 이름의 enum ReservationStatus가 따로 있다.
  const skip = new Set([`${coreMain}asis/`, `${coreMain}sim/`, `${coreMain}demo/`]);
  const walk = (dir: string): string[] =>
    readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
      if (e.isDirectory()) {
        const sub = `${dir}${e.name}/`;
        return skip.has(sub) ? [] : walk(sub);
      }
      return e.name.endsWith('.java') ? [`${dir}${e.name}`] : [];
    });
  return [...walk(coreMain), ...readdirSync(WEB_DIR).filter((f) => f.endsWith('.java')).map((f) => `${WEB_DIR}${f}`)];
}

let javaSource: string | null = null;
function allJava(): string {
  javaSource ??= javaFiles().map((f) => stripComments(read(f))).join('\n');
  return javaSource;
}

/** record 이름 → 구성 요소. 이름이 겹치는 record 가 없다고 가정한다(그렇지 않으면 실패시킨다). */
function recordOf(name: string): Component[] {
  const simple = name.split('.').pop() as string;
  const matches = [...allJava().matchAll(new RegExp(`\\brecord\\s+${simple}\\s*(?:<[^>]*>)?\\s*\\(`, 'g'))];
  if (matches.length !== 1) throw new Error(`record ${simple} 를 ${matches.length}곳에서 찾았습니다(1곳이어야 합니다)`);
  const src = allJava();
  let i = (matches[0]?.index ?? 0) + (matches[0]?.[0].length ?? 0);
  let depth = 1;
  const start = i;
  while (depth > 0 && i < src.length) {
    if (src[i] === '(') depth++;
    if (src[i] === ')') depth--;
    i++;
  }
  return splitTop(src.slice(start, i - 1), ',').map((c) => {
    const parts = c.replace(/@\w+(\([^)]*\))?\s*/g, '').trim().split(/\s+(?=\S+$)/);
    return { name: parts[1] as string, type: parts[0] as string };
  });
}

function enumOf(name: string): string[] {
  const simple = name.split('.').pop() as string;
  const all = [...allJava().matchAll(new RegExp(`\\benum\\s+${simple}\\s*\\{([^}]*)\\}`, 'g'))];
  if (all.length !== 1) throw new Error(`enum ${simple} 를 ${all.length}곳에서 찾았습니다(1곳이어야 합니다)`);
  return splitTop(((all[0] as RegExpMatchArray)[1] as string).split(';')[0] as string, ',').map((s) => s.trim());
}

/* ───────── TS DTO 읽기 ───────── */

interface TsField {
  readonly name: string;
  readonly optional: boolean;
  readonly type: string;
}

function tsInterface(name: string): TsField[] {
  const src = read(fileURLToPath(new URL('./dto/backend.ts', import.meta.url))).replace(/\/\*[\s\S]*?\*\//g, '');
  const m = new RegExp(`export interface ${name}\\s*\\{`).exec(src);
  if (!m) throw new Error(`interface ${name} 를 backend.ts 에서 찾지 못했습니다`);
  let i = m.index + m[0].length;
  let depth = 1;
  const start = i;
  while (depth > 0 && i < src.length) {
    if (src[i] === '{') depth++;
    if (src[i] === '}') depth--;
    i++;
  }
  const body = src.slice(start, i - 1).replace(/\/\/.*$/gm, '');
  return splitTop(body.replace(/\n/g, ' '), ';').map((f) => {
    const mm = /^(\w+)(\?)?\s*:\s*([\s\S]+)$/.exec(f);
    if (!mm) throw new Error(`${name}: 필드를 읽지 못했습니다: ${f}`);
    return { name: mm[1] as string, optional: mm[2] === '?', type: (mm[3] as string).trim() };
  });
}

function tsLiterals(type: string): string[] {
  return [...type.matchAll(/'([A-Z_]+)'/g)].map((x) => x[1] as string);
}

/* ───────── 어댑터가 보내는 요청 기록 ───────── */

interface Sent {
  readonly method: string;
  readonly path: string;
  readonly query: readonly string[];
  readonly headers: Readonly<Record<string, string>>;
  readonly body: unknown;
}

async function recordAdapterCalls(): Promise<Sent[]> {
  const calls: Sent[] = [];
  const fetchImpl = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input), 'http://contract.local');
    calls.push({
      method: (init?.method ?? 'GET').toUpperCase(),
      path: url.pathname.replace(/^\/api(?=\/)/, ''),
      query: [...url.searchParams.keys()],
      headers: (init?.headers ?? {}) as Record<string, string>,
      body: init?.body ? (JSON.parse(String(init.body)) as unknown) : undefined,
    });
    return new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
  }) as typeof fetch;

  const session = new StubSsoSession(null);
  session.signIn('user:202400001:0');
  const api = createApi({ baseUrl: '/api', session, fetchImpl, timeoutMs: 2000 });

  const slot = { roomId: 'ENG-KC-1', startsAt: new Date('2026-12-07T05:00:00Z') };
  const attempt = async (run: () => Promise<unknown>) => {
    try {
      await run();
    } catch {
      // 기록용 응답({})은 어댑터가 기대하는 모양이 아니라 예외가 날 수 있다. 여기서는 보낸 요청만 본다.
    }
  };

  await attempt(() => api.reservations.reserve({ slot, bidAmount: 10, companions: [{ studentId: '202400002' }], policyVersion: 3 }));
  await attempt(() => api.reservations.getTicket('R-1'));
  await attempt(() => api.reservations.getDetail('R-1'));
  await attempt(() => api.reservations.cancel('R-1'));
  await attempt(() => api.adminPolicy.getActivePolicy());
  await attempt(() => api.adminPolicy.requestSwitch('CREDIT_BETTING'));
  await attempt(() => api.adminPolicy.getSwitchProgress('SW-1'));
  await attempt(() => api.adminPolicy.listExamPeriods());
  await attempt(() => api.adminPolicy.registerExamPeriod({ start: '2026-12-10', end: '2026-12-20', policy: 'CREDIT_BETTING' }));
  await attempt(() => api.adminPolicy.cancelExamPeriod('EX-1'));
  await attempt(() => api.qrDevice.checkIn('R-1', { roomId: 'ENG-KC-1' }));
  await attempt(() => api.policyStatus.getStatus());
  await attempt(() => api.slotBoard.getTaken({ roomIds: ['ENG-KC-1', 'ENG-KC-2'], from: new Date('2026-12-07T00:00:00Z'), to: new Date('2026-12-08T00:00:00Z') }));
  await attempt(() => api.credits.getBalance());
  await attempt(() => api.queue.getLoad());
  return calls;
}

function templateToRegex(template: string): RegExp {
  return new RegExp(`^${template.replace(/\{[^}]+\}/g, '[^/]+')}$`);
}

/** 보낸 본문의 키가 서버 record 에 있는지 확인한다. 목록 필드는 한 단계 안쪽까지 본다. */
function bodyProblems(body: unknown, typeName: string, where: string): string[] {
  if (!body || typeof body !== 'object') return [`${where}: 본문이 객체가 아닙니다`];
  const fields = recordOf(typeName);
  const problems: string[] = [];
  for (const [key, value] of Object.entries(body)) {
    const field = fields.find((f) => f.name === key);
    if (!field) {
      problems.push(`${where}: 본문 필드 "${key}" 를 서버 ${typeName} 이(가) 모릅니다(있는 필드: ${fields.map((f) => f.name).join(', ')})`);
      continue;
    }
    const list = /^List<(\w+)>$/.exec(field.type);
    if (list && Array.isArray(value)) {
      for (const item of value) problems.push(...bodyProblems(item, list[1] as string, `${where}.${key}[]`));
    }
  }
  return problems;
}

/* ───────── 검사 ───────── */

const suite = hasServerSources ? describe : describe.skip;

suite('API 계약: 어댑터 요청 ↔ Spring 컨트롤러 소스', () => {
  const endpoints = hasServerSources ? serverEndpoints() : [];

  it('컨트롤러 소스를 읽었다', () => {
    // 지금 서버는 엔드포인트 15개다. 늘리거나 줄였다면 docs/api-contract.md 와 이 숫자를 함께 고친다.
    expect(endpoints.map((e) => `${e.method} ${e.path}`).sort()).toEqual(
      [
        'DELETE /admin/exam-periods/{id}',
        'DELETE /reservations/{reservationId}',
        'GET /admin/exam-periods',
        'GET /admin/policy',
        'GET /admin/policy/switch/{switchId}',
        'GET /credits/me',
        'GET /policy',
        'GET /queue',
        'GET /reservations/{reservationId}',
        'GET /slots',
        'GET /tickets/{ticketId}',
        'POST /admin/exam-periods',
        'POST /admin/policy/switch',
        'POST /devices/qr/scan',
        'POST /reservations',
      ].sort(),
    );
  });

  it('어댑터가 보내는 모든 요청에 대응하는 서버 엔드포인트가 있다(메서드·경로·쿼리·헤더·본문)', async () => {
    const sent = await recordAdapterCalls();
    expect(sent.length).toBeGreaterThanOrEqual(15);
    const problems: string[] = [];

    for (const s of sent) {
      const where = `${s.method} ${s.path}`;
      const byPath = endpoints.filter((e) => templateToRegex(e.path).test(s.path));
      if (byPath.length === 0) {
        problems.push(`${where}: 서버에 이 경로가 없습니다`);
        continue;
      }
      const ep = byPath.find((e) => e.method === s.method);
      if (!ep) {
        problems.push(`${where}: 서버에는 이 경로가 ${byPath.map((e) => e.method).join('/')} 로만 있습니다`);
        continue;
      }
      for (const q of s.query) if (!ep.params.includes(q)) problems.push(`${where}: 쿼리 "${q}" 를 서버가 받지 않습니다(받는 것: ${ep.params.join(', ') || '없음'})`);
      for (const h of Object.keys(s.headers)) {
        if (['Accept', 'Content-Type'].includes(h)) continue;
        if (!ep.headers.includes(h)) problems.push(`${where}: 헤더 "${h}" 를 서버가 읽지 않습니다(읽는 것: ${ep.headers.join(', ') || '없음'})`);
      }
      // 서버가 Authorization 을 읽는 엔드포인트에는 어댑터가 토큰을 붙여야 한다(기기 웹훅은 읽지 않는다).
      if (ep.headers.includes('Authorization') && !('Authorization' in s.headers)) problems.push(`${where}: 서버는 Authorization 을 읽는데 어댑터가 붙이지 않았습니다`);
      if (!ep.headers.includes('Authorization') && 'Authorization' in s.headers) problems.push(`${where}: 서버가 읽지 않는 Authorization 을 붙였습니다`);
      if (ep.headers.includes('Idempotency-Key') && !('Idempotency-Key' in s.headers)) problems.push(`${where}: Idempotency-Key 가 없습니다`);
      if (ep.bodyType && s.body === undefined) problems.push(`${where}: 서버는 본문(${ep.bodyType})을 요구하는데 보내지 않았습니다`);
      if (!ep.bodyType && s.body !== undefined) problems.push(`${where}: 서버가 받지 않는 본문을 보냈습니다`);
      if (ep.bodyType && s.body !== undefined) problems.push(...bodyProblems(s.body, ep.bodyType, where));
    }
    expect(problems).toEqual([]);
  });

  it('서버의 모든 엔드포인트를 어댑터가 쓴다(화면이 모르는 엔드포인트가 생기면 알린다)', async () => {
    const sent = await recordAdapterCalls();
    const unused = endpoints.filter((e) => !sent.some((s) => s.method === e.method && templateToRegex(e.path).test(s.path)));
    expect(unused.map((e) => `${e.method} ${e.path} (${e.file})`)).toEqual([]);
  });

  it('오류 응답은 {"error": 문자열} 이고 429 에는 Retry-After 가 붙는다', () => {
    const responses = stripComments(read(`${WEB_DIR}ApiResponses.java`));
    expect(responses).toMatch(/Map\.of\("error"/);
    expect(responses).toMatch(/RETRY_AFTER/);
    const qr = stripComments(read(`${WEB_DIR}QrDeviceController.java`));
    expect(qr).toMatch(/Map\.of\("error"/);
    expect(qr).toMatch(/"checkedIn"/);
    expect(qr).toMatch(/"result"/);
  });

  it('화면이 읽는 응답 헤더(Retry-After)와 보내는 헤더를 CORS 설정이 열어 둔다', () => {
    const cors = stripComments(read(`${REPO_ROOT}app/src/main/java/com/studyroom/app/config/CorsConfig.java`));
    expect(cors).toMatch(/exposedHeaders\([^)]*"Retry-After"/);
    for (const h of ['Authorization', 'Idempotency-Key', 'Content-Type']) expect(cors).toContain(`"${h}"`);
    for (const m of ['GET', 'POST', 'DELETE', 'OPTIONS']) expect(cors).toContain(`"${m}"`);
    expect(read(`${REPO_ROOT}app/src/main/resources/application.yml`)).toMatch(/allowed-origins:/);
  });
});

suite('API 계약: 응답 모양(dto/backend.ts) ↔ core record·enum', () => {
  /** TS interface 와 Java record 의 필드 이름을 맞춰 본다. oneWay 면 Java ⊆ TS 만 본다(TS 가 더 넓은 경우). */
  const pairs: { ts: string; java: string; oneWay?: boolean }[] = [
    { ts: 'ReserveBodyDto', java: 'ReserveBody' },
    { ts: 'CompanionDto', java: 'CompanionBody' },
    { ts: 'TicketDto', java: 'Ticket' },
    { ts: 'CurrentPolicyDto', java: 'CurrentPolicy' },
    { ts: 'SwitchBodyDto', java: 'SwitchBody' },
    { ts: 'SwitchStatusDto', java: 'SwitchStatus' },
    { ts: 'QrScanBodyDto', java: 'ScanBody' },
    { ts: 'PolicyStatusDto', java: 'PolicyView' },
    { ts: 'ExamPeriodDto', java: 'ExamPeriodView' },
    { ts: 'ExamPeriodDto', java: 'ExamPeriod', oneWay: true }, // GET /admin/exam-periods 는 ExamPeriod 를 그대로 준다(timing·maxSlotsPerDay 없음)
    { ts: 'ExamPeriodBodyDto', java: 'ExamPeriodRequest' },
    { ts: 'ExamRegistrationDto', java: 'Registration' },
    { ts: 'SlotStateDto', java: 'SlotView' },
    { ts: 'CreditBalanceDto', java: 'CreditView' },
    { ts: 'ReservationDto', java: 'ReservationView' },
    { ts: 'QueueDto', java: 'QueueView' },
  ];

  for (const { ts, java, oneWay } of pairs) {
    it(`${ts} ↔ ${java}`, () => {
      const tsNames = tsInterface(ts).map((f) => f.name).sort();
      const javaNames = recordOf(java).map((c) => c.name).sort();
      const onlyTs = tsNames.filter((n) => !javaNames.includes(n));
      const onlyJava = javaNames.filter((n) => !tsNames.includes(n));
      if (!oneWay) expect(onlyTs, `${ts} 에만 있는 필드(서버가 주지 않는다)`).toEqual([]);
      expect(onlyJava, `${java} 에만 있는 필드(화면이 모른다)`).toEqual([]);
    });
  }

  it('ReservationDto.members ↔ MemberView', () => {
    const members = tsInterface('ReservationDto').find((f) => f.name === 'members');
    const keys = [...(members?.type.matchAll(/(\w+)\s*:/g) ?? [])].map((m) => m[1] as string).sort();
    expect(keys).toEqual(recordOf('MemberView').map((c) => c.name).sort());
  });

  const enums: { ts: string; field: string; java: string }[] = [
    { ts: 'TicketDto', field: 'status', java: 'Ticket.Status' },
    { ts: 'SwitchStatusDto', field: 'state', java: 'SwitchStatus.State' },
    { ts: 'QrScanDto', field: 'result', java: 'TransitionResult' },
    { ts: 'ReservationDto', field: 'status', java: 'ReservationStatus' },
    { ts: 'PolicyStatusDto', field: 'timing', java: 'AllocationTiming' },
    { ts: 'PolicyStatusDto', field: 'phase', java: 'SwitchPhase' },
  ];
  for (const { ts, field, java } of enums) {
    it(`${ts}.${field} 의 값 ↔ enum ${java}`, () => {
      const type = tsInterface(ts).find((f) => f.name === field)?.type ?? '';
      expect(tsLiterals(type).sort()).toEqual(enumOf(java).sort());
    });
  }
});
