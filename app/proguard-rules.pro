# WebView 通过反射加载 JS 桥接类，R8 会把这些引用判成无用。
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class android.webkit.** { *; }
-dontwarn android.webkit.**
