package com.kjt7942.carassistant

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class SafetyPointKind(val label: String) {
    CAMERA("단속카메라")
}

internal data class SafetyPoint(
    val id: Int,
    val latitude: Double,
    val longitude: Double,
    val speedLimitKmh: Int,
    val kind: SafetyPointKind = SafetyPointKind.CAMERA
)

internal data class DrivingFix(
    val latitude: Double,
    val longitude: Double,
    val bearing: Double,
    val speedMps: Double
)

internal data class SafetyAlert(
    val point: SafetyPoint,
    val distanceMeters: Double,
    val introduction: Boolean,
    val speeding: Boolean
) {
    fun message(): String {
        val warning = "제한속도를 초과했습니다. 속도를 줄이세요."
        if (!introduction) return warning
        val distance = (distanceMeters / 10).roundToInt() * 10
        val speed = if (point.speedLimitKmh > 0) "시속 ${point.speedLimitKmh} " else ""
        val notice = "${distance}미터 앞 ${speed}${point.kind.label}입니다."
        return if (speeding) "$notice $warning" else notice
    }
}

internal class SafetyAlertHistory {
    private val announced = mutableSetOf<Int>()
    private val warned = mutableSetOf<Int>()
    private val departureFixes = mutableMapOf<SafetyPoint, Int>()

    fun updatePosition(latitude: Double, longitude: Double) {
        val longitudeScale = 111_195.0 * cos(Math.toRadians(latitude))
        val entries = departureFixes.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val point = entry.key
            val north = (point.latitude - latitude) * 111_195.0
            val east = (point.longitude - longitude) * longitudeScale
            val distant = north * north + east * east >= 1_500.0 * 1_500.0
            val count = if (distant) entry.value + 1 else 0
            if (count >= 3) {
                announced.remove(point.id)
                warned.remove(point.id)
                entries.remove()
            } else {
                entry.setValue(count)
            }
        }
    }

    fun nextAlert(fix: DrivingFix, points: List<SafetyPoint>): SafetyAlert? =
        nextSafetyAlert(fix, points, announced, warned)

    fun record(alert: SafetyAlert) {
        if (alert.introduction) announced.add(alert.point.id)
        if (alert.speeding) warned.add(alert.point.id)
        departureFixes[alert.point] = 0
    }
}

/** GPS 진행 방향에 지점을 투영해 전방의 알림 하나를 고른다. */
internal fun nextSafetyAlert(
    fix: DrivingFix,
    points: List<SafetyPoint>,
    announced: Set<Int>,
    warned: Set<Int>
): SafetyAlert? {
    if (!fix.bearing.isFinite() || !fix.speedMps.isFinite() || fix.speedMps < 2.5) return null
    val lookahead = (fix.speedMps * 18).coerceIn(120.0, 650.0)
    val heading = Math.toRadians(fix.bearing)
    val headingEast = sin(heading)
    val headingNorth = cos(heading)
    val metersPerDegree = 111_195.0
    val longitudeScale = metersPerDegree * cos(Math.toRadians(fix.latitude))
    var nearest: SafetyAlert? = null
    for (point in points) {
        val introduction = point.id !in announced
        val speeding = point.speedLimitKmh > 0 &&
            fix.speedMps * 3.6 > point.speedLimitKmh &&
            point.id !in warned
        if (!introduction && !speeding) continue

        val north = (point.latitude - fix.latitude) * metersPerDegree
        if (abs(north) > lookahead) continue
        val east = (point.longitude - fix.longitude) * longitudeScale
        val ahead = east * headingEast + north * headingNorth
        val sideways = abs(east * headingNorth - north * headingEast)
        if (ahead < 15 || ahead > lookahead || sideways > minOf(32.0, ahead * 0.5)) continue
        if (ahead < (nearest?.distanceMeters ?: Double.POSITIVE_INFINITY)) {
            nearest = SafetyAlert(point, ahead, introduction, speeding)
        }
    }
    return nearest
}
