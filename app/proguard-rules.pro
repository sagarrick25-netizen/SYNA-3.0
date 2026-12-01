# Keep WebAppBridge methods exposed to WebView JavaScript
-keepclassmembers class com.syna.assistant.bridge.WebAppBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface
-keepattributes *Annotation*

# Keep OkHttp and Kotlin Coroutines
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
