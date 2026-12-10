# WebView 桥
-keepclassmembers class top.imsyy.splayernext.bridge.** {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class top.imsyy.splayernext.bridge.** { *; }

# Room
-keep class top.imsyy.splayernext.data.entity.** { *; }

# Media3
-dontwarn androidx.media3.**
