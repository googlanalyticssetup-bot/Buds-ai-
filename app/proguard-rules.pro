# OmniVoice Local Super-Agent R8 / ProGuard Rules
# Keeps native JNI bindings for MediaPipe GenAI, Vosk/JNA, and PDFBox Android

-keepattributes SourceFile,LineNumberTable

# MediaPipe Tasks GenAI (Local LlmInference)
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Vosk Offline Speech Recognition & JNA native bridges
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-dontwarn org.vosk.**
-dontwarn com.sun.jna.**

# PDFBox Android (Offline PDF text extraction)
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn org.bouncycastle.**
