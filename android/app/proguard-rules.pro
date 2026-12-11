# kotlinx.serialization: keep generated serializers of our protocol models.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class com.homycdev.baton.** {
    *** Companion;
}
-keepclasseswithmembers class com.homycdev.baton.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.homycdev.baton.**$$serializer { *; }
