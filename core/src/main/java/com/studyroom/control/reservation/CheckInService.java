package com.studyroom.control.reservation;

import com.studyroom.control.reservation.api.IAttendance;
import com.studyroom.control.reservation.api.ICheckIn;
import com.studyroom.control.reservation.api.TransitionResult;
import java.time.Instant;

/** QR 체크인 이벤트 처리. */
public final class CheckInService implements ICheckIn {
    private final IAttendance lifecycle;

    public CheckInService(IAttendance lifecycle) {
        this.lifecycle = lifecycle;
    }

    @Override
    public TransitionResult checkIn(String reservationId, String roomId, Instant at) {
        return lifecycle.checkIn(reservationId, roomId, at);
    }
}
