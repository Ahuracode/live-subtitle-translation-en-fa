# JNI entry points are looked up by name from native code.
-keep class dev.anilbeesetti.nextplayer.core.livecaptions.asr.TinyAsrNative { native <methods>; }
-keep class dev.anilbeesetti.nextplayer.core.livecaptions.lid.TinyLidNative { native <methods>; }
# ONNX Runtime calls back into its Java classes from native code.
-keep class ai.onnxruntime.** { *; }
