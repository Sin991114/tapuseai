# Keep kotlinx.serialization classes
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.tapuseai.protocol.**$$serializer { *; }
-keepclassmembers class com.tapuseai.protocol.** {
    *** Companion;
}
-keep,includedescriptorclasses class com.tapuseai.data.**$$serializer { *; }
-keepclassmembers class com.tapuseai.data.** {
    *** Companion;
}
-keep,includedescriptorclasses class com.tapuseai.brain.**$$serializer { *; }
-keepclassmembers class com.tapuseai.brain.** {
    *** Companion;
}
-keep,includedescriptorclasses class com.tapuseai.notification.**$$serializer { *; }
-keepclassmembers class com.tapuseai.notification.** {
    *** Companion;
}
