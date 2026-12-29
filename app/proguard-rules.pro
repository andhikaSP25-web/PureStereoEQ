# Keep kotlinx.serialization descriptors for R8 release minification
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.purestereo.eq.**$$serializer { *; }
-keepclassmembers class com.purestereo.eq.** {
    *** Companion;
}
-keepclasseswithmembers class com.purestereo.eq.** {
    kotlinx.serialization.KSerializer serializer(...);
}
