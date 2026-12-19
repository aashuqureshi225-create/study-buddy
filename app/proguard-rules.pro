# JNI: native methods and the callback interface are looked up by name from C++
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.aashu.pocketagent.LlamaBridge { *; }
-keep interface com.aashu.pocketagent.TokenCallback { *; }
-keep class * implements com.aashu.pocketagent.TokenCallback { *; }
# WebView bridge
-keep class com.aashu.pocketagent.NativeLLM { *; }
-keepclassmembers class com.aashu.pocketagent.NativeLLM { @android.webkit.JavascriptInterface <methods>; }
-keepattributes JavascriptInterface
