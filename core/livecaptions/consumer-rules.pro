# JNI entry points are looked up by name from native code.
-keep class dev.anilbeesetti.nextplayer.core.livecaptions.asr.TinyAsrNative { native <methods>; }
# ONNX Runtime calls back into its Java classes from native code.
-keep class ai.onnxruntime.** { *; }
# sherpa-onnx's JNI library reads these config classes by field name and builds results through
# their constructors (vendored Kotlin API).
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class dev.anilbeesetti.nextplayer.core.livecaptions.asr.VoxMnnNative { native <methods>; }
-keep class dev.anilbeesetti.nextplayer.core.livecaptions.translate.CTranslate2Native { native <methods>; }
