import { describe, expect, it } from 'vitest';
import { pendingSwitch } from './pendingSwitch';

function fakeStorage(): Storage {
  const m = new Map<string, string>();
  return {
    get length() {
      return m.size;
    },
    clear: () => m.clear(),
    getItem: (k) => m.get(k) ?? null,
    key: (i) => [...m.keys()][i] ?? null,
    removeItem: (k) => void m.delete(k),
    setItem: (k, v) => void m.set(k, v),
  };
}

describe('진행 중인 전환 번호 보관', () => {
  it('저장하고 다시 읽고 지운다', () => {
    const store = fakeStorage();
    expect(pendingSwitch.load('admin-1', store)).toBeNull();
    pendingSwitch.save('admin-1', 'SW-1', store);
    expect(pendingSwitch.load('admin-1', store)).toBe('SW-1');
    pendingSwitch.clear('admin-1', store);
    expect(pendingSwitch.load('admin-1', store)).toBeNull();
  });

  it('관리자별로 나눈다', () => {
    const store = fakeStorage();
    pendingSwitch.save('a', 'SW-A', store);
    expect(pendingSwitch.load('b', store)).toBeNull();
  });

  it('저장소가 없거나 오류를 내도 던지지 않는다', () => {
    expect(() => pendingSwitch.save('a', 'SW-1', null)).not.toThrow();
    expect(pendingSwitch.load('a', null)).toBeNull();
    const broken = { ...fakeStorage(), getItem: () => { throw new Error('x'); }, setItem: () => { throw new Error('x'); } } as Storage;
    expect(() => pendingSwitch.save('a', 'SW-1', broken)).not.toThrow();
    expect(pendingSwitch.load('a', broken)).toBeNull();
  });
});
