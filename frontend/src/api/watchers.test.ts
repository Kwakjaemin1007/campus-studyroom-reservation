import { describe, expect, it } from 'vitest';
import { watchSwitch, watchTicket, type SwitchWatchEvent, type TicketWatchEvent } from '@/api/adapters/watchers';
import type { PageActivity } from '@/api/adapters/pageActivity';
import type { AdminPolicyGateway, QueueGateway, ReservationGateway } from '@/api/ports';
import { unsupported } from '@/domain/capability';
import { ApiError } from '@/domain/errors';
import type { SwitchProgress, SwitchState } from '@/domain/policy';
import type { TicketView } from '@/domain/reservation';

/** 시계를 직접 움직이는 가짜 시간. sleep 은 기다린 시간만큼 시계를 앞으로 보내고 바로 끝난다. */
function fakeClock() {
  let t = 1_000_000;
  const delays: number[] = [];
  return {
    now: () => t,
    advance: (ms: number) => void (t += ms),
    delays,
    sleep: async (ms: number) => {
      delays.push(ms);
      t += ms;
      await Promise.resolve();
    },
  };
}

const alwaysActive: PageActivity = { paused: () => false, onResume: () => () => undefined };

function progressOf(state: SwitchState): SwitchProgress {
  return {
    switchId: 'SW-1',
    target: 'CREDIT_BETTING',
    state,
    phase: state === 'REQUESTED' ? 'SWITCH_REQUESTED' : state === 'DRAINING' ? 'DRAINING' : 'ACTIVE',
    fromVersion: 1,
    toVersion: state === 'COMPLETED' ? 2 : 1,
    message: null,
    requestedAt: null,
    finishedAt: null,
    done: state === 'COMPLETED' || state === 'FAILED',
  };
}

/** 차례대로 응답을 돌려주는 전환 게이트웨이. 값이 Error 면 던진다. 다 쓰면 마지막 값을 반복한다. */
function switchGateway(script: readonly (SwitchProgress | ApiError)[]) {
  let calls = 0;
  const gateway: AdminPolicyGateway = {
    requestSwitch: async () => ({ switchId: 'SW-1' }),
    getSwitchProgress: async () => {
      const step = script[Math.min(calls, script.length - 1)]!;
      calls++;
      if (step instanceof ApiError) throw step;
      return step;
    },
    listExamPeriods: async () => [],
    registerExamPeriod: async () => ({ period: undefined as never, canceled: 0 }),
    cancelExamPeriod: async () => undefined,
  } as unknown as AdminPolicyGateway;
  return { gateway, calls: () => calls };
}

function runSwitch(gateway: AdminPolicyGateway, options: Parameters<typeof watchSwitch>[3]) {
  const events: SwitchWatchEvent[] = [];
  const finished = new Promise<void>((resolve) => {
    watchSwitch(
      gateway,
      'SW-1',
      (e) => {
        events.push(e);
        if (e.progress?.done || e.timedOut || e.gone) resolve();
      },
      { activity: alwaysActive, ...options },
    );
  });
  return { events, finished };
}

