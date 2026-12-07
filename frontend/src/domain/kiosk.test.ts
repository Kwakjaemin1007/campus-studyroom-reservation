import { describe, expect, it } from 'vitest';
import { KIOSK_ROOM_REQUIRED_MESSAGE, kioskScanBlockReason } from './kiosk';

describe('키오스크 스캔 전 검사', () => {
  it('호실이 없으면 스캔을 막고 이유를 알려 준다', () => {
    expect(kioskScanBlockReason('', 'RSV:R-1')).toBe(KIOSK_ROOM_REQUIRED_MESSAGE);
    expect(kioskScanBlockReason('  ', 'RSV:R-1')).toBe(KIOSK_ROOM_REQUIRED_MESSAGE);
    expect(kioskScanBlockReason(null, 'RSV:R-1')).toBe(KIOSK_ROOM_REQUIRED_MESSAGE);
    expect(kioskScanBlockReason(undefined, 'RSV:R-1')).toBe(KIOSK_ROOM_REQUIRED_MESSAGE);
  });

  it('호실이 있고 QR 문자열이 있으면 통과', () => {
    expect(kioskScanBlockReason('ENG-KC-1', 'RSV:R-1')).toBeNull();
  });

  it('QR 문자열이 비면 막는다', () => {
    expect(kioskScanBlockReason('ENG-KC-1', '  ')).not.toBeNull();
  });
});
