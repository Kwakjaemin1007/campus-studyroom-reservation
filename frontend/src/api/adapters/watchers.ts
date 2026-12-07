import { sleep } from '@/api/http/retry';
import { browserPageActivity, sleepOrResume, waitUntilActive, type PageActivity } from './pageActivity';
import type { AdminPolicyGateway, QueueGateway, ReservationGateway } from '@/api/ports';
import { toApiError, type ApiError } from '@/domain/errors';
import type { SwitchProgress } from '@/domain/policy';
import {
  isFinalStatus,
  trackedStatusOf,
  type QueueLoad,
  type ReservationDetail,
  type TicketView,
  type TrackedStatus,
} from '@/domain/reservation';

/**
 * 폴링으로 상태 변화를 지켜보는 도구. 백엔드는 푸시 채널이 없고 번호표를 폴링하게 되어 있다
 * (StudentReservationApi: "결과는 getTicket 으로 폴링하거나 푸시로 받는다").
 */

export interface TicketWatchEvent {
  readonly ticket: TicketView;
  /** 예약 상세. 아직 큐에 있거나 서버가 주지 않으면 null */
  readonly detail: ReservationDetail | null;
  /** 번호표와 상세를 합친 진행 단계 */
  readonly status: TrackedStatus;
  /** 대기열 부하. 큐에서 기다리는 동안에만 채운다. 서버가 알려 주지 않으면 null (지어내지 않는다) */
  readonly queue: QueueLoad | null;
  /** 지켜보기 시작한 뒤 흐른 시간 */
  readonly waitedMs: number;
  /** 마지막 조회가 실패해서 화면 값이 오래됐을 수 있으면 true */
  readonly stale: boolean;
  readonly lastError: ApiError | null;
  /** maxWaitMs 를 넘겨 조회를 멈췄으면 true */
  readonly timedOut: boolean;
}

export interface TicketWatchOptions {
  /** 판정을 기다리는 동안의 조회 간격(ms). 앞에서부터 쓰고, 다 쓰면 마지막 값을 반복한다. */
  readonly intervalsMs?: readonly number[];
  /** 확정된 뒤(입실·노쇼 해제·완료를 기다리는 동안)의 조회 간격(ms) */
  readonly confirmedIntervalMs?: number;
  /**
   * 이 시간이 지나도 큐 대기(QUEUED)면 멈춘다.
   * 백엔드는 모르는 번호표 id 에도 PENDING 을 돌려주므로(서버 재시작 후 등) 끝없이 조회하지 않게 막는다.
   */
  readonly maxWaitMs?: number;
  /** CONFIRMED 뒤에도 계속 볼지. 입실(CHECKED_IN)과 노쇼 해제(CANCELED)를 잡으려면 true */
  readonly keepWatchingConfirmed?: boolean;
  readonly now?: () => number;
  /** 탭 가림/오프라인 판정. 테스트에서 바꿔 끼운다 */
  readonly activity?: PageActivity;
  /** 테스트에서 바꿔 끼운다 */
  readonly sleep?: (ms: number, signal?: AbortSignal) => Promise<void>;
}

/** 즉시 판정 정책용: 처음엔 촘촘히, 점점 느리게 */
export const FAST_INTERVALS: readonly number[] = [400, 600, 1000, 1500, 2500];
/** 마감 판정 정책용: 접수 창이 닫힐 때까지 몇 분을 기다린다 */
export const SLOW_INTERVALS: readonly number[] = [1000, 2000, 5000];

/**
 * 번호표를 끝날 때까지 지켜본다. 돌려주는 함수를 부르면 멈춘다.
 * 매 회 번호표와 예약 상세를 읽고, 큐에서 기다리는 동안에는 대기열 부하도 읽는다.
 */
