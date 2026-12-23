-keep class com.q.app.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepattributes *Annotation*,JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Hawkeye + Shizuku keep rules
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-keep class com.q.app.** { *; }

-keep class moe.shizuku.** { *; }
-keepclassmembers class rikka.shizuku.Shizuku { *; }
-dontwarn moe.shizuku.**
