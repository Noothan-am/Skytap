# Keep kotlinx.serialization serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.skytap.**$$serializer { *; }
-keepclassmembers class com.skytap.** {
    *** Companion;
}
-keepclasseswithmembers class com.skytap.** {
    kotlinx.serialization.KSerializer serializer(...);
}
