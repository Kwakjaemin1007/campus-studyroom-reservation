# 화면 ↔ 서버 API 계약

화면(`frontend/src/api/adapters/*`)이 보내는 HTTP 요청과 Spring 서버(`app/.../web/*Controller.java`)가 받는 요청을 한 줄씩 맞춰 본 표다.
서버 쪽 기준은 코어 `boundary/*Api.java`와 컨트롤러 소스이고, 데모 서버(`src/demo/demoServer.ts`)가 같은 동작을 하는지도 함께 적었다.

자동 점검: `cd frontend && npx vitest run src/api/contract.test.ts` — 어댑터를 기록용 fetch로 돌려 실제로 보내는 요청을 모으고,
컨트롤러 소스의 매핑·`@RequestHeader`·`@RequestParam`·`@RequestBody`, core의 record·enum과 필드 이름 단위로 비교한다(Spring 없이 돈다).
떠 있는 서버에 대한 점검: `npm run check:api` (읽기 요청만 보낸다).

기준 경로: 화면은 `/api` 아래로 요청하고(`VITE_API_BASE`), 개발 서버(Vite)가 `/api`를 떼고 Spring(`VITE_API_TARGET`, 기본 `http://localhost:8080`)으로 넘긴다. Spring에는 `/api` 접두사가 없다.
인증: 모든 요청에 `Authorization: Bearer {토큰}`(토큰 = `user:{학번}[:{우선순위}]` 또는 `admin:{id}`)을 붙인다. 서버는 `Bearer ` 접두사를 떼고 `StubSsoAuthAdapter`로 검증한다. 예외는 QR 기기 웹훅(토큰 없음).

## 엔드포인트

판정: OK = 어댑터·서버·데모가 맞음. 불일치가 있었던 줄은 아래 "불일치와 조치"의 번호를 적었다.

