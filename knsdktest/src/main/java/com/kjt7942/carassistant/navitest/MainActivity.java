package com.kjt7942.carassistant.navitest;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import com.kakaomobility.knsdk.KNLanguageType;
import com.kakaomobility.knsdk.KNRouteAvoidOption;
import com.kakaomobility.knsdk.KNRoutePriority;
import com.kakaomobility.knsdk.KNSDK;
import com.kakaomobility.knsdk.KNSDKDelegate;
import com.kakaomobility.knsdk.common.objects.KNError;
import com.kakaomobility.knsdk.guidance.knguidance.KNDriveGuidance;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_CitsGuideDelegate;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_GuideStateDelegate;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_LocationGuideDelegate;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_RouteGuideDelegate;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_SafetyGuideDelegate;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuidance_VoiceGuideDelegate;
import com.kakaomobility.knsdk.guidance.knguidance.KNGuideRouteChangeReason;
import com.kakaomobility.knsdk.guidance.knguidance.citsguide.KNGuide_Cits;
import com.kakaomobility.knsdk.guidance.knguidance.common.KNLocation;
import com.kakaomobility.knsdk.guidance.knguidance.locationguide.KNGuide_Location;
import com.kakaomobility.knsdk.guidance.knguidance.routeguide.KNGuide_Route;
import com.kakaomobility.knsdk.guidance.knguidance.routeguide.objects.KNMultiRouteInfo;
import com.kakaomobility.knsdk.guidance.knguidance.safetyguide.KNGuide_Safety;
import com.kakaomobility.knsdk.guidance.knguidance.safetyguide.objects.KNSafety;
import com.kakaomobility.knsdk.guidance.knguidance.safetyguide.objects.KNSafety_Camera;
import com.kakaomobility.knsdk.guidance.knguidance.safetyguide.objects.KNSafety_Caution;
import com.kakaomobility.knsdk.guidance.knguidance.voiceguide.KNGuide_Voice;
import com.kakaomobility.knsdk.trip.kntrip.KNTrip;
import com.kakaomobility.knsdk.trip.kntrip.knroute.KNRoute;
import com.kakaomobility.knsdk.ui.view.KNNaviView;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import kotlin.Unit;

/**
 * 길찾기 UI SDK의 "안전 운행 모드"(목적지 없이 주변 안전 정보 수신) 시험 화면.
 * 지도(KNNaviView) 위에 수신한 안전 정보(코드, 제한속도, 좌표)를 글로 쌓아 보여 주고 logcat(NAVITEST)에도 남긴다.
 * 방지턱(KNSafetyCode_Hump)이 실제로 오는지 확인하는 것이 목적이다.
 */
