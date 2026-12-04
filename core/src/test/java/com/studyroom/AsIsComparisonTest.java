package com.studyroom;

import com.studyroom.demo.AsIsComparison;
import com.studyroom.demo.AsIsComparison.NoShow;
import com.studyroom.demo.AsIsComparison.Params;
import com.studyroom.demo.AsIsComparison.Peak;
import com.studyroom.demo.AsIsComparison.Switch;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * AS-IS 비교 측정(AsIsComparison)을 작은 값으로 돌려 방향만 확인한다. 정확한 ms는 보지 않는다.
 * 연결 풀이 모자란 상황(풀 4개, SSO가 느리고 AS-IS가 요청 내내 연결을 쥠)을 가정한다.
 */
public class AsIsComparisonTest {
    private static Params small() {
        Params p = new Params();
        p.n = 100;
        p.slots = 10;
        p.pool = 4;
        p.web = 50;
        p.dbMs = 5;
        p.timeoutMs = 5000;
        p.ssoMs = 50;
        p.asisTx = true;
        p.edgeMs = 5;
        return p;
    }

    @Test
    public void peakLoadToBeRespondsFasterAndLosesNothing() throws Exception {
        Params p = small();
        Peak asIs = AsIsComparison.peakAsIs(p);
        Peak toBe = AsIsComparison.peakToBe(p);

        assertEquals("AS-IS도 유니크 제약 덕에 이중 예약은 없다", 0, asIs.doubleBooked);
        assertEquals("AS-IS는 슬롯당 1건만 확정", p.slots, asIs.confirmed);
        assertEquals(0, asIs.lost);

        assertEquals("TO-BE 이중 예약 0", 0, toBe.doubleBooked);
        assertEquals("TO-BE 유실 0", 0, toBe.lost);
        assertEquals("TO-BE 오류 0", 0, toBe.errors);
        assertEquals("TO-BE도 슬롯당 1건만 확정", p.slots, toBe.confirmed);
        assertEquals(p.n, toBe.confirmed + toBe.rejected);

        assertTrue("연결 풀이 모자라면 TO-BE 응답이 더 빠르다: TO-BE " + toBe.respP(95) + "ms, AS-IS " + asIs.respP(95) + "ms",
                toBe.respP(95) < asIs.respP(95));
    }

    @Test
    public void policySwitchDoesNotFailRequestsInToBeButRedeployDoesInAsIs() throws Exception {
        Params p = new Params();
        p.rate = 25;
        p.streamSec = 2;
        p.switchAtSec = 1;
        p.switchIdleMs = 100;
        p.redeploySec = 60;
        Switch asIs = AsIsComparison.switchAsIs(p);
        Switch toBe = AsIsComparison.switchToBe(p);

        assertTrue("AS-IS는 재배포 동안 실패한다", asIs.errors5xx > 0);
        assertEquals("TO-BE는 변경 중 5xx 0", 0, toBe.errors5xx);
        assertTrue("TO-BE 전환이 끝났다", !Double.isNaN(toBe.switchSeconds));
        assertEquals("TO-BE 유실 0", 0, toBe.toBeLost);
        assertEquals("접수된 요청은 전부 저장소에 있다", toBe.accepted, toBe.toBeRows);
    }

    @Test
    public void noShowRoomsAreRecoveredOnlyInToBe() throws Exception {
        Params p = new Params();
        NoShow asIs = AsIsComparison.noShowAsIs(p);
        NoShow toBe = AsIsComparison.noShowToBe(p);

        assertEquals(10, asIs.noShows);
        assertEquals("AS-IS는 노쇼 방을 되찾지 못한다", 0, asIs.released);
        assertEquals(0, asIs.secondOk);
        assertEquals(asIs.noShows, asIs.secondRejected409);
        assertEquals(60, asIs.emptyMinutesPerNoShow);

        assertEquals(toBe.noShows, toBe.released);
        assertEquals("두 번째 학생이 전부 잡는다", toBe.noShows, toBe.secondOk);
        assertEquals("온 사람은 전부 입실 처리되고 자리를 지킨다", toBe.attendees, toBe.attendeesCheckedIn);
        assertEquals(toBe.attendees, toBe.attendeesStillHeld);
        assertTrue(toBe.emptyMinutesPerNoShow < asIs.emptyMinutesPerNoShow);
    }
}
