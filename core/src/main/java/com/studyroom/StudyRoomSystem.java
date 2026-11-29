package com.studyroom;

import com.studyroom.boundary.AdminPolicyApi;
import com.studyroom.boundary.QueryApi;
import com.studyroom.boundary.RateLimiter;
import com.studyroom.boundary.StudentReservationApi;
import com.studyroom.control.availability.CheckInService;
import com.studyroom.control.availability.NoShowTimeoutHandler;
import com.studyroom.control.availability.SessionEndHandler;
import com.studyroom.control.availability.OutboxPublisher;
import com.studyroom.control.availability.OutboxRelay;
import com.studyroom.control.availability.ReservationLifecycle;
import com.studyroom.control.availability.ReservationQueryService;
import com.studyroom.control.modifiable.BookingRules;
import com.studyroom.control.modifiable.CreditLedger;
import com.studyroom.control.modifiable.ExamCalendar;
import com.studyroom.control.modifiable.ExamCreditPeriod;
import com.studyroom.control.modifiable.PolicyCatalog;
import com.studyroom.control.modifiable.SemesterCreditPeriod;
import com.studyroom.control.modifiable.api.IAllocationPolicy;
import com.studyroom.control.modifiable.api.INotifier;
import com.studyroom.control.modifiable.PolicyRegistry;
import com.studyroom.control.modifiable.PolicySwitchManager;
import com.studyroom.control.performance.AllocationProcessor;
import com.studyroom.control.performance.DeadLetterHandler;
import com.studyroom.control.performance.ReservationIntake;
import com.studyroom.device.availability.InMemoryDelayedMessageScheduler;
import com.studyroom.device.availability.InMemoryReservationRepository;
import com.studyroom.device.modifiable.InMemoryActivePolicyStore;
import com.studyroom.device.modifiable.InMemoryExamPeriodStore;
import com.studyroom.device.modifiable.InMemoryCreditRepository;
import com.studyroom.device.modifiable.InMemorySwitchStateStore;
import com.studyroom.device.modifiable.QrCheckInAdapter;
import com.studyroom.device.modifiable.RecordingNotificationAdapter;
import com.studyroom.device.modifiable.StubSsoAuthAdapter;
import com.studyroom.device.performance.InMemoryAdmissionQueue;
import com.studyroom.device.performance.InMemorySlotLock;
import com.studyroom.device.performance.InMemorySlotStatusCache;
import com.studyroom.domain.DelayedMessage;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeoutException;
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
        this.clock = clock;
        this.config = config;
        INotifier notifier = notifierOverride != null ? notifierOverride : notifications;

        queue = new InMemoryAdmissionQueue(clock, config.maxReceiveCount(), 20);
        repository = new InMemoryReservationRepository(clock);
        scheduler = new InMemoryDelayedMessageScheduler(clock, config.maxReceiveCount());

        List<IAllocationPolicy> policies = PolicyCatalog.standard(config.pricing());   // 새 정책은 PolicyCatalog에 한 줄
        policyRegistry = new PolicyRegistry(policies, config.initialPolicy(),
                new InMemoryActivePolicyStore(), new ReentrantReadWriteLock(), examStore);
        SemesterCreditPeriod semester = new SemesterCreditPeriod();
        // 크레딧은 시험 기간마다 초기화, 노쇼 패널티는 학기 단위
        credits = new CreditLedger(new InMemoryCreditRepository(), config.initialCredits(), clock,
                new ExamCreditPeriod(semester, examStore));
        bookingRules = new BookingRules(config.hours(), examStore, BookingRules.DEFAULT_DAYS_AHEAD, config.maxPendingPerPerson());

        OutboxPublisher publisher = new OutboxPublisher(repository, scheduler, notifier);
        lifecycle = new ReservationLifecycle(repository, publisher, scheduler, slotCache, credits, clock, config.grace());
        checkIn = new CheckInService(lifecycle);
        noShowHandler = new NoShowTimeoutHandler(lifecycle);
        sessionEndHandler = new SessionEndHandler(lifecycle);
        outboxRelay = new OutboxRelay(repository, publisher);
        reservationQuery = new ReservationQueryService(repository);

        processor = new AllocationProcessor(queue, slotLock, slotCache, policyRegistry, lifecycle, reservationQuery, scheduler, clock,
                config.workers(), config.lockLease(), config.collectWindow(), semester, bookingRules);

        // 마감 대기는 접수 창 길이에 전환 임대만큼 여유를 더한다.
        policySwitch = new PolicySwitchManager(policyRegistry, processor, switchState,
                this::collectionOpen, clock, config.switchIdleWait(), config.switchLease(),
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

    /** 접수 창이 열려 보류 중인 요청이 있는가. 있으면 정책 전환을 막는다. */
    private boolean collectionOpen() {
        return repository.count(com.studyroom.domain.ReservationStatus.REQUESTED) > 0;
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
