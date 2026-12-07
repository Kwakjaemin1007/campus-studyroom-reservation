/**
 * 진행 중인 정책 전환 번호를 이 탭에 적어 둔다. 새로고침해도 진행 카드를 이어서 보여 주기 위해서다.
 * 서버에는 "최근 전환" 조회가 없으므로 번호는 화면이 기억해야 한다. 탭을 닫으면 사라지는 sessionStorage 를 쓴다.
 */
const KEY_PREFIX = 'studyroom.admin.pendingSwitch.v1.';

function defaultStorage(): Storage | null {
  try {
    return typeof window === 'undefined' ? null : window.sessionStorage;
  } catch {
    return null;
  }
}

export const pendingSwitch = {
  load(adminId: string, store: Storage | null = defaultStorage()): string | null {
    try {
      const v = store?.getItem(KEY_PREFIX + adminId) ?? null;
      return v && v.trim() !== '' ? v : null;
    } catch {
      return null;
    }
  },
  save(adminId: string, switchId: string, store: Storage | null = defaultStorage()): void {
    try {
      store?.setItem(KEY_PREFIX + adminId, switchId);
    } catch {
      // 저장소를 못 쓰면 이번 화면에서만 기억한다.
    }
  },
  clear(adminId: string, store: Storage | null = defaultStorage()): void {
    try {
      store?.removeItem(KEY_PREFIX + adminId);
    } catch {
      // 무시
    }
  },
};
