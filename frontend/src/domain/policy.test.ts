import { describe, expect, it } from 'vitest';
import { examBookingHint, type ExamPeriodInfo } from './policy';

const period: ExamPeriodInfo = {
  id: 'EX-1',
  start: '2026-11-20',
  end: '2026-11-22',
  policy: 'CREDIT_BETTING',
  timing: 'AT_CLOSE',
  maxSlotsPerDay: 2,
};
const closeAt = new Date('2026-11-19T22:00:00+09:00');

describe('examBookingHint (서버 BookingRules 와 같은 규칙)', () => {
  it('시험 기간이 아니면 안내가 없다', () => {
    expect(examBookingHint('2026-11-25', '2026-11-19', new Date('2026-11-19T10:00:00+09:00'), null, closeAt)).toBeNull();
  });

  it('시작일 자리도 이틀 전에는 하루 전부터라고 알려 준다', () => {
    const hint = examBookingHint('2026-11-20', '2026-11-18', new Date('2026-11-18T10:00:00+09:00'), period, closeAt);
    expect(hint).toContain('11/19부터');
  });

  it('시작일 자리는 전날 22시 전까지 신청할 수 있고 이후에는 마감 안내', () => {
    expect(examBookingHint('2026-11-20', '2026-11-19', new Date('2026-11-19T21:59:00+09:00'), period, closeAt)).toBeNull();
    expect(examBookingHint('2026-11-20', '2026-11-19', new Date('2026-11-19T22:00:00+09:00'), period, closeAt)).toContain('마감');
  });

  it('당일 남은 자리는 안내 없이 받는다', () => {
    expect(examBookingHint('2026-11-20', '2026-11-20', new Date('2026-11-20T10:00:00+09:00'), period, closeAt)).toBeNull();
  });
});
