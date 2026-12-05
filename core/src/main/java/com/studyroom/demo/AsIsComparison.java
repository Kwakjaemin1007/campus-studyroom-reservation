package com.studyroom.demo;

import com.studyroom.StudyRoomSystem;
import com.studyroom.SystemConfig;
import com.studyroom.asis.ReservationController;
import com.studyroom.asis.ReservationRepository;
import com.studyroom.asis.ReservationService;
import com.studyroom.asis.Response;
import com.studyroom.asis.SsoClient;
import com.studyroom.boundary.ApiResponse;
import com.studyroom.control.allocation.AllocationProcessor;
import com.studyroom.control.allocation.api.PolicyChangedException;
import com.studyroom.control.policy.CreditBettingPolicy;
import com.studyroom.control.policy.api.SwitchStatus;
import com.studyroom.control.reservation.api.TransitionResult;
import com.studyroom.device.credit.LatencyCreditRepository;
import com.studyroom.device.reservation.LatencyReservationRepository;
import com.studyroom.domain.Reservation;
import com.studyroom.domain.ReservationStatus;
import com.studyroom.domain.SlotId;
import com.studyroom.domain.Ticket;
import com.studyroom.sim.SimulatedDb;
import com.studyroom.support.MutableClock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;

/**
 * AS-IS와 TO-BE를 같은 시나리오 세 개(QAS-1 피크, QAS-2 정책 변경, QAS-3 노쇼)로 돌려 표로 비교한다.
 *
 * 이 값들은 한 JVM 안의 메모리 시뮬레이션이다. AWS에서 잰 값이 아니다.
 * DB 지연, 연결 풀 크기, 웹 스레드 수, 재배포 시간은 아래 Params의 가정값이고 출력에 그대로 적는다.
 * TO-BE는 실제 코어(StudyRoomSystem)를 쓰고, 저장소만 AS-IS와 같은 SimulatedDb 비용을 입힌 데코레이터로 끼운다.
 *
 * 실행: ./gradlew :core:run -PmainClass=com.studyroom.demo.AsIsComparison --args="--write" (또는 README의 javac 방식)
 * 값 바꾸기: 인자 key=value (예: dbMs=10 pool=10) 또는 -Dcmp.dbMs=10
 */
public final class AsIsComparison {
    /** 가정값. 필드 이름이 곧 인자 이름이다. */
    public static final class Params {
        public int n = 1000;            // QAS-1 요청 수
        public int slots = 40;          // QAS-1 슬롯(방) 수
        public int dbMs = 5;            // 쿼리 한 번의 지연(L)
        public int pool = 20;           // DB 연결 풀 크기(P)
        public int timeoutMs = 1000;    // 연결 대기 제한(T). 넘으면 503
        public int web = 200;           // 웹 요청 스레드 수(W)
        public int ssoMs = 0;           // AS-IS가 SSO를 부르는 시간(구성원 1명당). 모르는 값이라 0
        public int edgeMs = 10;         // TO-BE 요청 한 건이 접수에서 쓰는 외부 호출(SQS 적재, Redis 조회) 합 가정
        public boolean asisTx = false;  // AS-IS가 reserve 내내 연결을 쥐는가(@Transactional 가정)
        public int rate = 50;           // QAS-2 초당 요청 수
        public int streamSec = 20;      // QAS-2 요청이 들어오는 시간
        public int switchAtSec = 10;    // QAS-2 정책을 바꾸는 시점
        public int redeploySec = 60;    // QAS-2 AS-IS 재배포로 서비스가 내려가는 시간(D). 가정값
        public int switchIdleMs = 2000; // QAS-2 TO-BE 전환이 기다리는 유휴 시간(SystemConfig 기본값)
        public int rooms = 40;          // QAS-3 확정 예약 수(R)
        public int noShowPct = 25;      // QAS-3 노쇼 비율

        public Params copy() {
            Params p = new Params();
            p.n = n; p.slots = slots; p.dbMs = dbMs; p.pool = pool; p.timeoutMs = timeoutMs; p.web = web;
            p.ssoMs = ssoMs; p.edgeMs = edgeMs; p.asisTx = asisTx; p.rate = rate; p.streamSec = streamSec;
            p.switchAtSec = switchAtSec; p.redeploySec = redeploySec; p.switchIdleMs = switchIdleMs;
            p.rooms = rooms; p.noShowPct = noShowPct;
            return p;
        }

        /** 이름=값 하나를 반영한다. 모르는 이름이면 예외. */
        public void set(String key, String value) {
            switch (key) {
                case "n" -> n = Integer.parseInt(value);
                case "slots" -> slots = Integer.parseInt(value);
                case "dbMs" -> dbMs = Integer.parseInt(value);
                case "pool" -> pool = Integer.parseInt(value);
                case "timeoutMs" -> timeoutMs = Integer.parseInt(value);
                case "web" -> web = Integer.parseInt(value);
                case "ssoMs" -> ssoMs = Integer.parseInt(value);
                case "edgeMs" -> edgeMs = Integer.parseInt(value);
                case "asisTx" -> asisTx = Boolean.parseBoolean(value);
                case "rate" -> rate = Integer.parseInt(value);
                case "streamSec" -> streamSec = Integer.parseInt(value);
                case "switchAtSec" -> switchAtSec = Integer.parseInt(value);
                case "redeploySec" -> redeploySec = Integer.parseInt(value);
                case "switchIdleMs" -> switchIdleMs = Integer.parseInt(value);
                case "rooms" -> rooms = Integer.parseInt(value);
                case "noShowPct" -> noShowPct = Integer.parseInt(value);
                default -> throw new IllegalArgumentException("모르는 인자: " + key);
            }
        }

        SimulatedDb newDb() {
            return new SimulatedDb(pool, dbMs, timeoutMs);
        }
    }

    // ---------------------------------------------------------------- 공통

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");   // 한국 시각 09:00
    private static final String ADMIN = "admin:root";

