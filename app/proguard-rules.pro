# WebRTC's AAR ships no consumer ProGuard rules. The minified perf build must keep the
# Java classes and members looked up by libjingle's JNI (including callbacks/interfaces).
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Tesseract4Android's local AAR also has no consumer rules; keep its JNI/reflection surface.
-keep class com.googlecode.tesseract.android.** { *; }
-dontwarn com.googlecode.tesseract.android.**
