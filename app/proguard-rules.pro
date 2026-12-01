# ProGuard rules for DaLang
-keepattributes *Annotation*
-keepattributes SourceFile,LineNumberTable

# MapLibre
-keep class org.maplibre.** { *; }
-dontwarn org.maplibre.**

# sherpa-onnx: JNI ruft Kotlin-Klassen/Felder per Name auf
-keep class com.k2fsa.sherpa.onnx.** { *; }
