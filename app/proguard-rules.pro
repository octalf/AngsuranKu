-keepclassmembers class com.freehtmltoapk.shell.** {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.freehtmltoapk.shell.MainActivity
-keep class com.freehtmltoapk.shell.FilesProvider

-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.freehtmltoapk.** { *; }
