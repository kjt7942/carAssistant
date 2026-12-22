package com.kjt7942.carassistant

/** 카카오 SDK의 안전 정보 코드를 안내 문장으로 바꾼다. 안내하지 않는 종류는 null. */
internal fun safetyMessage(code: String, speedLimitKmh: Int): String? {
    val name = code.removePrefix("KNSafetyCode_")
    val limit = if (speedLimitKmh > 0) "시속 $speedLimitKmh " else ""
    return when {
        name == "Hump" -> "전방 방지턱입니다."
        name == "ChildrenProtectionZone" -> "어린이 보호구역입니다. 속도를 줄이세요."
        "SpeedViolationSection" in name -> "전방 ${limit}구간단속입니다."
        name.endsWith("Camera") -> "전방 ${limit}단속카메라입니다."
        else -> null
    }
}