export function watchTicket(
  deps: { reservations: ReservationGateway; queue: QueueGateway },
  ticketId: string,
  listener: (event: TicketWatchEvent) => void,
  options: TicketWatchOptions = {},
): () => void {
  const intervals = options.intervalsMs ?? FAST_INTERVALS;
  const confirmedIntervalMs = options.confirmedIntervalMs ?? 5000;
  const maxWaitMs = options.maxWaitMs ?? 15 * 60_000;
  const now = options.now ?? Date.now;
  const activity = options.activity ?? browserPageActivity;
  const sleepFn = options.sleep ?? sleep;
  const controller = new AbortController();
  const startedAt = now();
  /** 탭이 가려져 있던(조회를 쉰) 시간. 시간 초과 판정에서 뺀다 */
  let pausedMs = 0;

  void (async () => {
    let ticket: TicketView = { ticketId, phase: 'QUEUED', reasonCode: null, settled: false };
    let detail: ReservationDetail | null = null;
    let queue: QueueLoad | null = null;
    let queueSupported = true;

    for (let round = 0; !controller.signal.aborted; round++) {
      let lastError: ApiError | null = null;
      try {
        ticket = await deps.reservations.getTicket(ticketId, { signal: controller.signal });
        detail = (await deps.reservations.getDetail(ticketId, { signal: controller.signal })) ?? detail;
        if (trackedStatusOf(ticket, detail) === 'QUEUED' && queueSupported) {
          const load = await deps.queue.getLoad({ signal: controller.signal });
          if (load.supported) queue = load.value;
          else queueSupported = false;
        } else {
          queue = null;
        }
      } catch (e) {
        lastError = toApiError(e);
        if (lastError.kind === 'aborted') return;
      }
      if (controller.signal.aborted) return;

      const status = trackedStatusOf(ticket, detail);
      const waitedMs = now() - startedAt - pausedMs;
      const confirmed = ticket.phase === 'CONFIRMED';
      const finished = ticket.settled || isFinalStatus(status) || (confirmed && !options.keepWatchingConfirmed);
      const timedOut = !finished && status === 'QUEUED' && waitedMs >= maxWaitMs;
      listener({ ticket, detail, status, queue, waitedMs, stale: lastError !== null, lastError, timedOut });
      if (finished || timedOut) return;

      const base = confirmed ? confirmedIntervalMs : (intervals[Math.min(round, intervals.length - 1)] ?? 2500);
      const delay = lastError?.kind === 'rate_limited' ? (lastError.retryAfterMs ?? 1000) : base;
      // 기다리는 동안 탭이 보이게 되거나 온라인이 되면 바로 다시 읽는다. 가려져 있으면 보일 때까지 조회하지 않는다.
      const sleepStart = now();
      try {
        await sleepOrResume(delay, controller.signal, activity, sleepFn);
        if (activity.paused()) {
          await waitUntilActive(activity, controller.signal);
          pausedMs += Math.max(0, now() - sleepStart - delay);
        }
      } catch {
        return;
      }
      if (controller.signal.aborted) return;
    }
  })();

  return () => controller.abort();
}

export interface SwitchWatchEvent {
  readonly progress: SwitchProgress | null;
  readonly stale: boolean;
  readonly lastError: ApiError | null;
  /** 제한 시간 안에 끝나지 않아 조회를 멈췄으면 true. 전환은 서버에서 계속 진행 중일 수 있다 */
  readonly timedOut: boolean;
  /** 서버가 그 전환 번호를 모르거나(404) 권한이 없어 더 볼 수 없으면 true */
  readonly gone: boolean;
}

/** 전환 요청 하나를 기다리는 기본 한도: 입찰 접수 창(기본 10분) + 배정 마무리 시간 + 여유 */
export const SWITCH_WATCH_MAX_WAIT_MS = 20 * 60_000;

