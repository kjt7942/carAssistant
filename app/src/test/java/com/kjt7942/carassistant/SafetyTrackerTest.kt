package com.kjt7942.carassistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 가상 주행: SDK 이벤트를 흉내 내 알림·과속 경고가 언제 몇 번 나오는지 확인한다. */
class SafetyTrackerTest {
    private val tracker = SafetyTracker()
    private fun camera(meters: Int, id: Int = 1, limit: Int = 50) =
        SafetyItem(id, "KNSafetyCode_SpeedViolationCamera", limit, meters)
    private fun hump(meters: Int, id: Int = 2) = SafetyItem(id, "KNSafetyCode_Hump", 0, meters)
    private fun step(now: Long, speed: Int, vararg items: SafetyItem) =
        tracker.next(tracker.ahead(items.toList(), speed, now), speed)

    @Test fun announcesOnceThenWarnsOnceWhenSpeeding() {
        assertNull("SDK가 알리기 전에는 조용하다", step(0, 80, camera(100)))
        tracker.trigger(camera(100), 1000)
        val intro = step(1000, 50, camera(100))!!
        assertEquals("전방 시속 50 단속카메라입니다.", intro.message())
        tracker.delivered(intro)
        assertNull("제한속도와 같으면 경고하지 않는다", step(2000, 50, camera(80)))
        val warning = step(3000, 51, camera(60))!!
        assertEquals("제한속도를 초과했습니다. 속도를 줄이세요.", warning.message())
        tracker.delivered(warning)
        assertNull(step(4000, 70, camera(40)))
    }

    @Test fun combinesIntroAndWarning() {
        tracker.trigger(camera(300), 0)
        assertEquals("전방 시속 50 단속카메라입니다. 제한속도를 초과했습니다. 속도를 줄이세요.", step(0, 70, camera(300))!!.message())
    }

    @Test fun undeliveredNoticeIsRetriedUntilPassed() {
        tracker.trigger(hump(100), 0)
        step(0, 30, hump(100)) // 비서가 말하는 중이라 읽지 못함
        assertEquals("전방 방지턱입니다.", step(3000, 30, hump(60))!!.message())
        assertNull(step(9000, 30, hump(-5)))
        assertNull(step(10_000, 30))
    }

    @Test fun announcesAgainOnlyAfterLeaving() {
        tracker.trigger(hump(100), 0)
        tracker.delivered(step(0, 30, hump(100))!!)
        step(50_000, 0, hump(90)) // 정체로 계속 앞에 있음
        tracker.trigger(hump(80), 100_000)
        assertNull(step(100_000, 20, hump(80)))
        step(170_000, 40)
        tracker.trigger(hump(100), 171_000)
        assertTrue(step(171_000, 30, hump(100))!!.announce)
    }

    @Test fun quietWhileParkedThenAnnouncesWhenMoving() {
        tracker.trigger(hump(60), 0)
        assertNull(step(0, 0, hump(60)))
        assertTrue("화면 표시도 하지 않는다", tracker.ahead(listOf(hump(60)), 9, 50_000).isEmpty())
        assertEquals("전방 방지턱입니다.", step(100_000, 10, hump(50))!!.message())
    }

    @Test fun waitsUntil100mBelow60kmh() {
        tracker.trigger(camera(1000), 0) // SDK는 약 1km 앞에서 알린다
        assertTrue("화면 표시도 하지 않는다", tracker.ahead(listOf(camera(101)), 59, 1000).isEmpty())
        assertTrue(step(2000, 59, camera(100))!!.announce)
    }

    @Test fun waitsUntil500mFrom60kmh() {
        tracker.trigger(camera(1000), 0)
        assertTrue(tracker.ahead(listOf(camera(501)), 60, 1000).isEmpty())
        assertTrue(step(2000, 60, camera(500))!!.announce)
    }

    @Test fun nearestFirst() {
        tracker.trigger(camera(90), 0)
        tracker.trigger(hump(50), 0)
        assertEquals(2, step(0, 30, camera(90), hump(50))!!.item.id)
    }

    @Test fun titles() {
        assertEquals("시속 100 구간단속", safetyTitle("KNSafetyCode_SpeedViolationSectionInCamera", 100))
        assertEquals("시속 100 구간단속 종료 지점", safetyTitle("KNSafetyCode_SpeedViolationSectionOutCamera", 100))
        assertEquals("단속카메라", safetyTitle("KNSafetyCode_SignalViolationCamera", 0))
        assertNull(safetyTitle("KNSafetyCode_TrafficCollectionCamera", 0))
        assertNull(safetyTitle("KNSafetyCode_RestArea", 0))
        tracker.trigger(SafetyItem(9, "KNSafetyCode_RestArea", 0, 100), 0)
        assertNull(step(0, 90, SafetyItem(9, "KNSafetyCode_RestArea", 0, 100)))
    }
}
