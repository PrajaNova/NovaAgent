# Project-specific ProGuard rules

-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.jetbrains.annotations.**

# OkHttp optional TLS providers that are absent on Android.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# LiteRT-LM (phone brain): the JNI library calls back into these classes by name and the AAR ships no
# consumer rules. Release/R8 behaviour is not yet verified on device.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }

# Phone tools. Toggle runs `svc`/`cmd` through Shizuku's private newProcess (reflection, see Toggle.kt).
-keepclassmembers class rikka.shizuku.Shizuku { *** newProcess(...); }
# PdfBox-Android: JPEG2000 decoder is optional; BouncyCastle is excluded (encrypted PDFs aren't read).
-dontwarn com.gemalto.jp2.**

# MediaPipe text to speech (Pocket voice): same JNI-by-name situation as LiteRT-LM.
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# UniFFI / JNA
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.nova_ffi.** { *; }
