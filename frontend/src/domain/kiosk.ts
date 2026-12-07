/**
 * 키오스크(호실 입구 기기)의 스캔 전 검사.
 * 호실을 고르지 않은 기기는 어느 방 예약이든 입실시켜 버리므로(서버 WRONG_ROOM 판정이 호실이 있어야 동작한다)
 * 호실이 정해지기 전에는 스캔을 보내지 않는다.
 */
export const KIOSK_ROOM_REQUIRED_MESSAGE = '이 기기의 호실을 먼저 선택해 주세요. 호실을 정하지 않으면 스캔할 수 없습니다.';

/** 스캔을 보내도 되면 null, 안 되면 화면에 보일 이유 */
export function kioskScanBlockReason(roomId: string | null | undefined, payload: string): string | null {
  if (!roomId || roomId.trim() === '') return KIOSK_ROOM_REQUIRED_MESSAGE;
  if (payload.trim() === '') return '스캔할 QR 문자열이 비어 있습니다.';
  return null;
}
