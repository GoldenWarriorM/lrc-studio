-keep class com.lrcstudio.app.** { *; }
-dontwarn javax.annotation.**

# kotlinx.coroutines
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**
-keepclassmembers class kotlinx.coroutines.** { *; }

# kotlinx.serialization
-keep,includedescriptorclasses class com.lrcstudio.app.**$$serializer { *; }
-keepclassmembers class com.lrcstudio.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.lrcstudio.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Koin
-keep class org.koin.** { *; }
-dontwarn org.koin.**

# JNA (Java Native Access) - must keep all classes and methods
-keep class com.sun.jna.** { *; }
-keepclassmembers class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**

# Apache FOP: only the Liang hyphenation engine is used, the rendering stack
# it ships with references optional classes that the app never loads.
-keep class org.apache.fop.hyphenation.** { *; }
-dontwarn org.apache.fop.**
-dontwarn org.apache.xmlgraphics.**
-dontwarn java.awt.**

# Compose
-dontwarn androidx.compose.**

# Rhino runs YouTube's player script. Its Java-bean bridge needs java.beans,
# which Android does not have and the player script never touches.
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn java.beans.**

# NewPipeExtractor loads its time-ago patterns reflectively.
-keep class org.schabi.newpipe.extractor.timeago.patterns.** { *; }
-dontwarn org.schabi.newpipe.extractor.**

# jlargearrays (JTransforms) probes NIO's cleaner for direct buffers; the FFT
# never takes that path on Android, and sun.misc.Cleaner does not exist there.
-dontwarn sun.misc.**
-dontwarn pl.edu.icm.jlargearrays.**

# ONNX Runtime's JNI layer resolves OnnxTensor, TensorInfo and the other Java
# classes by name and caches their method ids. Renamed by R8 they come back
# null and the JNI aborts the process, which is why auto-sync only crashed in
# release builds (debug is not minified).
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