public class MainActivity extends AppCompatActivity implements
        KNGuidance_GuideStateDelegate, KNGuidance_LocationGuideDelegate, KNGuidance_RouteGuideDelegate,
        KNGuidance_SafetyGuideDelegate, KNGuidance_VoiceGuideDelegate, KNGuidance_CitsGuideDelegate {

    private static final String TAG = "NAVITEST";
    // 카카오 콘솔 > 카어시스턴트 > 플랫폼 키 > 네이티브 앱 키 "navitest" (패키지 com.kjt7942.carassistant.navitest)
    private static final String APP_KEY = "5a82689bd8d52d191e3df03c222dfa35";

    private KNNaviView naviView;
    private TextView logView;
    private ScrollView logScroll;
    private final StringBuilder logText = new StringBuilder();
    private final Set<Integer> seen = new HashSet<>();
    private KNLocation myLoc;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        naviView = new KNNaviView(this);
        root.addView(naviView, new FrameLayout.LayoutParams(-1, -1));

        logView = new TextView(this);
        logView.setTextColor(Color.WHITE);
        logView.setTextSize(13);
        logView.setBackgroundColor(0xCC000000);
        logView.setPadding(16, 8, 16, 8);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, 360, Gravity.BOTTOM);
        root.addView(logScroll, lp);
        setContentView(root);

        log("시작. SDK " + KNSDK.INSTANCE.sdkVersion());
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            startSdk();
        } else {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startSdk();
        else log("위치 권한이 거부되어 시험할 수 없습니다.");
    }

    private void startSdk() {
        KNSDK.INSTANCE.setDelegate(new KNSDKDelegate() {
            @Override
            public void knsdkFoundUnfinishedTrip(KNTrip trip, KNRoutePriority priority, int avoid) { }

            @Override
            public void knsdkNeedsLocationAuthorization() {
                log("SDK가 위치 권한을 요구합니다.");
            }
        });
        KNSDK.INSTANCE.initializeWithAppKey(APP_KEY, "0.1", "navitest", "navitest",
                KNLanguageType.KNLanguageType_KOREAN, (KNError err) -> {
                    runOnUiThread(() -> {
                        if (err != null) {
                            log("SDK 초기화 실패: " + err.getCode() + " " + err.getMsg());
                        } else {
                            log("SDK 초기화 성공. 안전 운행 모드 시작");
                            startSafeMode();
                        }
                    });
                    return Unit.INSTANCE;
                });
    }

    private void startSafeMode() {
        KNDriveGuidance g = KNSDK.INSTANCE.sharedGuidance();
        g.setGuideStateDelegate(this);
        g.setLocationGuideDelegate(this);
        g.setRouteGuideDelegate(this);
        g.setSafetyGuideDelegate(this);
        g.setVoiceGuideDelegate(this);
        g.setCitsGuideDelegate(this);
        // 경로(trip)를 주지 않으면 안전 운행 모드로 시작한다.
        naviView.initWithGuidance(g, null, KNRoutePriority.KNRoutePriority_Recommand,
                KNRouteAvoidOption.KNRouteAvoidOption_None.getValue());
    }

    // ---- 안전 정보: 이번 시험의 핵심 ----
    @Override
    public void guidanceDidUpdateSafetyGuide(KNGuidance guidance, KNGuide_Safety safetyGuide) {
        naviView.guidanceDidUpdateSafetyGuide(guidance, safetyGuide);
        if (safetyGuide != null) report("안내", safetyGuide.getSafetiesOnGuide());
    }

    @Override
    public void guidanceDidUpdateAroundSafeties(KNGuidance guidance, List<? extends KNSafety> safeties) {
        naviView.guidanceDidUpdateAroundSafeties(guidance, safeties);
        report("주변", safeties);
    }

    private void report(String kind, List<? extends KNSafety> list) {
        if (list == null) return;
        for (KNSafety s : list) {
            if (!seen.add(s.getSafetyId())) continue; // 같은 항목은 한 번만 적는다
            StringBuilder b = new StringBuilder("[" + kind + "] " + s.getCode().name());
            if (s instanceof KNSafety_Camera) b.append(" 제한속도=").append(((KNSafety_Camera) s).getSpeedLimit());
            if (s instanceof KNSafety_Caution) b.append(" limit=").append(((KNSafety_Caution) s).getLimit());
            KNLocation l = s.getLocation();
            if (l != null && l.getPos() != null) {
                b.append(" 좌표=").append((int) l.getPos().getX()).append(",").append((int) l.getPos().getY());
                if (myLoc != null && myLoc.getPos() != null) {
                    double dx = l.getPos().getX() - myLoc.getPos().getX();
                    double dy = l.getPos().getY() - myLoc.getPos().getY();
                    b.append(" 거리≈").append((int) Math.hypot(dx, dy)).append("(좌표 단위)");
                }
            }
            log(b.toString());
        }
    }

    // ---- 나머지 델리게이트는 화면(KNNaviView)에 그대로 넘긴다 ----
    @Override
    public void guidanceDidUpdateLocation(KNGuidance guidance, KNGuide_Location locationGuide) {
        naviView.guidanceDidUpdateLocation(guidance, locationGuide);
        if (locationGuide != null) myLoc = locationGuide.getLocation();
    }

    @Override
    public void guidanceGuideStarted(KNGuidance guidance) { naviView.guidanceGuideStarted(guidance); }

    @Override
    public void guidanceCheckingRouteChange(KNGuidance guidance) { naviView.guidanceCheckingRouteChange(guidance); }

    @Override
    public void guidanceRouteUnchanged(KNGuidance guidance) { naviView.guidanceRouteUnchanged(guidance); }

    @Override
    public void guidanceRouteUnchangedWithError(KNGuidance guidance, KNError error) {
        naviView.guidanceRouteUnchangedWithError(guidance, error);
    }

    @Override
    public void guidanceOutOfRoute(KNGuidance guidance) { naviView.guidanceOutOfRoute(guidance); }

    @Override
    public void guidanceRouteChanged(KNGuidance guidance, KNRoute fromRoute, KNLocation fromLocation,
                                     KNRoute toRoute, KNLocation toLocation, KNGuideRouteChangeReason reason) {
        naviView.guidanceRouteChanged(guidance);
    }

    @Override
    public void guidanceGuideEnded(KNGuidance guidance) { naviView.guidanceGuideEnded(guidance, false); }

    @Override
    public void guidanceDidUpdateRoutes(KNGuidance guidance, List<KNRoute> routes, KNMultiRouteInfo multiRouteInfo) {
        naviView.guidanceDidUpdateRoutes(guidance, routes, multiRouteInfo);
    }

    @Override
    public void guidanceDidUpdateIndoorRoute(KNGuidance guidance, KNRoute route) {
        naviView.guidanceDidUpdateIndoorRoute(guidance, route);
    }

    @Override
    public void guidanceDidUpdateRouteGuide(KNGuidance guidance, KNGuide_Route routeGuide) {
        naviView.guidanceDidUpdateRouteGuide(guidance, routeGuide);
    }

    @Override
    public boolean shouldPlayVoiceGuide(KNGuidance guidance, KNGuide_Voice voiceGuide, List<byte[]> newData) {
        return naviView.shouldPlayVoiceGuide(guidance, voiceGuide, newData);
    }

    @Override
    public void willPlayVoiceGuide(KNGuidance guidance, KNGuide_Voice voiceGuide) {
        naviView.willPlayVoiceGuide(guidance, voiceGuide);
    }

    @Override
    public void didFinishPlayVoiceGuide(KNGuidance guidance, KNGuide_Voice voiceGuide) {
        naviView.didFinishPlayVoiceGuide(guidance, voiceGuide);
    }

    @Override
    public void didUpdateCitsGuide(KNGuidance guidance, KNGuide_Cits citsGuide) {
        naviView.didUpdateCitsGuide(guidance, citsGuide);
    }

    private void log(String m) {
        Log.i(TAG, m);
        logText.append(m).append('\n');
        runOnUiThread(() -> {
            logView.setText(logText);
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }
}
