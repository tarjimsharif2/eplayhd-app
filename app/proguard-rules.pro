# ePlayHD: R8 keeps for the parts reflection/Firebase needs.
# Everything else may be stripped to keep the APK small.
-keep class net.eplayhd.app.** { *; }
-keep class com.google.firebase.** { *; }
-dontwarn com.google.firebase.**
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.android.gms.**
