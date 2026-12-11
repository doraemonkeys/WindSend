# Keep kotlinx.serialization generated serializers for protocol and diagnostics models.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.doraemon.windsend.**$$serializer { *; }
-keepclassmembers class com.doraemon.windsend.** {
    *** Companion;
}
-keepclasseswithmembers class com.doraemon.windsend.** {
    kotlinx.serialization.KSerializer serializer(...);
}