    /** 운영 시간(09~22시 KST) 안의 자리: 다음 날 18:00 KST. 방만 바꿔 쓴다. */
    private static SlotId slot(String room) {
        return new SlotId(room, T0.plusSeconds(3600L * (24 + 9)));
    }

    /** T0에서 시작해 실제 시간만큼 흐르는 시계. 시스템 시계를 그대로 쓰면 날짜에 따라 운영 시간 규칙에 걸린다. */
    private static Clock liveClock() {
        return Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), T0));
    }

    private static SystemConfig toBeConfig(Params p) {
        SystemConfig c = SystemConfig.defaults().withMinPartySize(1);
        return new SystemConfig(c.workers(), c.lockLease(), c.grace(), c.collectWindow(), c.initialCredits(), c.pricing(),
                c.perUserRate(), c.globalRate(), c.maxReceiveCount(), Duration.ofMillis(p.switchIdleMs), c.switchLease(),
                c.initialPolicy(), 1, c.hours(), c.maxPendingPerPerson());
    }

    private static StudyRoomSystem newToBe(Clock clock, SystemConfig cfg, SimulatedDb db) {
        if (db == null) return new StudyRoomSystem(clock, cfg).start();
        return new StudyRoomSystem(clock, cfg, null,
                r -> new LatencyReservationRepository(r, db), c -> new LatencyCreditRepository(c, db)).start();
    }

    private static final class AsIsStack {
        final ReservationRepository repository;
        final ReservationController controller;

        AsIsStack(Params p, SimulatedDb db) {
            SsoClient sso = new SsoClient(p.ssoMs);
            repository = new ReservationRepository(db);
            controller = new ReservationController(new ReservationService(repository, sso, db, p.asisTx), sso);
        }
    }

    private static void sleepMs(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepUntil(long nanoTime) {
        long left;
        while ((left = nanoTime - System.nanoTime()) > 0) {
            try {
                TimeUnit.NANOSECONDS.sleep(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 가까운 순위(nearest-rank) 백분위. 입력은 정렬된 ms 배열. 비어 있으면 NaN. */
    static double pct(double[] sortedMs, double p) {
        if (sortedMs.length == 0) return Double.NaN;
        int idx = (int) Math.ceil(p / 100.0 * sortedMs.length) - 1;
        return sortedMs[Math.max(0, Math.min(sortedMs.length - 1, idx))];
    }

    private static double[] sortedMs(long[] nanos, java.util.function.IntPredicate include) {
        return java.util.stream.IntStream.range(0, nanos.length).filter(include)
                .mapToDouble(i -> nanos[i] / 1e6).sorted().toArray();
    }

    private static String ms(double v) {
        return Double.isNaN(v) ? "-" : String.format("%.0f ms", v);
    }

    private static long doubleBookedSlots(List<Reservation> all) {
        Map<String, Integer> perSlot = new HashMap<>();
        for (Reservation r : all) if (r.status().occupiesSlot()) perSlot.merge(r.slot().key(), 1, Integer::sum);
        return perSlot.values().stream().filter(n -> n > 1).count();
    }

    // ---------------------------------------------------------------- QAS-1 피크

    /** QAS-1 결과 한 시스템 분. 시간은 모두 ms. */
    public static final class Peak {
        public int total;
        public long confirmed, rejected, errors, lost, doubleBooked, dbQueries, dbPoolTimeouts;
        public double[] response = new double[0];   // 정렬됨
        public double[] fin = new double[0];        // 최종 결과를 안 때까지(정렬됨, 끝난 것만)

        public double respP(double p) {
            return pct(response, p);
        }

        public double finP(double p) {
            return pct(fin, p);
        }
    }

    private static final int PENDING = 0;

    /** AS-IS: 웹 스레드 W개가 요청을 받아 컨트롤러를 부른다. */
    public static Peak peakAsIs(Params p) throws Exception {
        SimulatedDb db = p.newDb();
        AsIsStack as = new AsIsStack(p, db);
        ExecutorService web = Executors.newFixedThreadPool(p.web);
        CountDownLatch go = new CountDownLatch(1);
        AtomicLong release = new AtomicLong();
        int[] status = new int[p.n];
        long[] resp = new long[p.n];
        for (int i = 0; i < p.n; i++) {
            final int n = i;
            web.submit(() -> {
                try {
                    go.await();
                    Response r = as.controller.reserve("user:s" + n, "R" + (n % p.slots), slot("R").startsAt(), List.of("s" + n));
                    status[n] = r.status();
                    resp[n] = System.nanoTime() - release.get();
                } catch (Throwable t) {
                    status[n] = 599;
                    resp[n] = System.nanoTime() - release.get();
                }
            });
        }
        release.set(System.nanoTime());
        go.countDown();
        web.shutdown();
        web.awaitTermination(120, TimeUnit.SECONDS);

        Peak out = new Peak();
        out.total = p.n;
        for (int s : status) {
            if (s == 200) out.confirmed++;
            else if (s >= 500) out.errors++;
            else if (s == PENDING) out.lost++;
            else out.rejected++;
        }
        out.response = sortedMs(resp, i -> status[i] != PENDING);
        out.fin = out.response;   // AS-IS는 응답이 곧 최종 결과
        out.doubleBooked = as.repository.all().stream()
                .collect(java.util.stream.Collectors.groupingBy(r -> r.roomId() + r.startsAt(), java.util.stream.Collectors.counting()))
                .values().stream().filter(c -> c > 1).count();
        out.dbQueries = db.queries();
        out.dbPoolTimeouts = db.poolTimeouts();
        return out;
    }

    /** TO-BE: 같은 W개 웹 스레드가 학생 API(접수)를 부르고, 결과는 티켓이 확정/거절이 될 때까지 저장소를 읽어 잰다. */
    public static Peak peakToBe(Params p) throws Exception {
        SimulatedDb db = p.newDb();
        try (StudyRoomSystem sys = newToBe(liveClock(), toBeConfig(p), db)) {
            ExecutorService web = Executors.newFixedThreadPool(p.web);
            CountDownLatch go = new CountDownLatch(1);
            AtomicLong release = new AtomicLong();
            int[] status = new int[p.n];
            long[] resp = new long[p.n];
            long[] fin = new long[p.n];
            Arrays.fill(fin, -1);
            String[] ticket = new String[p.n];
            Queue<Integer> pending = new ConcurrentLinkedQueue<>();
            AtomicInteger responded = new AtomicInteger();

            for (int i = 0; i < p.n; i++) {
                final int n = i;
                web.submit(() -> {
                    try {
                        go.await();
                        sleepMs(p.edgeMs);
                        ApiResponse<Ticket> r = sys.studentApi.reserve("user:s" + n, slot("R" + (n % p.slots)), "key-" + n, 0);
                        status[n] = r.status();
                        resp[n] = System.nanoTime() - release.get();
                        if (r.status() == 202) {
                            ticket[n] = r.body().ticketId();
                            pending.add(n);
                        } else if (r.status() < 500) {
                            fin[n] = resp[n];   // 접수 단계의 거절(409 등)은 응답이 곧 최종 결과
                        }
                    } catch (Throwable t) {
                        status[n] = 599;
                        resp[n] = System.nanoTime() - release.get();
                    } finally {
                        responded.incrementAndGet();
                    }
                });
            }
            // 관찰자: 감싸지 않은 저장소를 직접 읽어 결과가 나온 시각을 적는다(측정이 DB 풀을 쓰지 않는다).
            Thread poller = new Thread(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < deadline) {
                    int size = pending.size();
                    for (int k = 0; k < size; k++) {
                        Integer idx = pending.poll();
                        if (idx == null) break;
                        var found = sys.repository.findById(ticket[idx]);
                        if (found.isPresent() && found.get().status() != ReservationStatus.REQUESTED) {
                            fin[idx] = System.nanoTime() - release.get();
                        } else {
                            pending.add(idx);
                        }
                    }
                    if (responded.get() == p.n && pending.isEmpty()) return;
                    sleepMs(1);
                }
            }, "observer");
            poller.setDaemon(true);
            release.set(System.nanoTime());
            poller.start();
            go.countDown();
            web.shutdown();
            web.awaitTermination(120, TimeUnit.SECONDS);
            poller.join(70_000);

            Peak out = new Peak();
            out.total = p.n;
            for (int i = 0; i < p.n; i++) {
                if (status[i] >= 500) out.errors++;
                else if (status[i] == 202) {
                    if (fin[i] < 0) out.lost++;
                    else if (sys.repository.findById(ticket[i]).orElseThrow().status() == ReservationStatus.CONFIRMED) out.confirmed++;
                    else out.rejected++;
                } else if (status[i] == PENDING) out.lost++;
                else out.rejected++;
            }
            out.response = sortedMs(resp, i -> status[i] != PENDING);
            out.fin = sortedMs(fin, i -> fin[i] >= 0);
            out.doubleBooked = doubleBookedSlots(sys.repository.all());
            out.dbQueries = db.queries();
            out.dbPoolTimeouts = db.poolTimeouts();
            return out;
        }
    }

    // ---------------------------------------------------------------- QAS-2 정책 변경

    /** 일정한 속도로 들어오는 요청 한 줄. */
    private static final class Stream2 {
        final int total;
        final int[] code;        // 응답 코드(4091=POLICY_CHANGED, 4092=POLICY_SWITCHING로 구분해 기록)
        final long[] arrivalNs;  // 스트림 시작 기준 도착 시각
        final long[] respNs;

        Stream2(int total) {
            this.total = total;
            code = new int[total];
            arrivalNs = new long[total];
            respNs = new long[total];
        }
    }

    private static final int POLICY_CHANGED = 4091, POLICY_SWITCHING = 4092;

    /**
     * 요청을 rate/s로 흘려 보내고 switchAt에 action을 실행한다. 요청은 웹 스레드 W개로 처리한다.
     * @param call 요청 번호 → 응답 코드
     */
    private static Stream2 runStream(Params p, IntUnaryOperator call, Runnable atSwitch) throws Exception {
        int total = p.rate * p.streamSec;
        Stream2 s = new Stream2(total);
        ExecutorService web = Executors.newFixedThreadPool(p.web);
        long start = System.nanoTime();
        Thread switcher = new Thread(() -> {
            sleepUntil(start + TimeUnit.SECONDS.toNanos(p.switchAtSec));
            atSwitch.run();
        }, "switcher");
        switcher.start();
        long gap = 1_000_000_000L / p.rate;
        for (int i = 0; i < total; i++) {
            final int n = i;
            long arrival = start + i * gap;
            sleepUntil(arrival);
            s.arrivalNs[n] = arrival - start;
            web.submit(() -> {
                int c;
                try {
                    c = call.applyAsInt(n);
                } catch (Throwable t) {
                    c = 599;
                }
                s.code[n] = c;
                s.respNs[n] = System.nanoTime() - arrival;
            });
        }
        web.shutdown();
        web.awaitTermination(120, TimeUnit.SECONDS);
        switcher.join();
        return s;
    }

    /** QAS-2 결과 한 시스템 분. */
    public static final class Switch {
        public int total;
        public long accepted, policyRejected, otherRejected, errors5xx;
        public double switchSeconds = Double.NaN;       // TO-BE: 전환 요청 → 완료
        public double windowStartSec, windowEndSec;     // 변경이 영향을 준 구간(스트림 기준)
        public long inWindow;                           // 그 구간에 도착한 요청 수
        public double respP95All, respP95Window;
        public long toBeRows, toBeLost, toBeConfirmed, toBePendingBids, toBePolicyChangedRows, toBeOtherRejectedRows;
        public long wouldFailFullRedeploy;              // AS-IS: rate × D (계산값)
    }

    private static void tally(Switch out, Stream2 s) {
        out.total = s.total;
        for (int c : s.code) {
            if (c == 200 || c == 202) out.accepted++;
            else if (c == POLICY_CHANGED || c == POLICY_SWITCHING) out.policyRejected++;
            else if (c >= 500) out.errors5xx++;
            else out.otherRejected++;
        }
        long[] all = s.respNs;
        out.respP95All = pct(sortedMs(all, i -> true), 95);
        List<Double> w = new ArrayList<>();
        for (int i = 0; i < s.total; i++) {
            double t = s.arrivalNs[i] / 1e9;
            if (t >= out.windowStartSec && t < out.windowEndSec) {
                w.add(s.respNs[i] / 1e6);
                out.inWindow++;
            }
        }
        out.respP95Window = pct(w.stream().mapToDouble(Double::doubleValue).sorted().toArray(), 95);
    }

    /** AS-IS: 새 규칙을 넣으려면 재배포해야 하므로, switchAt에 서비스가 내려가고 D초 동안 모든 요청이 503이다. */
    public static Switch switchAsIs(Params p) throws Exception {
        SimulatedDb db = p.newDb();
        AsIsStack as = new AsIsStack(p, db);
        Instant at = slot("R").startsAt();
        Stream2 s = runStream(p,
                n -> as.controller.reserve("user:u" + n, "S" + n, at, List.of("u" + n)).status(),
                () -> as.controller.setUnavailable(true));
        Switch out = new Switch();
        out.windowStartSec = p.switchAtSec;
        out.windowEndSec = p.switchAtSec + p.redeploySec;   // 스트림이 끝나도 서비스는 D초 동안 내려가 있다
        tally(out, s);
        out.wouldFailFullRedeploy = (long) p.rate * p.redeploySec;
        return out;
    }

    /** TO-BE: 관리자 API로 선착순 → 크레딧 베팅을 요청이 흐르는 중에 바꾼다. */
    public static Switch switchToBe(Params p) throws Exception {
        SimulatedDb db = p.newDb();
        try (StudyRoomSystem sys = newToBe(liveClock(), toBeConfig(p), db)) {
            AtomicInteger known = new AtomicInteger(sys.policyRegistry.current().version());   // 앱이 마지막으로 본 정책 버전
            long[] window = new long[2];   // 전환 요청·완료 시각(스트림 시작이 아니라 nanoTime)
            AtomicLong switchMs = new AtomicLong(-1);
            long streamStart = System.nanoTime();
            Stream2 s = runStream(p, n -> {
                sleepMs(p.edgeMs);
                ApiResponse<Ticket> r = sys.studentApi.reserve("user:u" + n, slot("S" + n), "k" + n, 10, List.of(), known.get());
                if (r.status() == 409 && r.error() != null) {
                    if (r.error().startsWith(PolicyChangedException.POLICY_CHANGED)) {
                        // 앱은 사유 코드를 보고 정책을 다시 읽는다. 이 요청은 새 규칙으로 다시 신청해야 하는 거절이다.
                        known.set(sys.queryApi.policy("user:u" + n).body().version());
                        return POLICY_CHANGED;
                    }
                    if (r.error().startsWith(PolicyChangedException.POLICY_SWITCHING)) return POLICY_SWITCHING;
                }
                return r.status();
            }, () -> {
                window[0] = System.nanoTime();
                ApiResponse<String> res = sys.adminApi.switchPolicy(ADMIN, CreditBettingPolicy.NAME);
                if (res.status() != 202) throw new IllegalStateException("전환 요청 실패: " + res.status() + " " + res.error());
                long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < giveUp) {
                    SwitchStatus st = sys.policySwitch.status(res.body()).orElseThrow();
                    if (st.state() == SwitchStatus.State.COMPLETED) {
                        window[1] = System.nanoTime();
                        switchMs.set(TimeUnit.NANOSECONDS.toMillis(window[1] - window[0]));
                        return;
                    }
                    if (st.state() == SwitchStatus.State.FAILED) throw new IllegalStateException("전환 실패: " + st.message());
                    sleepMs(2);
                }
                throw new IllegalStateException("전환이 60초 안에 끝나지 않았다");
            });
            sys.awaitQuiescent(30_000);

            Switch out = new Switch();
            out.windowStartSec = (window[0] - streamStart) / 1e9;
            out.windowEndSec = (window[1] - streamStart) / 1e9;
            out.switchSeconds = switchMs.get() / 1000.0;
            tally(out, s);
            List<Reservation> rows = sys.repository.all();
            out.toBeRows = rows.size();
            out.toBeLost = out.accepted - rows.size();
            for (Reservation r : rows) {
                switch (r.status()) {
                    case CONFIRMED, CHECKED_IN, COMPLETED -> out.toBeConfirmed++;
                    case REQUESTED -> out.toBePendingBids++;
                    case REJECTED -> {
                        if (AllocationProcessor.POLICY_CHANGED.equals(r.reason())) out.toBePolicyChangedRows++;
                        else out.toBeOtherRejectedRows++;
                    }
                    default -> out.toBeOtherRejectedRows++;
                }
            }
            return out;
        }
    }

    /** 구조 집계(측정 아님): 새 배정 규칙을 넣을 때 고쳐야 하는 파일 수를 소스에서 센다. */
    public static final class CodeChange {
        public boolean sourcesFound;
        public List<String> asIsFiles = new ArrayList<>();
        public List<String> toBeFiles = new ArrayList<>();
    }

    public static CodeChange codeChange() {
        CodeChange cc = new CodeChange();
        Path core = Path.of("core/src/main/java");
        if (!Files.isDirectory(core)) core = Path.of("src/main/java");
        if (!Files.isDirectory(core)) return cc;
        cc.sourcesFound = true;
        cc.asIsFiles = filesContaining(core.resolve("com/studyroom/asis"), "assignFirstCome(");
        List<String> all = new ArrayList<>(filesContaining(core, "new CreditBettingPolicy("));
        Path app = Path.of("app/src/main/java");
        if (Files.isDirectory(app)) all.addAll(filesContaining(app, "new CreditBettingPolicy("));
        cc.toBeFiles = all;
        return cc;
    }

    private static List<String> filesContaining(Path root, String needle) {
        List<String> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            // 이 비교 측정 코드(demo)는 세지 않는다. 검색어 문자열이 자기 소스에 들어 있다.
            for (Path f : files.filter(x -> x.toString().endsWith(".java") && !x.toString().contains("/demo/")).sorted().toList()) {
                if (Files.readString(f).contains(needle)) out.add(f.getFileName().toString());
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    // ---------------------------------------------------------------- QAS-3 노쇼

    /** QAS-3 결과 한 시스템 분. */
    public static final class NoShow {
        public int reservations, noShows, attendees;
        public int released;                 // 노쇼로 풀려 다시 잡을 수 있게 된 방
        public int secondTries, secondOk, secondRejected409;
        public int attendeesCheckedIn = -1;  // -1: 입실 기능 없음
        public int attendeesStillHeld = -1;  // 유예가 지난 뒤에도 자리를 지킨 사람 수
        public int emptyMinutesPerNoShow;    // 시작부터 다른 사람이 쓸 수 있게 되기까지(재배정은 15분 시점)
        public int releaseAfterMinutes = -1; // 노쇼로 풀리는 시점(시작 후 분). 설정값에서 계산
        public int secondStudentCheckedIn = -1;
    }

    private static final int SECOND_AT_MIN = 15;

    private static boolean isNoShow(int i, Params p) {
        // 결정적 선택: 앞에서부터 noShowPct%가 아니라 매 100/pct번째를 노쇼로 둔다(25%면 4번째마다)
        int every = Math.max(1, 100 / Math.max(1, p.noShowPct));
        return i % every == 0;
    }

    public static NoShow noShowAsIs(Params p) {
        SimulatedDb db = p.newDb();
        AsIsStack as = new AsIsStack(p, db);
        Instant at = slot("R").startsAt();
        NoShow out = new NoShow();
        out.reservations = p.rooms;
        List<Integer> noShows = new ArrayList<>();
        for (int i = 0; i < p.rooms; i++) {
            if (as.controller.reserve("user:r" + i, "R" + i, at, List.of("r" + i)).status() != 200) throw new IllegalStateException("사전 예약 실패");
            if (isNoShow(i, p)) noShows.add(i);
        }
        out.noShows = noShows.size();
        out.attendees = p.rooms - noShows.size();
        // 15분 뒤 두 번째 학생. AS-IS는 노쇼를 알 방법이 없어 방은 계속 예약됨 상태다.
        for (int i : noShows) {
            out.secondTries++;
            Response r = as.controller.reserve("user:late" + i, "R" + i, at, List.of("late" + i));
            if (r.status() == 200) out.secondOk++;
            else if (r.status() == 409) out.secondRejected409++;
        }
        out.released = out.secondOk;
        out.emptyMinutesPerNoShow = (int) SlotId.LENGTH.toMinutes();   // 아무도 못 써서 슬롯 전체
        return out;
    }

    public static NoShow noShowToBe(Params p) throws Exception {
        MutableClock clock = new MutableClock(T0);
        try (StudyRoomSystem sys = newToBe(clock, toBeConfig(p), null)) {
            NoShow out = new NoShow();
            out.reservations = p.rooms;
            List<String> ids = new ArrayList<>();
            List<Integer> noShows = new ArrayList<>(), attendees = new ArrayList<>();
            for (int i = 0; i < p.rooms; i++) {
                ApiResponse<Ticket> r = sys.studentApi.reserve("user:r" + i, slot("R" + i), "k" + i, 0);
                if (r.status() != 202) throw new IllegalStateException("사전 예약 실패: " + r.status());
                ids.add(r.body().ticketId());
                (isNoShow(i, p) ? noShows : attendees).add(i);
            }
            sys.awaitQuiescent(20_000);
            out.noShows = noShows.size();
            out.attendees = attendees.size();
            Instant start = slot("R").startsAt();

            // 시작 2분 뒤: 온 사람은 QR로 입실한다.
            clock.set(start.plus(Duration.ofMinutes(2)));
            out.attendeesCheckedIn = 0;
            for (int i : attendees) {
                if (sys.qrDevice.onRawScan("RSV:" + ids.get(i), clock.instant()) == TransitionResult.APPLIED) out.attendeesCheckedIn++;
            }
            // 유예(설정값)가 지난 시점에 타이머가 도착한다.
            Duration grace = sys.config.grace();
            clock.set(start.plus(grace));
            sys.scheduler.tick();
            out.releaseAfterMinutes = (int) grace.toMinutes();
            for (int i : noShows) {
                Reservation r = sys.repository.findById(ids.get(i)).orElseThrow();
                if (r.status() == ReservationStatus.CANCELED && "NO_SHOW".equals(r.reason())) out.released++;
            }
            out.attendeesStillHeld = 0;
            for (int i : attendees) {
                if (sys.repository.findById(ids.get(i)).orElseThrow().status() == ReservationStatus.CHECKED_IN) out.attendeesStillHeld++;
            }

            // 시작 15분 뒤: 두 번째 학생이 남은 시간을 신청한다.
            clock.set(start.plus(Duration.ofMinutes(SECOND_AT_MIN)));
            Map<Integer, String> second = new HashMap<>();
            for (int i : noShows) {
                out.secondTries++;
                ApiResponse<Ticket> r = sys.studentApi.reserve("user:late" + i, slot("R" + i), "late" + i, 0);
                if (r.status() == 202) second.put(i, r.body().ticketId());
                else if (r.status() == 409) out.secondRejected409++;
            }
            sys.awaitQuiescent(20_000);
            out.secondStudentCheckedIn = 0;
            for (var e : second.entrySet()) {
                if (sys.repository.findById(e.getValue()).orElseThrow().status() == ReservationStatus.CONFIRMED) {
                    out.secondOk++;
                    if (sys.qrDevice.onRawScan("RSV:" + e.getValue(), clock.instant()) == TransitionResult.APPLIED) out.secondStudentCheckedIn++;
                }
            }
            out.emptyMinutesPerNoShow = SECOND_AT_MIN;
            return out;
        }
    }

    // ---------------------------------------------------------------- 출력

    private static final class Table {
        final StringBuilder sb = new StringBuilder("| 지표 | AS-IS | TO-BE |\n| --- | --- | --- |\n");

        Table row(String name, Object asIs, Object toBe) {
            sb.append("| ").append(name).append(" | ").append(asIs).append(" | ").append(toBe).append(" |\n");
            return this;
        }

        @Override
        public String toString() {
            return sb.toString();
        }
    }

    private static String fmtSec(double s) {
        return Double.isNaN(s) ? "-" : String.format("%.1f초", s);
    }

    /** 세 시나리오를 모두 돌려 마크다운 문서를 만든다. */
    public static String run(Params p, boolean withSensitivity) throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# AS-IS와 TO-BE 비교 측정\n\n");
        md.append("> 이 값은 한 JVM 안의 메모리 시뮬레이션으로 잰 것이다. AWS(SQS, Redis, RDS, EventBridge)에서 잰 값이 아니다.\n");
        md.append("> DB 지연, 연결 풀, 웹 스레드 수, 재배포 시간은 모두 가정값이고 아래에 적었다. 같은 코드를 다른 가정으로 돌리면 숫자가 달라진다.\n\n");
        md.append("생성일: ").append(LocalDate.now(ZoneId.of("Asia/Seoul"))).append("\n\n");

        md.append("## 측정 조건 (가정값)\n\n");
        md.append("| 항목 | 값 | 비고 |\n| --- | --- | --- |\n");
        md.append("| 쿼리 한 번의 지연 L | ").append(p.dbMs).append(" ms | AS-IS와 TO-BE 저장소가 같은 값을 쓴다(가정) |\n");
        md.append("| DB 연결 풀 P | ").append(p.pool).append("개 | 두 시스템이 한 풀을 나눠 쓴다(TO-BE는 접수와 워커가 같은 풀을 쓴다) |\n");
        md.append("| 연결 대기 제한 T | ").append(p.timeoutMs).append(" ms | 넘으면 AS-IS는 503, TO-BE는 접수 오류(5xx)로 센다 |\n");
        md.append("| 웹 요청 스레드 W | ").append(p.web).append("개 | 두 시스템이 같은 크기의 풀로 요청을 받는다 |\n");
        md.append("| AS-IS의 SSO 호출 | ").append(p.ssoMs).append(" ms/명 | 실제 값을 몰라 0으로 둠. 키우면 AS-IS가 불리해진다 |\n");
        md.append("| AS-IS 연결 점유 방식 | ").append(p.asisTx ? "reserve 내내 점유(@Transactional 가정)" : "쿼리마다 빌렸다 반납").append(" | 실제 AS-IS가 어느 쪽인지 모른다. 쿼리마다 반납이 AS-IS에 유리한 쪽이다 |\n");
        md.append("| TO-BE 접수의 외부 호출 | ").append(p.edgeMs).append(" ms/요청 | SQS 적재, Redis 조회 합 가정(연결 풀 미사용). 메모리 큐라 0이 되는 것을 막으려고 넣음 |\n");
        md.append("| 시계 | 실제 시계(QAS-1, 2) / 가짜 시계(QAS-3) | 운영 시간 규칙 때문에 \"지금\"을 한국 시각 09:00으로 고정하고 그 뒤로는 실제 시간만큼 흐르게 함 |\n");
        md.append("| QAS-2 요청 | ").append(p.rate).append("건/초 × ").append(p.streamSec).append("초 | ").append(p.switchAtSec).append("초 시점에 정책 변경 |\n");
        md.append("| AS-IS 재배포 시간 D | ").append(p.redeploySec).append("초 | **재배포 시간은 가정값**이다. 무중단 배포(롤링)를 쓰면 0에 가까워진다 |\n");
        md.append("| TO-BE 전환 유휴 대기 | ").append(p.switchIdleMs).append(" ms | SystemConfig 기본값 |\n\n");

        System.out.println("QAS-1 측정 중...");
        Peak a1 = peakAsIs(p);
        Peak t1 = peakToBe(p);
        md.append("## QAS-1 피크 (").append(p.n).append("명이 슬롯 ").append(p.slots).append("개에 동시 요청, 슬롯당 ").append(p.n / p.slots).append("명)\n\n");
        md.append(new Table()
                .row("요청 수", a1.total, t1.total)
                .row("응답까지 p50", ms(a1.respP(50)), ms(t1.respP(50)))
                .row("응답까지 p95", ms(a1.respP(95)), ms(t1.respP(95)))
                .row("응답까지 p99", ms(a1.respP(99)), ms(t1.respP(99)))
                .row("응답까지 max", ms(a1.respP(100)), ms(t1.respP(100)))
                .row("최종 결과를 알 때까지 p50", ms(a1.finP(50)), ms(t1.finP(50)))
                .row("최종 결과를 알 때까지 p95", ms(a1.finP(95)), ms(t1.finP(95)))
                .row("최종 결과를 알 때까지 max", ms(a1.finP(100)), ms(t1.finP(100)))
                .row("확정", a1.confirmed, t1.confirmed)
                .row("거절(409 등)", a1.rejected, t1.rejected)
                .row("오류(5xx, 시간 초과)", a1.errors, t1.errors)
                .row("유실(최종 상태 없음)", a1.lost, t1.lost)
                .row("이중 예약", a1.doubleBooked, t1.doubleBooked)
                .row("DB 쿼리 수", a1.dbQueries, t1.dbQueries)
                .row("DB 연결 대기 초과", a1.dbPoolTimeouts, t1.dbPoolTimeouts));
        md.append("\n응답 시간은 요청을 동시에 푼 순간부터 클라이언트가 응답을 받을 때까지다. AS-IS의 응답은 200/409/503이고 곧 최종 결과다. ")
                .append("TO-BE의 응답은 202(접수) 또는 접수 단계 거절이고, 최종 결과는 번호표가 확정/거절이 될 때까지 저장소를 읽어 쟀다(약 1ms 간격). ")
                .append("두 시스템은 같은 웹 스레드 수를 쓰므로 스레드가 모자라 줄 서는 시간도 응답 시간에 들어 있다. ")
                .append("TO-BE는 요청 하나를 배정하는 데 쿼리를 여러 번 쓰므로(위 \"DB 쿼리 수\") 접수 응답은 빠르게 받아도 최종 결과는 풀을 나눠 쓰느라 늦어진다. ")
                .append("연결을 오래 쥐지 않는 기본 가정에서는 두 시스템의 응답 시간 차이가 크지 않고, 차이는 아래 표처럼 AS-IS가 연결을 오래 쥘수록 벌어진다.\n\n");

        if (withSensitivity) {
            md.append("### QAS-1 가정을 바꿔 본 결과\n\n");
            md.append("AS-IS가 어느 가정에 얼마나 민감한지 보려고 가정만 바꿔 같은 시나리오를 다시 돌렸다.\n\n");
            md.append("| 가정 | AS-IS 응답 p95 | AS-IS 503 | TO-BE 응답 p95 | TO-BE 오류 | TO-BE 최종 p95 |\n| --- | --- | --- | --- | --- | --- |\n");
            String[][] variants = {
                    {"기본값", ""},
                    {"풀 P=10", "pool=10"},
                    {"SSO 50ms + 요청 내내 연결 점유", "ssoMs=50 asisTx=true"},
                    {"SSO 50ms + 점유 + 풀 P=10", "ssoMs=50 asisTx=true pool=10"},
            };
            for (String[] v : variants) {
                Params q = p.copy();
                if (!v[1].isEmpty()) for (String kv : v[1].split(" ")) q.set(kv.split("=")[0], kv.split("=")[1]);
                System.out.println("QAS-1 민감도: " + v[0]);
                Peak a = v[1].isEmpty() ? a1 : peakAsIs(q);
                Peak t = v[1].isEmpty() ? t1 : peakToBe(q);
                md.append("| ").append(v[0]).append(" | ").append(ms(a.respP(95))).append(" | ").append(a.errors)
                        .append(" | ").append(ms(t.respP(95))).append(" | ").append(t.errors).append(" | ").append(ms(t.finP(95))).append(" |\n");
            }
            md.append("\n");
        }

        System.out.println("QAS-2 측정 중(약 " + 2 * p.streamSec + "초)...");
        Switch a2 = switchAsIs(p);
        Switch t2 = switchToBe(p);
        CodeChange cc = codeChange();
        md.append("## QAS-2 정책 변경 (").append(p.rate).append("건/초 × ").append(p.streamSec).append("초, ")
                .append(p.switchAtSec).append("초 시점에 선착순에서 크레딧 베팅으로)\n\n");
        md.append(new Table()
                .row("요청 수", a2.total, t2.total)
                .row("접수·처리됨(200/202)", a2.accepted, t2.accepted)
                .row("변경 중 5xx 실패", a2.errors5xx + " (재배포 " + p.redeploySec + "초 중 전부 503)", t2.errors5xx)
                .row("정책 사유 거절(POLICY_CHANGED/SWITCHING, 앱이 처리하는 업무 거절)", a2.policyRejected + " (해당 없음)", t2.policyRejected)
                .row("변경 구간", String.format("%d초 시점부터 %d초간(가정값)", p.switchAtSec, p.redeploySec),
                        String.format("%.1f초 ~ %.1f초", t2.windowStartSec, t2.windowEndSec))
                .row("변경에 걸린 시간", p.redeploySec + "초 (가정값, 서비스 중단)", fmtSec(t2.switchSeconds) + " (측정, 서비스 계속)")
                .row("변경 구간에 도착한 요청 수 / 응답 p95",
                        a2.inWindow + "건 / " + ms(a2.respP95Window) + " (즉시 503이라 빠르지만 실패다)", t2.inWindow + "건 / " + ms(t2.respP95Window))
                .row("전체 응답 p95", ms(a2.respP95All), ms(t2.respP95All))
                .row("스트림이 끝난 뒤에도 재배포가 계속되면 실패할 요청(계산: 초당 요청 × D)",
                        a2.wouldFailFullRedeploy + "건 (계산값, 측정 아님)", "-")
                .row("TO-BE 최종 상태: 확정 / 베팅 접수(마감 대기) / 정책 변경으로 거절 / 기타 거절",
                        "-", t2.toBeConfirmed + " / " + t2.toBePendingBids + " / " + t2.toBePolicyChangedRows + " / " + t2.toBeOtherRejectedRows)
                .row("TO-BE 유실(202를 받았는데 저장소에 없음)", "-", t2.toBeLost));
        md.append("\nAS-IS는 요청이 들어오는 ").append(p.streamSec).append("초 안에 재배포가 끝나지 않으므로, 변경 시점 이후 도착한 요청이 모두 503이다. ")
                .append("TO-BE의 앱은 마지막으로 본 정책 버전을 보내고, 어긋나면 409 POLICY_CHANGED를 받아 정책을 다시 읽는다(업무 거절이며 5xx가 아니다). ")
                .append("전환 뒤의 신청은 베팅 접수라 마감 시각까지 \"베팅 접수\" 상태로 남는다(정상).\n\n");

        md.append("### 새 배정 규칙을 추가할 때 고칠 곳 (구조 집계, 측정 아님)\n\n");
        if (cc.sourcesFound) {
            md.append(new Table()
                    .row("선착순 규칙이 들어 있어 고쳐야 하는 기존 파일",
                            cc.asIsFiles.size() + "개 (" + String.join(", ", cc.asIsFiles) + ")",
                            cc.toBeFiles.size() + "개 (" + String.join(", ", cc.toBeFiles) + "): 정책을 만드는 곳")
                    .row("새로 만드는 파일", "0개 (같은 서비스를 고침)", "1개 (IAllocationPolicy 구현 클래스)")
                    .row("재배포", "필요 (서비스 코드가 바뀐다)", "정책 클래스를 포함한 배포 1회는 필요. 단, 다른 클래스는 안 바뀌고, 이미 있는 정책 사이의 전환은 재배포 없이 관리자 API로 한다"));
            md.append("\nAS-IS 칸은 `assignFirstCome(` 호출이 들어 있는 asis 패키지 파일 수, TO-BE 칸은 기존 정책을 `new`로 만드는 소스 파일 수를 세었다. 세는 방식이 거칠어서 \"고쳐야 하는 파일의 정확한 수\"가 아니라 규칙이 코드 몇 곳에 박혀 있는지의 지표다.\n\n");
        } else {
            md.append("소스 경로를 찾지 못해 집계하지 않았다(저장소 루트에서 실행해야 한다).\n\n");
        }

        System.out.println("QAS-3 측정 중...");
        NoShow a3 = noShowAsIs(p);
        NoShow t3 = noShowToBe(p);
        SystemConfig cfg = toBeConfig(p);
        md.append("## QAS-3 노쇼 (확정 ").append(p.rooms).append("건, 노쇼 ").append(p.noShowPct).append("%, 가짜 시계)\n\n");
        md.append(new Table()
                .row("확정 예약 / 노쇼 / 온 사람", a3.reservations + " / " + a3.noShows + " / " + a3.attendees,
                        t3.reservations + " / " + t3.noShows + " / " + t3.attendees)
                .row("노쇼로 풀려 다시 잡을 수 있게 된 방", a3.released + " / " + a3.noShows, t3.released + " / " + t3.noShows)
                .row("노쇼가 풀리는 시점", "없음(풀리지 않음)", "시작 + " + cfg.grace().toMinutes() + "분 (설정값 grace)")
                .row("시작 " + SECOND_AT_MIN + "분 뒤 두 번째 학생 성공", a3.secondOk + " / " + a3.secondTries, t3.secondOk + " / " + t3.secondTries)
                .row("두 번째 학생 409", a3.secondRejected409, t3.secondRejected409)
                .row("노쇼 방이 비어 있던 시간(건당)", a3.emptyMinutesPerNoShow + "분 (슬롯 전체, 아무도 못 씀)",
                        t3.emptyMinutesPerNoShow + "분 (시작~재예약. 풀린 시점은 " + t3.releaseAfterMinutes + "분)")
                .row("온 사람 입실 처리", "기능 없음(상태가 RESERVED뿐)", t3.attendeesCheckedIn + " / " + t3.attendees)
                .row("유예가 지난 뒤에도 자리를 지킨 온 사람", "해당 없음", t3.attendeesStillHeld + " / " + t3.attendees)
                .row("재예약한 학생의 입실", "해당 없음", t3.secondStudentCheckedIn + " / " + t3.secondOk));
        md.append("\nTO-BE의 \"비어 있던 시간\"은 두 번째 학생이 신청한 시점(").append(SECOND_AT_MIN).append("분)이다. 방이 다시 잡을 수 있는 상태가 된 것은 유예(")
                .append(cfg.grace().toMinutes()).append("분)가 지난 때이므로, 신청이 더 빨랐다면 더 줄어든다. ")
                .append("이 시나리오의 시간 흐름은 가짜 시계로 정했고 DB 지연은 넣지 않았다(시간 규칙을 보는 시나리오다).\n\n");

        md.append("## 한계\n\n");
        md.append("- 모두 한 JVM 안의 메모리 시뮬레이션이다. AWS에서 잰 값이 아니다. AWS 측정은 따로 한다.\n");
        md.append("- DB 지연 L, 연결 풀 P, 대기 제한 T, 웹 스레드 W, SSO 지연, AS-IS 연결 점유 방식, 재배포 시간 D는 모두 가정이다. 위 \"가정을 바꿔 본 결과\" 표로 민감도를 보였다.\n");
        md.append("- AS-IS는 팀이 알려진 사실로 복원한 모델이다. 실제 AS-IS 코드를 돌린 것이 아니다.\n");
        md.append("- TO-BE의 SQS·Redis·EventBridge는 메모리 구현이라 지연이 없다. 접수 쪽만 edgeMs로 가정을 넣었고, 워커 쪽 네트워크 지연은 넣지 않았다(TO-BE에 유리한 쪽).\n");
        md.append("- TO-BE는 접수 응답이 빠른 대신 최종 결과가 늦을 수 있다. 위 표에서 \"최종 결과를 알 때까지\" 값을 같이 본다.\n");
        md.append("- 한 번 돌린 값이라 실행마다 조금씩 다르다. 방향(누가 빠른가, 0인가)만 믿고 정확한 ms는 믿지 않는다.\n");
        return md.toString();
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, java.nio.charset.StandardCharsets.UTF_8));
        Params p = new Params();
        boolean write = false;
        for (Map.Entry<Object, Object> e : System.getProperties().entrySet()) {
            String k = String.valueOf(e.getKey());
            if (k.startsWith("cmp.")) p.set(k.substring(4), String.valueOf(e.getValue()));
        }
        for (String a : args) {
            if (a.equals("--write")) write = true;
            else if (a.contains("=")) p.set(a.substring(0, a.indexOf('=')), a.substring(a.indexOf('=') + 1));
            else throw new IllegalArgumentException("모르는 인자: " + a);
        }
        String md = run(p, true);
        System.out.println();
        System.out.println(md);
        if (write) {
            Path out = Path.of("docs/measurements/asis-vs-tobe.md");
            Files.createDirectories(out.getParent());
            Files.writeString(out, md);
            System.out.println("저장: " + out.toAbsolutePath());
        }
    }
}
