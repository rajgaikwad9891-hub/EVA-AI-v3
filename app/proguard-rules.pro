-keep class com.eva.ai.data.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**

# Vosk + JNA native bindings
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-dontwarn java.awt.**
-dontwarn javax.swing.**
