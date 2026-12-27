# Keep AndroidX / Material components & Kotlin coroutines metadata
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn kotlinx.coroutines.**