export interface SwitchWatchOptions {
  /** 첫 조회 간격(ms). 상태가 안 바뀌면 점점 늘린다 */
  readonly intervalMs?: number;
  /** 늘어나는 간격의 상한(ms) */
  readonly maxIntervalMs?: number;
  /** 오류가 계속될 때 간격의 상한(ms) */
  readonly maxBackoffMs?: number;
  /** 이 시간 안에 끝나지 않으면 멈추고 timedOut 으로 알린다 */
  readonly maxWaitMs?: number;
  readonly now?: () => number;
  readonly activity?: PageActivity;
  readonly sleep?: (ms: number, signal?: AbortSignal) => Promise<void>;
  /** 0~1. 테스트에서 바꿔 끼운다 */
  readonly random?: () => number;
}

/**
 * 전환 요청 한 건을 COMPLETED/FAILED 까지 지켜본다.
 * 전환은 보통 1초 안에 끝나지만, 입찰을 모으는 중이면 접수 창이 닫힐 때까지(10분 안팎) REQUESTED/DRAINING 에 머문다.
 * 그래서 처음엔 촘촘히 보다가 간격을 늘리고, 오류는 지수 백오프, 429 는 Retry-After 를 따르며,
 * 한도를 넘기면 조용히 멈추지 않고 timedOut 으로 알린다. 탭이 가려져 있으면 조회를 쉰다.
 */
export function watchSwitch(
  adminPolicy: AdminPolicyGateway,
  switchId: string,
  listener: (event: SwitchWatchEvent) => void,
  options: SwitchWatchOptions = {},
): () => void {
  const baseMs = options.intervalMs ?? 250;
  const maxIntervalMs = options.maxIntervalMs ?? 3000;
  const maxBackoffMs = options.maxBackoffMs ?? 15_000;
  const maxWaitMs = options.maxWaitMs ?? SWITCH_WATCH_MAX_WAIT_MS;
  const now = options.now ?? Date.now;
  const activity = options.activity ?? browserPageActivity;
  const sleepFn = options.sleep ?? sleep;
  const random = options.random ?? Math.random;
  const controller = new AbortController();
  const startedAt = now();
  let pausedMs = 0;

  void (async () => {
    let progress: SwitchProgress | null = null;
    let quietRounds = 0;
    let errorRounds = 0;
    while (!controller.signal.aborted) {
      let lastError: ApiError | null = null;
      const before = progress?.state ?? null;
      try {
        progress = await adminPolicy.getSwitchProgress(switchId, { signal: controller.signal });
      } catch (e) {
        lastError = toApiError(e);
        if (lastError.kind === 'aborted') return;
      }
      if (controller.signal.aborted) return;

      const gone = lastError?.kind === 'not_found' || lastError?.kind === 'forbidden' || lastError?.kind === 'unauthorized';
      const timedOut = !progress?.done && !gone && now() - startedAt - pausedMs >= maxWaitMs;
      listener({ progress, stale: lastError !== null, lastError, timedOut, gone });
      if (progress?.done || timedOut || gone) return;

      let delay: number;
      if (lastError) {
        errorRounds++;
        // 429 는 서버가 알려 준 시간(Retry-After)만큼, 그 밖의 오류는 지수 백오프(+지터).
        delay =
          lastError.kind === 'rate_limited'
            ? Math.min(lastError.retryAfterMs ?? 1000, 60_000)
            : Math.min(baseMs * 2 ** errorRounds, maxBackoffMs) * (0.8 + random() * 0.4);
      } else {
        errorRounds = 0;
        quietRounds = progress?.state === before ? quietRounds + 1 : 0;
        delay = Math.min(baseMs * 1.5 ** quietRounds, maxIntervalMs);
      }

      const sleepStart = now();
      try {
        await sleepOrResume(delay, controller.signal, activity, sleepFn);
        if (activity.paused()) {
          await waitUntilActive(activity, controller.signal);
          pausedMs += Math.max(0, now() - sleepStart - delay);
        }
      } catch {
        return;
      }
    }
  })();

  return () => controller.abort();
}