| # | 호출 (어댑터) | 요청 | Spring | 성공 응답 | 오류 | 데모 | 판정 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | `POST /reservations` (`reservationAdapter.reserve`) | 헤더 `Authorization`, `Idempotency-Key`(필수). 본문 `{roomId, startsAt(ISO), bidAmount?, companions:[{studentId}], policyVersion?}` | `ReservationController.reserve` | 202 `{ticketId, status, detail}` | 400 `OUTSIDE_HOURS:`·`SLOT_ENDING:`·`TOO_FAR_AHEAD:`·`EXAM_NOT_OPEN:`·`EXAM_BIDDING_CLOSED:`·`NOT_ENROLLED:{학번}`·인원 부족·중복 / 401 / 409 마감 슬롯, `POLICY_CHANGED:`, `POLICY_SWITCHING:` / 429 + `Retry-After` / 503 | 429·503만 흉내 내지 않음 | M5 (데모 고침) |
| 2 | `GET /tickets/{ticketId}` (`getTicket`) | `Authorization` | `ReservationController.ticket` | 200 `{ticketId, status: PENDING·CONFIRMED·REJECTED·CANCELED, detail}`. 모르는 id도 PENDING | 401 | 같음 | OK |
| 3 | `GET /reservations/{id}` (`getDetail`) | `Authorization` | `QueryController.reservation` | 200 `ReservationView`(상태 6가지, `members[]` 포함) | 401 / 403(남의 예약, 동행은 가능) / 404(큐 대기 중이거나 없음 → 어댑터가 null) | 같음 | OK |
| 4 | `DELETE /reservations/{id}` (`cancel`) | `Authorization` | `ReservationController.cancel` | 200, 본문 없음 | 401 / 403 / 404 / 409(취소할 수 없는 상태 → `not_cancelable`) | 같음 | OK |
| 5 | `GET /policy` (`policyStatus.getStatus`) | `Authorization` | `QueryController.policy` | 200 `PolicyView {name, version, timing, phase, graceSeconds, collectWindowSeconds, maxSlotsPerDay, minPartySize, openHour, closeHour, examPeriods[]}` | 401. 404면 어댑터가 unsupported | 같음 | OK |
| 6 | `GET /slots?roomId=A,B&from=&to=` (`slotBoard.getTaken`) | `Authorization`, 쿼리 `roomId`(쉼표), `from`, `to`(ISO) | `QueryController.slots` | 200 `[{roomId, startsAt, taken:true}]` 차 있는 슬롯만 | 400 형식·기간(8일 초과) / 401 | 같음 | OK |
| 7 | `GET /credits/me` (`credits.getBalance`) | `Authorization` | `QueryController.credits` | 200 `{balance, held, renewsAt}` | 401 | 같음 | OK |
| 8 | `GET /queue` (`queue.getLoad`) | `Authorization` | `QueryController.queue` | 200 `{depth}` | 401 | 같음 | OK |
| 9 | `GET /admin/policy` (`getActivePolicy`) | `Authorization`(관리자) | `AdminPolicyController.current` | 200 `{name, version}` | 401 / 403 | 같음 | OK |
| 10 | `POST /admin/policy/switch` (`requestSwitch`) | `Authorization`(관리자). 본문 `{target}` | `AdminPolicyController.switchPolicy` | 202, 본문은 **따옴표 없는 평문** switchId. 어댑터가 JSON 해석에 실패하면 문자열로 읽는다(`toSwitchId`) | 400 모르는 정책 / 401 / 403 / 409 진행 중·접수 창 열림·같은 정책 | 같음(평문) | OK |
| 11 | `GET /admin/policy/switch/{id}` (`getSwitchProgress`) | `Authorization`(관리자) | `AdminPolicyController.status` | 200 `SwitchStatus {switchId, target, state, fromVersion, toVersion, message, requestedAt, finishedAt}` | 401 / 403 / 404 | 같음 | OK |
| 12 | `POST /admin/exam-periods` (`registerExamPeriod`) | `Authorization`(관리자). 본문 `{start, end, policy}`(날짜 `YYYY-MM-DD`) | `AdminPolicyController.registerExamPeriod` | 201 `{period:{id,start,end,policy}, canceled}` | 400 날짜·겹침·모르는 정책 / 401 / 403 / 409 | 응답 `period`에 `timing`·`maxSlotsPerDay`가 더 있었음 | M6 (데모 고침) |
| 13 | `GET /admin/exam-periods` (`listExamPeriods`) | `Authorization`(관리자) | `AdminPolicyController.examPeriods` | 200 `[{id,start,end,policy}]` | 401 / 403 | 같음 | OK |
| 14 | `DELETE /admin/exam-periods/{id}` (`cancelExamPeriod`) | `Authorization`(관리자) | `AdminPolicyController.cancelExamPeriod` | 200 `{refunded}`(바로 취소·환불한 보류 입찰 수) | 401 / 403 / 404 / 409 | 화면은 본문을 쓰지 않는다 | OK |
| 15 | `POST /devices/qr/scan` (`qrDevice.checkIn`·`scanRaw`) | **`Authorization` 없음**. 본문 `{payload:"RSV:{예약 id}", roomId?}` | `QrDeviceController.scan` | 200 `{checkedIn, result: APPLIED·NO_OP·NOT_FOUND·TOO_EARLY·TOO_LATE·WRONG_ROOM}` | 400 `{error}`(형식 오류 → 어댑터가 `INVALID_QR` 결과로 바꿈) | 같음 | OK |

서버 엔드포인트 15개를 어댑터가 모두 쓴다(안 쓰는 엔드포인트 없음). 어댑터가 부르는 경로 중 서버에 없는 것도 없다.

## 오류 응답과 헤더

