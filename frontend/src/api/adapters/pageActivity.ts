/**
 * 화면이 지금 서버를 조회해도 되는 상태인지(탭이 보이고 온라인인지)와, 그 상태가 바뀌는 순간을 알려 준다.
 * usePolling 이 탭이 가려지면 쉬는 것과 같은 방식을 watchTicket/watchSwitch 에도 쓰기 위한 것이다.
 * 브라우저가 아닌 환경(node 테스트)에서는 항상 활성으로 본다.
 */
export interface PageActivity {
  /** 탭이 가려져 있거나 오프라인이면 true */
  paused(): boolean;
  /** 쉬던 상태에서 다시 활성이 되면(탭이 보임, 온라인 복귀) 부른다. 돌려주는 함수로 해제 */
  onResume(callback: () => void): () => void;
}

export const browserPageActivity: PageActivity = {
  paused() {
    if (typeof document === 'undefined') return false;
    const offline = typeof navigator !== 'undefined' && navigator.onLine === false;
    return document.hidden || offline;
  },
  onResume(callback) {
    if (typeof document === 'undefined' || typeof window === 'undefined') return () => undefined;
    const handler = () => {
      if (!browserPageActivity.paused()) callback();
    };
    document.addEventListener('visibilitychange', handler);
    window.addEventListener('online', handler);
    return () => {
      document.removeEventListener('visibilitychange', handler);
      window.removeEventListener('online', handler);
    };
  },
};

/** 활성 상태가 될 때까지 기다린다. 이미 활성이면 바로 끝난다. signal 이 중단되면 멈춘다. */
export function waitUntilActive(activity: PageActivity, signal: AbortSignal): Promise<void> {
  return new Promise((resolve) => {
    if (!activity.paused() || signal.aborted) {
      resolve();
      return;
    }
    let off: () => void = () => undefined;
    const done = () => {
      off();
      signal.removeEventListener('abort', done);
      resolve();
    };
    off = activity.onResume(done);
    signal.addEventListener('abort', done, { once: true });
  });
}

/**
 * ms 만큼 기다리되, 쉬던 화면이 다시 활성이 되면 일찍 끝낸다(복귀 즉시 새로 읽기 위해).
 * sleepFn 은 테스트에서 바꿔 끼운다.
 */
export function sleepOrResume(
  ms: number,
  signal: AbortSignal,
  activity: PageActivity,
  sleepFn: (ms: number, signal?: AbortSignal) => Promise<void>,
): Promise<void> {
  const inner = new AbortController();
  const onAbort = () => inner.abort();
  signal.addEventListener('abort', onAbort, { once: true });
  const off = activity.onResume(() => inner.abort());
  return sleepFn(ms, inner.signal)
    .catch((e: unknown) => {
      // 복귀 때문에 깨운 것이면 정상 종료, 바깥 signal 중단이면 그대로 던진다.
      if (!signal.aborted) return;
      throw e;
    })
    .finally(() => {
      off();
      signal.removeEventListener('abort', onAbort);
    });
}
