package com.studyroom.asis;

import java.time.Instant;
import java.util.List;

/** AS-IS 예약 한 건. */
public record Reservation(long id, String roomId, Instant startsAt, List<String> memberIds, ReservationStatus status) {
}
