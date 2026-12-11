# Keep kotlinx.serialization generated serializers and custom KSerializer objects under R8 full mode.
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
# Custom wire enum serializers referenced via @Serializable(with = ...Serializer::class)
-keep class * extends com.doraemon.windsend.protocol.WireEnumSerializer { *; }
-keepclassmembers enum com.doraemon.windsend.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
