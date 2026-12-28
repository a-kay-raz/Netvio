# Proguard / R8 rules for :app & :core modules
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod, SourceFile, LineNumberTable

# Native P2P / QuickJS engines
-keep class com.nuvio.engine.** { *; }
-keep class com.quickjs.** { *; }
-keep class app.cash.quickjs.** { *; }

# MPV (libmpv AAR): JNI names look Java names up verbatim.
-keep class dev.jdtech.mpv.** { *; }
-dontwarn dev.jdtech.mpv.**

# NextLib (Exo FFmpeg decoders): JNI names look Java names
# up verbatim, same as MPV above.
-keep class io.github.anilbeesetti.** { *; }
-dontwarn io.github.anilbeesetti.**

# AndroidX kept whole (same as StremBox): plugin/runtime
# class lookup by name must keep resolving under R8.
-keep class androidx.** { *; }
-keep interface androidx.** { *; }
-dontwarn androidx.**

# Kotlinx Serialization (@Serializable models across app & core)
-keepattributes RuntimeVisibleAnnotations, AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.netvio.** { *; }
-keep class com.netvio.**$Companion { *; }
-keep class com.netvio.**$$serializer { *; }

# Keep Room Entities & DAOs
-keep @androidx.room.Entity class com.netvio.** { *; }
-keep @androidx.room.Dao interface com.netvio.** { *; }

# Keep Google Credentials / Play Services Identity flows cleanly under R8 minification
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
-keep class com.google.android.gms.auth.api.** { *; }
-keep class com.google.android.gms.common.** { *; }
-keep class com.google.android.gms.tasks.** { *; }

# Keep official open-core vault bridge loaded via reflection
-keep class com.netvio.official.** { *; }

# Keep crash reporting & feedback telemetry DTOs intact under R8 minification
-keep class com.netvio.core.telemetry.** { *; }

# Suppress benign OkHttp / Conscrypt /BouncyCastle / JSR-305 warnings
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