| 항목 | 서버 | 화면 |
| --- | --- | --- |
| 컨트롤러가 만든 오류 | `ApiResponses.toHttp` → 상태 코드 + `{"error": "..."}` | `httpClient`가 `error`(없으면 `message`)를 `serverMessage`로 읽는다. 평문 본문이면 그 문자열 |
| Spring이 만든 오류(JSON 파싱 실패 400, 모르는 경로 404, 메서드 불일치 405, 415, 500) | `{timestamp, status, error:"Bad Request", path}` 꼴. `message`는 기본 설정에서 빠진다 | 상태 코드로 종류를 정하고 `error`를 문구로 쓴다 |
| 상태 → 종류 | 400·422 validation, 401 unauthorized, 403 forbidden, 404·405 not_found, 409 conflict, 429 rate_limited, 502·503·504 unavailable, 나머지 server | |
| 409 구분 | 문구 앞 코드: `POLICY_CHANGED`, `POLICY_SWITCHING`, 그 밖은 마감 슬롯 | `reservationAdapter`가 앞 코드로 갈라 `policy_changed`·`policy_switching`·`slot_closed` |
| `Retry-After` | 429에 초 단위로 붙는다 | `parseRetryAfter`. 개발 서버 프록시는 같은 출처라 그대로 읽힌다. 다른 출처에서 직접 붙으면 `CorsConfig`가 `exposedHeaders("Retry-After")`로 열어 둔다 |
| 날짜·시각 | Spring Boot 기본: `Instant`·`LocalDate`는 ISO 문자열 | `toDate`가 ISO 문자열과 epoch 초를 모두 받는다 |
| 지원 안 하는 조회 | 없음(15개 모두 있음) | 404면 `unsupported`로 처리하는 코드가 있으나 지금 서버에서는 타지 않는다 |

## 불일치와 조치

경로·메서드·헤더·쿼리·본문 필드·응답 필드 이름·enum 값은 어댑터와 서버가 **모두 맞았다**(자동 점검 28개가 통과). 아래는 그 밖에 찾은 어긋남이다.

| # | 어긋남 | 어느 쪽이 틀렸나 | 조치 |
| --- | --- | --- | --- |
| M1 | 서버에 CORS 설정이 없었다. 화면을 다른 주소(빌드 파일 호스팅, 개발 서버 직접 호출)에서 열면 `Authorization`·`Idempotency-Key` 때문에 사전 요청이 막히고, `Retry-After`도 읽히지 않는다 | 서버 | `app/.../config/CorsConfig.java` 추가. 허용 주소는 `studyroom.cors.allowed-origins`(기본 `http://localhost:5173`, 쉼표로 여러 개). 메서드 GET·POST·DELETE·OPTIONS, 헤더 `Authorization`·`Content-Type`·`Idempotency-Key`·`Accept`, 노출 헤더 `Retry-After` |
| M2 | Vite 프록시(`changeOrigin`)가 브라우저의 `Origin`(`localhost:5173`, 터널 주소 등)을 그대로 넘긴다. M1 뒤에는 Spring이 허용 목록에 없는 주소(예: `127.0.0.1:5173`, `*.trycloudflare.com`)를 교차 출처로 보고 **403 Invalid CORS request**로 거절한다 | 화면(개발 서버 설정) | `vite.config.ts` 프록시가 `Origin` 헤더를 떼고 넘긴다 |
| M3 | 프록시 대상 주소 환경 변수가 `VITE_BACKEND_ORIGIN`(문서화 안 됨)뿐이었다 | 화면 | `VITE_API_TARGET`을 쓰고 예전 이름도 받는다. `.env.local`도 읽는다 |
| M4 | 서버에 붙는 실행 명령이 따로 없었고, 서버가 떠 있는지·응답 모양이 맞는지 확인하는 방법이 없었다 | 화면 | `npm run dev:api`(데모 끔, 프록시), `npm run check:api`(읽기 위주 요청과 CORS 점검) |
| M5 | 데모가 `POST /reservations`에서 `policyVersion` 불일치(409 `POLICY_CHANGED:`)와 마감형 정책 전환 중(409 `POLICY_SWITCHING:`)을 거절하지 않았다. 서버(`ReservationIntake.submit`)는 거절한다 | 데모 | `demoServer.ts` 접수에 같은 두 검사를 추가(순서도 같게: 운영 규칙 → 정책 버전 → 전환 중 → 마감 슬롯) |
| M6 | 데모의 `POST /admin/exam-periods` 응답 `period`에 `timing`·`maxSlotsPerDay`가 들어 있었다. 서버(`IExamCalendar.Registration`)는 `{id,start,end,policy}`만 준다. 두 값은 `GET /policy`의 `examPeriods`에만 있다 | 데모 | 데모 응답을 서버와 같게 줄였다. 화면은 등록 응답에서 이 값을 쓰지 않는다 |
| M7 | 노쇼 유예·접수 창이 분 단위(`grace-minutes`, `collect-window-minutes`)뿐이라 시연에서 노쇼 해제·베팅 마감을 보려면 10분을 기다려야 했다 | 서버 설정 | `studyroom.grace-seconds`, `studyroom.collect-window-seconds`(정하면 분 값 대신 쓴다) 추가. 값은 `GET /policy`로 화면에 내려가므로 화면 문구도 따라간다 |

