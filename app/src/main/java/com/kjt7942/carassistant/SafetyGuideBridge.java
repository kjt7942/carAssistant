package com.kjt7942.carassistant;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.kakaomobility.knsdk.KNLanguageType;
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
import com.kakaomobility.knsdk.guidance.knguidance.voiceguide.KNGuide_Voice;
import com.kakaomobility.knsdk.trip.kntrip.KNTrip;
import com.kakaomobility.knsdk.trip.kntrip.knroute.KNRoute;

import java.util.ArrayList;
import java.util.List;

import kotlin.Unit;

/**
 * 카카오모빌리티 길찾기 SDK의 "안전 운행 모드"(지도·경로 없이 주변 방지턱·단속카메라를 받는다)를 켜고 끈다.
 * SDK가 음성을 낼 시점(shouldPlayVoiceGuide)과 위치가 바뀔 때마다 앞쪽 안전 정보와 속도를 listener에 알린다.
 * SDK 자체 음성은 재생하지 않는다(무엇을 언제 읽을지는 SafetyTracker와 앱의 안내 음성이 맡는다).
 */
public final class SafetyGuideBridge implements
        KNGuidance_GuideStateDelegate, KNGuidance_LocationGuideDelegate, KNGuidance_RouteGuideDelegate,
        KNGuidance_SafetyGuideDelegate, KNGuidance_VoiceGuideDelegate, KNGuidance_CitsGuideDelegate {

    public interface Listener {
        /** 메인 스레드에서 부른다. triggered는 SDK가 지금 음성 안내할 항목이며, 위치만 바뀌었으면 null. */
        void onSafety(List<SafetyItem> items, SafetyItem triggered, int speedKmh);
    }

    // 카카오 콘솔 > 카어시스턴트 > 플랫폼 키 > 네이티브 앱 키(패키지 com.kjt7942.carassistant). 클라이언트 키라 비밀이 아니다.
    private static final String APP_KEY = "dfd0c292a9737834e079944bc278cc85";
    private static final long RETRY_MS = 60_000;

    private static boolean installed;

    private final Application app;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable retry = this::start;
    private boolean wanted;
    private boolean initializing;
    private boolean ready;
    private boolean background;

    public SafetyGuideBridge(Application app, Listener listener) {
        this.app = app;
        this.listener = listener;
    }

    public void start() {
        wanted = true;
        main.removeCallbacks(retry);
        if (ready) begin();
        else if (!initializing) initialize();
    }

    public void stop() {
        wanted = false;
        main.removeCallbacks(retry);
        if (ready) KNSDK.INSTANCE.sharedGuidance().stop();
    }

    /** 앱 화면이 가려지거나 돌아온 것을 SDK에 알린다. 안내 중이면 SDK가 뒤에서도 위치를 계속 받는다. */
    public void setBackground(boolean value) {
        background = value;
        if (!ready) return;
        if (value) KNSDK.INSTANCE.handleDidEnterBackground();
        else KNSDK.INSTANCE.handleWillEnterForeground();
    }

    private void initialize() {
        initializing = true;
        if (!installed) {
            Log.i("SafetyGuide", "SDK 설치·초기화 시작");
            KNSDK.INSTANCE.install(app, app.getFilesDir() + "/knsdk");
            installed = true;
        }
        KNSDK.INSTANCE.setDelegate(new KNSDKDelegate() {
            @Override
            public void knsdkFoundUnfinishedTrip(KNTrip trip, KNRoutePriority priority, int avoid) { }

            @Override
            public void knsdkNeedsLocationAuthorization() { }
        });
        KNSDK.INSTANCE.initializeWithAppKey(APP_KEY, "0.2", "carassistant", "carassistant",
                KNLanguageType.KNLanguageType_KOREAN, (KNError err) -> {
                    main.post(() -> {
                        initializing = false;
                        if (err != null) { // 시동 직후 인터넷이 없을 수 있어 잠시 뒤 다시 시도한다
                            Log.w("SafetyGuide", "SDK 초기화 실패: " + err.getCode() + " " + err.getMsg());
                            if (wanted) main.postDelayed(retry, RETRY_MS);
                            return;
                        }
                        Log.i("SafetyGuide", "SDK 초기화 성공");
                        ready = true;
                        begin();
                    });
                    return Unit.INSTANCE;
                });
    }

    private void begin() {
        if (!wanted) return;
        KNDriveGuidance g = KNSDK.INSTANCE.sharedGuidance();
        g.setGuideStateDelegate(this);
        g.setLocationGuideDelegate(this);
        g.setRouteGuideDelegate(this);
        g.setSafetyGuideDelegate(this);
        g.setVoiceGuideDelegate(this);
        g.setCitsGuideDelegate(this);
        g.startWithoutTrip();
        if (background) setBackground(true);
    }

    @Override
    public boolean shouldPlayVoiceGuide(KNGuidance guidance, KNGuide_Voice voice, List<byte[]> data) {
        Object target = voice.getGuideObj();
        if (target instanceof KNSafety) {
            KNSafety s = (KNSafety) target;
            Log.i("SafetyGuide", "안내 시점 " + s.getCode().name() + " " + voice.getVoiceDist().name());
            notify(guidance, s);
        }
        return false;
    }

    @Override
    public void guidanceDidUpdateLocation(KNGuidance guidance, KNGuide_Location location) {
        notify(guidance, null);
    }

    private void notify(KNGuidance guidance, KNSafety triggered) {
        KNGuide_Location at = guidance.getLocationGuide();
        KNLocation here = at == null ? null : at.getLocation();
        int speed = at == null || at.getGpsOrigin() == null ? 0 : at.getGpsOrigin().getSpeed();
        KNGuide_Safety guide = guidance.getSafetyGuide();
        List<SafetyItem> items = new ArrayList<>();
        if (guide != null && guide.getSafetiesOnGuide() != null) {
            for (KNSafety s : guide.getSafetiesOnGuide()) if (!s.getPassed()) items.add(item(s, here));
        }
        SafetyItem now = triggered == null ? null : item(triggered, here);
        main.post(() -> listener.onSafety(items, now, speed));
    }

    private static SafetyItem item(KNSafety s, KNLocation here) {
        int limit = s instanceof KNSafety_Camera ? ((KNSafety_Camera) s).getSpeedLimit() : 0;
        int meters = here == null || s.getLocation() == null ? 0 : here.distToLocation(s.getLocation());
        return new SafetyItem(s.getSafetyId(), s.getCode().name(), limit, meters);
    }

    // ---- 쓰지 않는 콜백 ----
    @Override public void willPlayVoiceGuide(KNGuidance g, KNGuide_Voice v) { }
    @Override public void didFinishPlayVoiceGuide(KNGuidance g, KNGuide_Voice v) { }
    @Override public void guidanceDidUpdateSafetyGuide(KNGuidance g, KNGuide_Safety s) { }
    @Override public void guidanceDidUpdateAroundSafeties(KNGuidance g, List<? extends KNSafety> s) { }
    @Override public void guidanceGuideStarted(KNGuidance g) { }
    @Override public void guidanceCheckingRouteChange(KNGuidance g) { }
    @Override public void guidanceRouteUnchanged(KNGuidance g) { }
    @Override public void guidanceRouteUnchangedWithError(KNGuidance g, KNError e) { }
    @Override public void guidanceOutOfRoute(KNGuidance g) { }
    @Override public void guidanceRouteChanged(KNGuidance g, KNRoute a, KNLocation b, KNRoute c, KNLocation d, KNGuideRouteChangeReason r) { }
    @Override public void guidanceGuideEnded(KNGuidance g) { }
    @Override public void guidanceDidUpdateRoutes(KNGuidance g, List<KNRoute> r, KNMultiRouteInfo m) { }
    @Override public void guidanceDidUpdateIndoorRoute(KNGuidance g, KNRoute r) { }
    @Override public void guidanceDidUpdateRouteGuide(KNGuidance g, KNGuide_Route r) { }
    @Override public void didUpdateCitsGuide(KNGuidance g, KNGuide_Cits c) { }
}
