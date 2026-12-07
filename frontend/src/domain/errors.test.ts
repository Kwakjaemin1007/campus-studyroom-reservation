import { describe, expect, it } from 'vitest';
import { ApiError } from './errors';

describe('429 문구 (자동 재시도를 다 쓴 뒤에 보이는 것)', () => {
  it('더 이상 자동으로 다시 시도한다고 말하지 않는다', () => {
    const msg = new ApiError({ kind: 'rate_limited', status: 429 }).userMessage;
    expect(msg).not.toContain('자동');
    expect(msg).toContain('다시 시도');
  });

  it('Retry-After 가 있으면 몇 초 뒤에 다시 하라고 알려 준다', () => {
    expect(new ApiError({ kind: 'rate_limited', status: 429, retryAfterMs: 2500 }).userMessage).toContain('3초 뒤');
  });
});
