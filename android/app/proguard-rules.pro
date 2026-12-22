# Project-specific ProGuard rules

-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.jetbrains.annotations.**

# Phone tools. Toggle runs `svc`/`cmd` through Shizuku's private newProcess (reflection, see Toggle.kt).
-keepclassmembers class rikka.shizuku.Shizuku { *** newProcess(...); }
# PdfBox-Android: JPEG2000 decoder is optional; BouncyCastle is excluded (encrypted PDFs aren't read).
-dontwarn com.gemalto.jp2.**

# MediaPipe text to speech (legacy rule).
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# UniFFI / JNA
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.nova_ffi.** { *; }

# Accessibility overlay constructed via Class.forName in AppGraph
