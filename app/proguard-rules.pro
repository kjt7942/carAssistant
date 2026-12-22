# 화면(JS)에서 이름으로 부르는 기능은 이름을 그대로 둔다.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keep class com.kjt7942.carassistant.MainActivity { *; }
-keep class com.kjt7942.carassistant.MainActivity$Bridge { *; }
-keep class com.kjt7942.carassistant.UpdatedReceiver { *; }
-keep class com.kjt7942.carassistant.KeepAliveService { *; }
-dontobfuscate

# 카카오모빌리티 길찾기 SDK는 리플렉션·직렬화(Gson/Retrofit)·Realm·코루틴을 쓰므로 관련 코드는 축소 대상에서 뺀다.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,Exceptions
-keep class com.kakaomobility.** { *; }
-keep class io.realm.** { *; }
-keep class retrofit2.** { *; }
-keep class com.google.gson.** { *; }
-keep class okhttp3.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }
-keep class androidx.car.app.** { *; }
-dontwarn com.kakaomobility.**
-dontwarn io.realm.**
-dontwarn retrofit2.**
-dontwarn okhttp3.**
-dontwarn okio.**
