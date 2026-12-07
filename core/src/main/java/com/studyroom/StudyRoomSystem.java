package com.studyroom;

import com.studyroom.control.allocation.AllocationProcessor;
import com.studyroom.control.allocation.DeadLetterHandler;
import com.studyroom.control.allocation.ReservationIntake;
import com.studyroom.control.credit.CreditLedger;
import com.studyroom.control.policy.ExamCreditPeriod;
import com.studyroom.control.credit.SemesterCreditPeriod;
import com.studyroom.control.policy.BookingRules;
import com.studyroom.control.policy.ExamCalendar;
import com.studyroom.control.policy.PolicyCatalog;
import com.studyroom.control.policy.PolicyRegistry;
import com.studyroom.control.policy.PolicySwitchManager;
import com.studyroom.control.policy.RegularPolicyHolds;
import com.studyroom.control.policy.api.IAllocationPolicy;
import com.studyroom.control.reservation.CheckInService;
import com.studyroom.control.reservation.NoShowTimeoutHandler;
import com.studyroom.control.reservation.OutboxPublisher;
import com.studyroom.control.reservation.OutboxRelay;
import com.studyroom.control.reservation.ReservationLifecycle;
import com.studyroom.control.reservation.ReservationQueryService;
import com.studyroom.control.reservation.SessionEndHandler;
import com.studyroom.control.credit.api.ICreditRepository;
import com.studyroom.control.reservation.api.INotifier;
import com.studyroom.control.reservation.api.IReservationRepository;
import com.studyroom.device.allocation.InMemoryAdmissionQueue;
import com.studyroom.device.allocation.InMemorySlotLock;
import com.studyroom.device.reservation.InMemorySlotStatusCache;
import com.studyroom.device.credit.InMemoryCreditRepository;
import com.studyroom.device.member.StubSsoAuthAdapter;
import com.studyroom.device.policy.InMemoryActivePolicyStore;
import com.studyroom.device.policy.InMemoryExamPeriodStore;
import com.studyroom.device.policy.InMemorySwitchStateStore;
import com.studyroom.device.timer.InMemoryDelayedMessageScheduler;
import com.studyroom.device.reservation.InMemoryReservationRepository;
import com.studyroom.device.reservation.QrCheckInAdapter;
import com.studyroom.device.reservation.RecordingNotificationAdapter;
import com.studyroom.boundary.AdminPolicyApi;
import com.studyroom.boundary.QueryApi;
import com.studyroom.boundary.RateLimiter;
import com.studyroom.boundary.StudentReservationApi;
import com.studyroom.domain.DelayedMessage;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 조립 루트. Device를 전부 메모리 구현으로 끼워 한 프로세스에서 시스템 전체를 띄운다.
 * 테스트와 데모가 이것을 쓴다. AWS에 올릴 때는 app 모듈의 Spring 설정이 같은 조립을
 * SQS·Redis·RDS·EventBridge 구현으로 한다.
 */
public final class StudyRoomSystem implements AutoCloseable {
    public final Clock clock;
    public final SystemConfig config;

    // Device
    public final InMemoryAdmissionQueue queue;
    public final InMemorySlotLock slotLock = new InMemorySlotLock();
    public final InMemorySlotStatusCache slotCache = new InMemorySlotStatusCache();
    public final InMemoryReservationRepository repository;
    public final InMemoryDelayedMessageScheduler scheduler;
    public final StubSsoAuthAdapter sso = new StubSsoAuthAdapter();
    public final RecordingNotificationAdapter notifications = new RecordingNotificationAdapter();
    public final QrCheckInAdapter qrDevice;

    // Control — 변경 용이성
    public final PolicyRegistry policyRegistry;
    public final PolicySwitchManager policySwitch;
    public final InMemorySwitchStateStore switchState = new InMemorySwitchStateStore();
    public final CreditLedger credits;
    public final InMemoryExamPeriodStore examStore = new InMemoryExamPeriodStore();
    public final ExamCalendar examCalendar;
    public final BookingRules bookingRules;

    // Control — 가용성
    public final ReservationLifecycle lifecycle;
    public final CheckInService checkIn;
    public final NoShowTimeoutHandler noShowHandler;
    public final SessionEndHandler sessionEndHandler;
    public final OutboxRelay outboxRelay;
    public final ReservationQueryService reservationQuery;

    // Control — 성능
    public final ReservationIntake intake;
    public final AllocationProcessor processor;
    public final DeadLetterHandler deadLetterHandler;

    // Boundary
    public final StudentReservationApi studentApi;
    public final AdminPolicyApi adminApi;
    public final QueryApi queryApi;

    public StudyRoomSystem(Clock clock, SystemConfig config) {
        this(clock, config, null);
    }

    /** @param notifierOverride 알림 Adapter를 다른 구현으로 갈아 끼울 때 (QAS-4 확인용). null이면 기본 구현 */
    public StudyRoomSystem(Clock clock, SystemConfig config, INotifier notifierOverride) {
        this(clock, config, notifierOverride, null, null);
    }