## 서버와 데모의 차이(고장이 아니라 설정·구조의 차이)

- 접수 창: 서버 기본 10분, 데모 60초. 시연에서 같게 하려면 서버를 `--studyroom.collect-window-seconds=60`으로 띄운다.
- 데모는 상태를 브라우저 localStorage에, 서버는 메모리에 둔다. 서버를 다시 띄우면 서버 쪽 예약이 사라지는데, 화면의 "내 예약" 목록(`studyroom.tickets.v1.*`)은 이 브라우저에 남아 있어 모르는 번호표를 계속 조회한다(서버는 모르는 id에도 PENDING을 준다). 서버를 다시 띄웠으면 화면의 로그아웃 후 다시 로그인하거나 브라우저 저장소를 지운다.
- 내 예약 목록은 서버 조회가 아니라 이 브라우저가 기억한 번호표다(목록 조회 엔드포인트가 없다). 다른 브라우저에서 한 신청은 보이지 않는다. 데모도 같다.
- 데모는 429(유입 제한)·503·동시성을 흉내 내지 않는다.
- 서버의 접수·배정은 별도 스레드(워커 16개, 메모리 큐)가 처리한다. 데모는 다음 요청 때 처리한다. 화면은 어느 쪽이든 번호표를 폴링하므로 같게 동작한다.

## 어디까지 확인했나

- 확인함(자동): 위 15개 요청이 컨트롤러 소스의 매핑·헤더·쿼리·본문 필드와 맞는다. DTO 16개의 필드 이름과 enum 6곳이 core record·enum과 같다. 일부러 경로·메서드·쿼리·헤더·본문 필드·record 필드·enum 값을 하나씩 틀리게 해서 점검이 실패하는 것도 확인했다.
- 확인함(수동, Spring 아님): 컨트롤러 로직을 그대로 옮긴 JDK HTTP 서버(저장소에는 없음)에 코어를 올리고(Jackson 2.16), Vite 프록시를 거쳐 실제 어댑터로 예약(동행 포함)→확정→상세→취소, 지금 시간 자리 예약→QR 입실(WRONG_ROOM·CHECKED_IN)·노쇼 해제, 정책 전환, 베팅 낙찰과 크레딧 차감, 시험 기간 등록·겹침 거절·취소, 401·403·409 오류를 돌려 봤다. 같은 시나리오를 데모 서버에 돌려 결과가 같음을 확인했다.
- 확인 못 함: Spring MVC·Jackson(Boot 설정)이 위 응답을 실제로 그렇게 직렬화하는지, `CorsConfig`가 컴파일되고 사전 요청에 응답하는지. 맥북에서 `./gradlew :app:bootRun` 후 `npm run check:api`로 확인한다.
