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

# AndroidX: plugin-visible packages kept whole (CS3 plugin
# dex looks host classes up by name); app-only packages
# (media3, navigation, room, datastore, palette, material
# icons) shrink/obfuscate normally for APK size.
-keep class androidx.core.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.fragment.** { *; }
-keep class androidx.appcompat.** { *; }
-keep class androidx.savedstate.** { *; }
-keep class androidx.collection.** { *; }
-keep class androidx.annotation.** { *; }
-keep class androidx.arch.core.** { *; }
-keep class androidx.compose.runtime.** { *; }
-keep class androidx.compose.ui.** { *; }
-keep class androidx.compose.foundation.** { *; }
-keep class androidx.compose.animation.** { *; }
-keep class androidx.compose.material3.** { *; }
-keep class androidx.recyclerview.** { *; }
-keep class androidx.viewpager2.** { *; }
-keep class androidx.coordinatorlayout.** { *; }
-keep class androidx.customview.** { *; }
-keep class androidx.drawerlayout.** { *; }
-keep class androidx.slidingpanelayout.** { *; }
-keep class androidx.emoji2.** { *; }
-keep class androidx.vectordrawable.** { *; }
-keep class androidx.transition.** { *; }
-keep class androidx.cursoradapter.** { *; }
-keep class androidx.loader.** { *; }
# Plugin-visible AndroidX the settings dialog toggle path
# touches (preference write, webview, custom tabs, layouts,
# datastore): obfuscating/stripping these crashes on toggle.
-keep class androidx.preference.** { *; }
-keep class androidx.cardview.** { *; }
-keep class androidx.constraintlayout.** { *; }
-keep class androidx.webkit.** { *; }
-keep class androidx.browser.** { *; }
-keep class androidx.datastore.** { *; }
-keep class androidx.percentlayout.** { *; }
-keep class androidx.print.** { *; }
-keep class androidx.compose.material.* { *; }
-keep class androidx.compose.material.ripple.** { *; }
-keep interface androidx.preference.** { *; }
-keep interface androidx.webkit.** { *; }
-keep interface androidx.browser.** { *; }
-keep interface androidx.datastore.** { *; }
-keep interface androidx.compose.material.* { *; }
-keep interface androidx.core.** { *; }
-keep interface androidx.lifecycle.** { *; }
-keep interface androidx.fragment.** { *; }
-keep interface androidx.compose.runtime.** { *; }
-keep interface androidx.compose.ui.** { *; }
-keep interface androidx.compose.foundation.** { *; }
-keep interface androidx.compose.animation.** { *; }
-keep interface androidx.compose.material3.** { *; }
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
