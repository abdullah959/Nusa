# WebRTC's AAR ships no consumer ProGuard rules. The native JNI_OnLoad resolves
# Java classes/methods/fields by source name and aborts the process (SIGABRT,
# java_class == null) when R8 renamed or stripped them, so keep everything.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keepclasseswithmembernames class * {
    native <methods>;
}
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod

# Tesseract4Android's local AAR also has no consumer rules; keep its JNI/reflection surface.
-keep class com.googlecode.tesseract.android.** { *; }
-dontwarn com.googlecode.tesseract.android.**
