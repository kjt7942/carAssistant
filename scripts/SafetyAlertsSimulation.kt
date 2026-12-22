package com.kjt7942.carassistant

import kotlin.math.cos

fun main() {
    val lat = 37.0
    val lon = 127.0
    fun point(id: Int, north: Double, east: Double = 0.0, limit: Int = 50) =
        SafetyPoint(id, lat + north / 111_195.0, lon + east / (111_195.0 * cos(Math.toRadians(lat))), limit)
    fun fix(north: Double, kmh: Double, bearing: Double = 0.0) =
        DrivingFix(lat + north / 111_195.0, lon, bearing, kmh / 3.6)

    val camera = point(1, 300.0)
    val points = listOf(camera, point(2, -30.0), point(3, 70.0, 45.0), point(4, 350.0))
    val announced = mutableSetOf<Int>()
    val warned = mutableSetOf<Int>()
    fun step(north: Double, kmh: Double, bearing: Double = 0.0) =
        nextSafetyAlert(fix(north, kmh, bearing), points, announced, warned)
    check(step(-10.0, 60.0) == null)
    check(step(0.0, 30.0) == null)
    check(step(100.0, 0.0) == null)
    val initial = step(0.0, 70.0)!!
    check(initial.point == camera && initial.introduction && initial.speeding)
    check(initial.message() == "300미터 앞 시속 50 단속카메라입니다. 제한속도를 초과했습니다. 속도를 줄이세요.")
    announced.add(camera.id)
    warned.add(camera.id)
    check(step(30.0, 50.0) == null)
    check(step(30.0, 55.0) == null)
    check(nextSafetyAlert(fix(310.0, 60.0), listOf(camera), emptySet(), emptySet()) == null)
    check(nextSafetyAlert(fix(0.0, 70.0, 180.0), listOf(camera), emptySet(), emptySet()) == null)

    val near = listOf(point(5, 110.0))
    val atLimit = nextSafetyAlert(fix(0.0, 50.0), near, emptySet(), emptySet())!!
    check(atLimit.introduction && !atLimit.speeding)
    val later = nextSafetyAlert(fix(10.0, 55.0), near, setOf(5), emptySet())!!
    check(!later.introduction && later.speeding)
    check(nextSafetyAlert(fix(20.0, 55.0), near, setOf(5), setOf(5)) == null)
    val unknown = nextSafetyAlert(fix(0.0, 55.0), listOf(point(6, 100.0, limit = 0)), emptySet(), emptySet())!!
    check(unknown.message() == "100미터 앞 단속카메라입니다.")
    check(nextSafetyAlert(fix(0.0, 55.0, 90.0), listOf(point(7, 0.0, 100.0)), emptySet(), emptySet())?.point?.id == 7)
    val history = SafetyAlertHistory()
    fun revisit(north: Double, kmh: Double, bearing: Double = 0.0): SafetyAlert? {
        val location = fix(north, kmh, bearing)
        history.updatePosition(location.latitude, location.longitude)
        return history.nextAlert(location, listOf(camera))
    }
    history.record(revisit(0.0, 70.0)!!)
    check(revisit(550.0, 70.0, 180.0) == null)
    repeat(3) { revisit(1_790.0, 60.0) }
    check(revisit(550.0, 70.0, 180.0) == null)
    // 두 번의 먼 위치라도 다음 측정값이 카메라 가까이 돌아오면 이탈로 세지 않는다.
    revisit(1_880.0, 60.0)
    revisit(1_900.0, 60.0)
    check(revisit(550.0, 70.0, 180.0) == null)
    revisit(1_860.0, 60.0)
    revisit(1_880.0, 60.0)
    revisit(1_900.0, 60.0)
    val returnAlert = revisit(550.0, 70.0, 180.0)!!
    check(returnAlert.point == camera && returnAlert.introduction && returnAlert.speeding)
    history.record(returnAlert)
    check(revisit(525.0, 70.0, 180.0) == null)
    println("가상 주행 19개 검증 통과")
}
