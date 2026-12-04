# NetworkMonitor Android ProGuard / R8 Keep Rules
-keep class com.myapps.networkmonitor.core.model.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