    /**
     * 저장소를 데코레이터로 감싸 끼우는 조립(AS-IS 비교 측정에서 DB 지연을 입힐 때만 쓴다).
     * 필드 repository는 감싸지 않은 메모리 저장소 그대로라 검증 코드는 지연 없이 읽는다.
     *
     * @param repositoryDecorator Control이 쓰는 예약 저장소를 감싸는 함수. null이면 그대로
     * @param creditDecorator     크레딧 저장소를 감싸는 함수. null이면 그대로
     */
    public StudyRoomSystem(Clock clock, SystemConfig config, INotifier notifierOverride,
                           UnaryOperator<IReservationRepository> repositoryDecorator,
                           UnaryOperator<ICreditRepository> creditDecorator) {
        this.clock = clock;
        this.config = config;
        INotifier notifier = notifierOverride != null ? notifierOverride : notifications;

        queue = new InMemoryAdmissionQueue(clock, config.maxReceiveCount(), 20);
        repository = new InMemoryReservationRepository(clock);
        IReservationRepository repo = repositoryDecorator == null ? repository : repositoryDecorator.apply(repository);
        ICreditRepository creditRepo = new InMemoryCreditRepository();
        if (creditDecorator != null) creditRepo = creditDecorator.apply(creditRepo);
        scheduler = new InMemoryDelayedMessageScheduler(clock, config.maxReceiveCount());

        List<IAllocationPolicy> policies = PolicyCatalog.standard(config.pricing());   // 새 정책은 PolicyCatalog에 한 줄
        policyRegistry = new PolicyRegistry(policies, config.initialPolicy(),
                new InMemoryActivePolicyStore(), new ReentrantReadWriteLock(), examStore);
        SemesterCreditPeriod semester = new SemesterCreditPeriod();
        // 크레딧은 시험 기간마다 초기화, 노쇼 패널티는 학기 단위
        credits = new CreditLedger(creditRepo, config.initialCredits(), clock,
                new ExamCreditPeriod(semester, examStore));
        bookingRules = new BookingRules(config.hours(), examStore, BookingRules.DEFAULT_DAYS_AHEAD, config.maxPendingPerPerson());

        OutboxPublisher publisher = new OutboxPublisher(repo, scheduler, notifier, credits);
        lifecycle = new ReservationLifecycle(repo, publisher, scheduler, slotCache, credits, clock, config.grace());
        checkIn = new CheckInService(lifecycle);
        noShowHandler = new NoShowTimeoutHandler(lifecycle);
        sessionEndHandler = new SessionEndHandler(lifecycle);
        outboxRelay = new OutboxRelay(repo, publisher);
        reservationQuery = new ReservationQueryService(repo);

        processor = new AllocationProcessor(queue, slotLock, slotCache, policyRegistry, lifecycle, reservationQuery, scheduler, clock,
                config.workers(), config.lockLease(), config.collectWindow(), semester, bookingRules);

        // 마감 대기는 접수 창 길이에 전환 임대만큼 여유를 더한다.
        policySwitch = new PolicySwitchManager(policyRegistry, processor, switchState,
                new RegularPolicyHolds(reservationQuery, examStore), clock, config.switchIdleWait(), config.switchLease(),
                config.collectWindow().plus(config.switchLease()));
        intake = new ReservationIntake(queue, slotCache, reservationQuery, clock, config.minPartySize(), policyRegistry, policySwitch,
                bookingRules);
        examCalendar = new ExamCalendar(policyRegistry, examStore, reservationQuery, lifecycle, clock, config.switchLease());

        // 아래(Device)에서 위(Control)로는 이벤트로만 올라온다.
        scheduler.onMessage(DelayedMessage.Type.NO_SHOW, noShowHandler::onGraceExpired);
        scheduler.onMessage(DelayedMessage.Type.SLOT_END, sessionEndHandler::onSlotEnded);
        scheduler.onMessage(DelayedMessage.Type.SLOT_CLOSE, processor::onSlotClose);
        // 끝내 처리하지 못한 메시지(DLQ)도 같은 방식으로 올라온다(Dead Letter Channel).
        deadLetterHandler = new DeadLetterHandler(lifecycle);
        queue.onDeadLetter(deadLetterHandler);                                           // 신청 → 처리 실패로 거절·환불
        scheduler.onDeadLetter(DelayedMessage.Type.SLOT_CLOSE, deadLetterHandler::onSlotCloseFailed);
        scheduler.onDeadLetter(DelayedMessage.Type.NO_SHOW, noShowHandler::onGraceExpired);   // 노쇼는 해제 재시도
        scheduler.onDeadLetter(DelayedMessage.Type.SLOT_END, sessionEndHandler::onSlotEnded); // 이용 종료도 재시도
        qrDevice = new QrCheckInAdapter(checkIn);

        RateLimiter limiter = new RateLimiter(clock, config.perUserRate(), config.globalRate());
        studentApi = new StudentReservationApi(sso, limiter, intake, lifecycle);
        adminApi = new AdminPolicyApi(sso, policySwitch, policyRegistry, examCalendar);
        queryApi = new QueryApi(sso, policyRegistry, policySwitch, credits, reservationQuery, queue::depth,
                config.grace(), config.collectWindow(), config.minPartySize(), examCalendar, config.hours());
    }

    public StudyRoomSystem start() {
        processor.start();
        return this;
    }

    /** 큐가 비고 처리 중인 배정이 없어질 때까지 기다린다. */
    public void awaitQuiescent(long timeoutMillis) throws InterruptedException, TimeoutException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        int stable = 0;
        while (stable < 3) {
            if (System.currentTimeMillis() > deadline) {
                throw new TimeoutException("queue depth=" + queue.depth() + ", inFlight=" + processor.inFlightCount());
            }
            stable = (queue.depth() == 0 && processor.inFlightCount() == 0) ? stable + 1 : 0;
            Thread.sleep(2);
        }
    }

    /** Redis 복구 뒤 슬롯 캐시를 DB에서 다시 만든다. */
    public void rebuildSlotCache() {
        slotCache.rebuild(repository.findOccupiedSlots());
    }

    @Override
    public void close() {
        processor.close();
        policySwitch.close();
        outboxRelay.close();
        scheduler.close();
    }
}
