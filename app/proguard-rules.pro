# Preserve kotlinx.serialization companion serializers for room export & replay models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.roomsense.**$$serializer { *; }
-keepclassmembers class com.roomsense.** {
    *** Companion;
}

# Preserve native JNI entry points for optional Oboe full-duplex acoustic backend
-keep class com.roomsense.sensor.acoustic.OboeAudioEngineBridge {
    native <methods>;
}
