package com.kjt7942.carassistant

/** 카카오 SDK가 안내 중인 안전 정보 하나. meters는 현재 위치에서 남은 거리(m). */
internal data class SafetyItem(val id: Int, val code: String, val limitKmh: Int, val meters: Int) {
    fun speeding(speedKmh: Int) = limitKmh > 0 && speedKmh > limitKmh
}

/** 화면과 음성에 쓰는 이름. 안내하지 않는 종류는 null. */
internal fun safetyTitle(code: String, limitKmh: Int): String? {
    val name = code.removePrefix("KNSafetyCode_")
    val limit = if (limitKmh > 0) "시속 $limitKmh " else ""
    return when {
        name == "Hump" -> "방지턱"
        name == "ChildrenProtectionZone" -> "어린이 보호구역"
        name == "TrafficCollectionCamera" -> null // 교통량 수집용이라 단속하지 않는다
        name.startsWith("SpeedViolationSectionOut") -> "${limit}구간단속 종료 지점"
        name.startsWith("SpeedViolationSection") -> "${limit}구간단속"
        name.endsWith("Camera") -> "${limit}단속카메라"
        else -> null
    }
}

/** 한 번에 읽을 안내. announce: 처음 알림, warn: 과속 경고. */
internal data class SafetyNotice(val item: SafetyItem, val announce: Boolean, val warn: Boolean) {
    fun message(): String {
        val title = safetyTitle(item.code, item.limitKmh)
        val intro = if (title == "어린이 보호구역") "어린이 보호구역입니다. 속도를 줄이세요." else "전방 ${title}입니다."
        val warning = "제한속도를 초과했습니다. 속도를 줄이세요."
        return if (!announce) warning else if (warn) "$intro $warning" else intro
    }
}

/** 항목마다 알림과 과속 경고를 한 번씩만 내보낸다. 실제로 읽기 시작한 것만 끝난 것으로 친다. */
internal class SafetyTracker {
    private class Seen(var at: Long) {
        var announced = false
        var warned = false
    }

    private val seen = HashMap<Int, Seen>()

    /** SDK가 음성 안내 시점을 알린 항목부터 다룬다. */
    fun trigger(item: SafetyItem, now: Long) {
        if (safetyTitle(item.code, item.limitKmh) != null) seen.getOrPut(item.id) { Seen(now) }.at = now
    }

    /**
     * 다루는 중인 앞쪽 항목을 가까운 순서로 준다. 한동안 보이지 않은 항목은 잊어, 다시 지날 때 또 알린다.
     * 주차·신호 대기처럼 거의 멈춰 있으면 비워 두고, 다시 달리면 그때 알린다.
     * 시내에서 너무 일찍 알리지 않도록 느리면 100m, 빠르면 500m 안에 들어온 것만 준다.
     */
    fun ahead(items: List<SafetyItem>, speedKmh: Int, now: Long): List<SafetyItem> {
        for (item in items) seen[item.id]?.at = now
        seen.values.removeAll { now - it.at > FORGET_MS }
        if (speedKmh < MIN_SPEED_KMH) return emptyList()
        val range = if (speedKmh < FAST_KMH) SLOW_RANGE_M else FAST_RANGE_M
        return items.filter { it.id in seen && it.meters in 0..range }.sortedBy { it.meters }
    }

    fun next(ahead: List<SafetyItem>, speedKmh: Int): SafetyNotice? {
        for (item in ahead) {
            val state = seen[item.id] ?: continue
            val warn = item.speeding(speedKmh) && !state.warned
            if (!state.announced || warn) return SafetyNotice(item, !state.announced, warn)
        }
        return null
    }

    fun delivered(notice: SafetyNotice) {
        val state = seen[notice.item.id] ?: return
        state.announced = true
        if (notice.warn) state.warned = true
    }

    private companion object {
        const val FORGET_MS = 60_000L
        const val MIN_SPEED_KMH = 10
        const val FAST_KMH = 60
        const val SLOW_RANGE_M = 100
        const val FAST_RANGE_M = 500
    }
}
