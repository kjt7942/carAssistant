package com.kjt7942.carassistant.navitest

import android.app.Application
import com.kakaomobility.knsdk.KNSDK

class NaviTestApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 콘텍스트 등록과 SDK 파일(DB 등) 저장 경로
        KNSDK.install(this, "$filesDir/knsdk")
    }
}
