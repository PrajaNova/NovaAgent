# Project-specific ProGuard rules

# --- Cloud backends (Task 13). Release/R8 behaviour is verified in Task 16. ---
# The Anthropic SDK ships its own R8 rules (META-INF/proguard/anthropic-java-*.pro) covering its Jackson-bound
# models and the Kotlin reflection Jackson uses. These are extra safety for Jackson/kotlin-reflect.
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-keep class com.fasterxml.jackson.databind.ext.** { *; }
-keep class com.fasterxml.jackson.module.kotlin.** { *; }
-keep class com.fasterxml.jackson.datatype.jdk8.** { *; }
-keep class com.fasterxml.jackson.datatype.jsr310.** { *; }
-dontwarn java.beans.**
-dontwarn org.w3c.dom.bootstrap.DOMImplementationRegistry
-dontwarn com.fasterxml.jackson.databind.ext.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.jetbrains.annotations.**

# OkHttp optional TLS providers that are absent on Android.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# kotlinx.serialization: Gemini uses only the JsonElement tree API (no @Serializable classes); the
# library's bundled rules cover the rest.

# LiteRT-LM (phone brain): the JNI library calls back into these classes by name and the AAR ships no
# consumer rules. Release/R8 behaviour is not yet verified on device.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }

# Phone tools. Toggle runs `svc`/`cmd` through Shizuku's private newProcess (reflection, see Toggle.kt).
-keepclassmembers class rikka.shizuku.Shizuku { *** newProcess(...); }
# PdfBox-Android: JPEG2000 decoder is optional; BouncyCastle is excluded (encrypted PDFs aren't read).
-dontwarn com.gemalto.jp2.**
