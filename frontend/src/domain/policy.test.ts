import { describe, expect, it } from 'vitest';
import {
  defaultExamPolicy,
  examBookingHint,
  resolveSlotPolicy,
  STARTED_SLOT_POLICY,
  type ExamPeriodInfo,
  type PolicyStatus,
} from './policy';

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

const status: PolicyStatus = {
  policy: { name: 'BASE', version: 7 },
  timing: 'AT_CLOSE',
  phase: 'ACTIVE',
  graceSeconds: null,
  collectWindowSeconds: null,
  maxSlotsPerDay: null,
  minPartySize: null,
  openHour: null,
  closeHour: null,
  examPeriods: [{ ...period, policy: 'EXAM_POLICY' }],
};
const noon = new Date('2026-11-18T12:00:00+09:00').getTime();

describe('resolveSlotPolicy (자리에 적용되는 정책을 정하는 규칙)', () => {
  it('정책 정보를 아직 못 읽었으면 정책이 없다', () => {
    const r = resolveSlotPolicy({ status: null, dateKey: '2026-11-21', startsAt: null, nowMs: noon });
    expect(r.policy).toBeNull();
    expect(r.timing).toBeNull();
  });

  it('시험 기간이 아닌 날짜는 평소 정책과 평소 판정 시점', () => {
    const r = resolveSlotPolicy({ status, dateKey: '2026-11-25', startsAt: new Date(noon + 3_600_000), nowMs: noon });
    expect(r.policy).toEqual({ name: 'BASE', version: 7 });
    expect(r.timing).toBe('AT_CLOSE');
    expect(r.examPeriod).toBeNull();
  });

  it('시험 기간 날짜는 그 기간의 정책을 쓰되 버전은 서버의 현재 버전', () => {
    const r = resolveSlotPolicy({ status, dateKey: '2026-11-21', startsAt: null, nowMs: noon });
    expect(r.policy).toEqual({ name: 'EXAM_POLICY', version: 7 });
    expect(r.timing).toBe('AT_CLOSE');
    expect(r.examPeriod?.id).toBe('EX-1');
  });

  it('시험 기간이 판정 시점을 주지 않으면 null (UI 모듈 값을 쓰게 한다)', () => {
    const noTiming = { ...status, examPeriods: [{ ...period, policy: 'EXAM_POLICY', timing: null }] };
    expect(resolveSlotPolicy({ status: noTiming, dateKey: '2026-11-21', startsAt: null, nowMs: noon }).timing).toBeNull();
  });

  it('이미 시작한 칸은 시험 기간이어도 즉시 판정 정책(선착순)', () => {
    const r = resolveSlotPolicy({ status, dateKey: '2026-11-21', startsAt: new Date(noon - 60_000), nowMs: noon });
    expect(r.policy).toEqual({ name: STARTED_SLOT_POLICY, version: 7 });
    expect(r.timing).toBe('IMMEDIATE');
    expect(r.started).toBe(true);
  });

  it('막 시작하는 칸(시작 시각 == 지금)도 시작한 것으로 본다', () => {
    const r = resolveSlotPolicy({ status, dateKey: '2026-11-25', startsAt: new Date(noon), nowMs: noon });
    expect(r.started).toBe(true);
  });
});

describe('defaultExamPolicy (시험 기간 폼 기본값은 목록에서 고른다)', () => {
  it('평소 정책과 다른 첫 항목', () => {
    expect(defaultExamPolicy(['A', 'B', 'C'], 'A')).toBe('B');
    expect(defaultExamPolicy(['A', 'B'], 'B')).toBe('A');
  });
  it('하나뿐이면 그것, 목록이 비면 null', () => {
    expect(defaultExamPolicy(['A'], 'A')).toBe('A');
    expect(defaultExamPolicy([], 'A')).toBeNull();
  });
  it('현재 정책을 모르면 첫 항목', () => {
    expect(defaultExamPolicy(['A', 'B'], null)).toBe('A');
  });
});
