# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.agymobile.model.**$$serializer { *; }
-keepclassmembers class com.agymobile.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.agymobile.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