describe('watchSwitch', () => {
  it('상태가 안 바뀌면 간격을 늘리다가 상한에서 멈춘다 (250ms 고정이 아니다)', async () => {
    const clock = fakeClock();
    const script = [...Array(8).fill(progressOf('DRAINING')), progressOf('COMPLETED')];
    const { gateway } = switchGateway(script);
    const { finished } = runSwitch(gateway, { now: clock.now, sleep: clock.sleep });
    await finished;
    expect(clock.delays[0]).toBe(250);
    expect(clock.delays[1]).toBeGreaterThan(250);
    expect(Math.max(...clock.delays)).toBe(3000);
    expect(clock.delays).toEqual([...clock.delays].sort((a, b) => a - b));
  });

  it('429 는 Retry-After 만큼 기다렸다 다시 읽는다', async () => {
    const clock = fakeClock();
    const { gateway } = switchGateway([
      new ApiError({ kind: 'rate_limited', status: 429, retryAfterMs: 7000 }),
      progressOf('COMPLETED'),
    ]);
    const { events, finished } = runSwitch(gateway, { now: clock.now, sleep: clock.sleep });
    await finished;
    expect(clock.delays).toEqual([7000]);
    expect(events[0]?.stale).toBe(true);
    expect(events[0]?.lastError?.kind).toBe('rate_limited');
    expect(events.at(-1)?.progress?.done).toBe(true);
  });

  it('Retry-After 가 없는 429 는 1초, 너무 길면 60초로 자른다', async () => {
    const clock = fakeClock();
    const { gateway } = switchGateway([
      new ApiError({ kind: 'rate_limited', status: 429 }),
      new ApiError({ kind: 'rate_limited', status: 429, retryAfterMs: 600_000 }),
      progressOf('COMPLETED'),
    ]);
    await runSwitch(gateway, { now: clock.now, sleep: clock.sleep }).finished;
    expect(clock.delays).toEqual([1000, 60_000]);
  });

  it('503/네트워크 오류는 지수 백오프로 물러난다', async () => {
    const clock = fakeClock();
    const err = () => new ApiError({ kind: 'unavailable', status: 503 });
    const { gateway } = switchGateway([err(), err(), err(), progressOf('COMPLETED')]);
    await runSwitch(gateway, { now: clock.now, sleep: clock.sleep, random: () => 0.5 }).finished;
    expect(clock.delays).toEqual([500, 1000, 2000]);
  });

  it('오류가 이어져도 백오프 상한을 넘지 않는다', async () => {
    const clock = fakeClock();
    const err = () => new ApiError({ kind: 'network' });
    const { gateway } = switchGateway([...Array(12).fill(err()), progressOf('COMPLETED')]);
    await runSwitch(gateway, { now: clock.now, sleep: clock.sleep, random: () => 0.5, maxBackoffMs: 4000 }).finished;
    expect(Math.max(...clock.delays)).toBe(4000);
  });

  it('REQUESTED/DRAINING 이면 예전 60초 한도를 넘어서도 계속 읽고, 끝나면 멈춘다', async () => {
    const clock = fakeClock();
    // 3초 상한 간격으로 약 5분(100회 이상) 동안 DRAINING 이다가 끝난다.
    const script = [progressOf('REQUESTED'), ...Array(120).fill(progressOf('DRAINING')), progressOf('COMPLETED')];
    const { gateway, calls } = switchGateway(script);
    const { events, finished } = runSwitch(gateway, { now: clock.now, sleep: clock.sleep });
    await finished;
    const elapsed = clock.delays.reduce((a, b) => a + b, 0);
    expect(elapsed).toBeGreaterThan(60_000);
    expect(events.some((e) => e.timedOut)).toBe(false);
    expect(events.at(-1)?.progress?.state).toBe('COMPLETED');
    expect(calls()).toBe(script.length);
  });

  it('한도를 넘기면 조용히 멈추지 않고 timedOut 으로 알린다', async () => {
    const clock = fakeClock();
    const { gateway } = switchGateway([progressOf('DRAINING')]);
    const { events, finished } = runSwitch(gateway, { now: clock.now, sleep: clock.sleep, maxWaitMs: 30_000 });
    await finished;
    const last = events.at(-1)!;
    expect(last.timedOut).toBe(true);
    expect(last.progress?.state).toBe('DRAINING');
    expect(events.slice(0, -1).every((e) => !e.timedOut)).toBe(true);
  });

  it('서버가 그 전환 번호를 모르면(404) 더 읽지 않고 gone 으로 알린다', async () => {
    const clock = fakeClock();
    const { gateway, calls } = switchGateway([new ApiError({ kind: 'not_found', status: 404 })]);
    const { events, finished } = runSwitch(gateway, { now: clock.now, sleep: clock.sleep });
    await finished;
    expect(events).toHaveLength(1);
    expect(events[0]?.gone).toBe(true);
    expect(calls()).toBe(1);
  });

  it('돌려준 함수를 부르면 멈춘다', async () => {
    const { gateway, calls } = switchGateway([progressOf('DRAINING')]);
    const stop = watchSwitch(gateway, 'SW-1', () => undefined, { activity: alwaysActive, intervalMs: 1, maxIntervalMs: 1 });
    await new Promise((r) => setTimeout(r, 20));
    stop();
    const seen = calls();
    await new Promise((r) => setTimeout(r, 20));
    expect(calls()).toBe(seen);
  });
});

describe('watchTicket: 탭이 가려지면 쉬고 보이면 바로 읽는다', () => {
  function pageActivity() {
    let hidden = false;
    const listeners = new Set<() => void>();
    const activity: PageActivity = {
      paused: () => hidden,
      onResume: (cb) => {
        listeners.add(cb);
        return () => listeners.delete(cb);
      },
    };
    return {
      activity,
      hide: () => void (hidden = true),
      show: () => {
        hidden = false;
        for (const cb of [...listeners]) cb();
      },
    };
  }

  function queuedDeps() {
    let ticketCalls = 0;
    const ticket: TicketView = { ticketId: 'R-1', phase: 'QUEUED', reasonCode: null, settled: false };
    const reservations = {
      getTicket: async () => {
        ticketCalls++;
        return ticket;
      },
      getDetail: async () => null,
    } as unknown as ReservationGateway;
    const queue: QueueGateway = { getLoad: async () => unsupported('테스트') };
    return { deps: { reservations, queue }, calls: () => ticketCalls };
  }

  const tick = () => new Promise((r) => setTimeout(r, 15));

  it('가려진 동안에는 조회하지 않고, 다시 보이면 기다리지 않고 바로 조회한다', async () => {
    const page = pageActivity();
    const { deps, calls } = queuedDeps();
    const events: TicketWatchEvent[] = [];
    // 일반 sleep 은 길게 잡아 두고, 복귀 신호만으로 깨어나는지 본다.
    const stop = watchTicket(deps, 'R-1', (e) => events.push(e), {
      activity: page.activity,
      intervalsMs: [60_000],
      sleep: (_ms, signal) =>
        new Promise((_resolve, reject) => {
          signal?.addEventListener('abort', () => reject(new ApiError({ kind: 'aborted' })), { once: true });
        }),
    });
    await tick();
    expect(calls()).toBe(1);
    page.hide();
    await tick();
    expect(calls()).toBe(1);
    page.show();
    await tick();
    expect(calls()).toBe(2);
    stop();
  });

  it('가려져 있던 시간은 큐 대기 시간 초과에 세지 않는다', async () => {
    const page = pageActivity();
    const clock = fakeClock();
    const { deps } = queuedDeps();
    const events: TicketWatchEvent[] = [];
    const stop = watchTicket(deps, 'R-1', (e) => events.push(e), {
      activity: page.activity,
      now: clock.now,
      intervalsMs: [1000],
      maxWaitMs: 60_000,
      sleep: async (ms) => {
        // 탭이 가려진 채로 10분이 흐르는 상황
        page.hide();
        clock.advance(600_000 + ms);
        await Promise.resolve();
      },
    });
    await tick();
    expect(events).toHaveLength(1);
    page.show();
    await tick();
    expect(events.length).toBeGreaterThanOrEqual(2);
    expect(events[1]?.timedOut).toBe(false);
    expect(events[1]?.waitedMs).toBeLessThan(60_000);
    stop();
  });
});
