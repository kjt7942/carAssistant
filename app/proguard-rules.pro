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

# 카카오모빌리티 길찾기 SDK는 리플렉션·Realm을 쓰므로 코드 축소 대상에서 뺀다.
-keep class com.kakaomobility.** { *; }
-keep class io.realm.** { *; }
-dontwarn com.kakaomobility.**
-dontwarn io.realm.**
