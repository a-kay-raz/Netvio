# Proguard / R8 rules for :app & :core modules
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod, SourceFile, LineNumberTable

# Native P2P engine
-keep class com.nuvio.engine.** { *; }

# MPV (libmpv AAR): JNI names look Java names up verbatim.
-keep class dev.jdtech.mpv.** { *; }
-dontwarn dev.jdtech.mpv.**

# NextLib (Exo FFmpeg decoders): JNI names look Java names
# up verbatim, same as MPV above.
-keep class io.github.anilbeesetti.** { *; }
-dontwarn io.github.anilbeesetti.**

# AndroidX: plugin dex looks host classes up by name, and the
# exact surface a plugin settings screen touches is unknowable
# ahead of time (icons, navigation, room, media3, palette,
# concurrent, tracing...). An enumerated keep list obfuscated
# everything not named -- e.g. androidx.compose.material.icons.**
# (only material.* + ripple were kept) -- so plugin settings
# crashed with NoClassDefFoundError, async in composition where
# no try/catch around openSettings can see it. Keep all of
# AndroidX whole, exactly like the StremBox host. APK size
# tradeoff accepted: a settings crash is worse.
-keep class androidx.** { *; }
-keep interface androidx.** { *; }
# Explicit: plugin Compose settings call Material3 $default
# synthetics by exact signature (darkColorScheme-_VG5OTI$default);
# never strip or rename them.
-keep class androidx.compose.material3.** { *; }
-keepclassmembers class androidx.compose.material3.** {
    *** *$default(...);
}
# Coil3: plugin Compose settings may build AsyncImage against
# the host Coil; obfuscating it breaks that resolution.
-keep class coil3.** { *; }
-keep interface coil3.** { *; }
-keep class com.google.common.** { *; }
-dontwarn androidx.**
-dontwarn androidx.compose.ui.tooling.**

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

# CS3: plugin dex looks host classes up by name at runtime.
# R8 obfuscating/stripping any plugin-visible library breaks
# install/load with NoClassDefFoundError, so every shared lib
# the runtime AAR and plugins reference is kept whole.
-keep class com.lagradost.** { *; }
-dontwarn com.lagradost.**
-dontwarn org.mozilla.**
-dontwarn com.github.Blatzar.**
-dontwarn com.google.re2j.**
-keep class kotlin.** { *; }
-keep interface kotlin.** { *; }
-dontwarn kotlin.**
-keep class kotlinx.** { *; }
-keep interface kotlinx.** { *; }
-dontwarn kotlinx.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { *; }
-keep interface okio.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.google.gson.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class io.ktor.** { *; }
-keep interface io.ktor.** { *; }
-keep class dev.whyoleg.** { *; }
-keep interface dev.whyoleg.** { *; }
-keep class com.fleeksoft.** { *; }
-keep class org.schabi.newpipe.** { *; }
-keep class retrofit2.** { *; }
-keep interface retrofit2.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class me.xdrop.** { *; }
-keep class com.uwetrottmann.** { *; }
-keep class org.conscrypt.** { *; }
# Plugin UI classes extend Material widgets and look them up
# by name; keeping only part of Material shrank the switches,
# buttons, text fields and dialogs plugin settings build with.
-keep class com.google.android.material.** { *; }
-keep interface com.google.android.material.** { *; }
-dontwarn com.google.android.material.**
-keep class org.jetbrains.annotations.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.jsoup.**
-dontwarn com.google.gson.**
-dontwarn com.fasterxml.jackson.**
-dontwarn io.ktor.**
-dontwarn dev.whyoleg.**
-dontwarn com.fleeksoft.**
-dontwarn org.schabi.newpipe.**
-dontwarn retrofit2.**
-dontwarn me.xdrop.**
-dontwarn com.uwetrottmann.**
-dontwarn org.conscrypt.**
-dontwarn androidx.**

-dontwarn coil3.**
