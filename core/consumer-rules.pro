# Consumer proguard rules for :core module
-keep class kotlin.coroutines.jvm.internal.SpillingKt { *; }
-keep class com.netvio.core.sync.supabase.** { *; }
-keepclassmembers class com.netvio.core.sync.supabase.** { *; }
-keep class com.netvio.core.gifts.** { *; }
-keepclassmembers class com.netvio.core.gifts.** { *; }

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
# AndroidX plugin-visible packages are kept in app rules;
# app-only packages shrink for APK size.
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
# Plugin settings toggle path host classes: keep whole.
-keep class androidx.preference.** { *; }
-keep class androidx.cardview.** { *; }
-keep class androidx.constraintlayout.** { *; }
-keep class androidx.webkit.** { *; }
-keep class androidx.browser.** { *; }
-keep class androidx.datastore.** { *; }
-keep class androidx.compose.material.** { *; }
-keep class androidx.compose.material.ripple.** { *; }
-keep interface androidx.preference.** { *; }
-keep interface androidx.webkit.** { *; }
-keep interface androidx.browser.** { *; }
-keep interface androidx.datastore.** { *; }
-keep interface androidx.compose.material.** { *; }
# All AndroidX whole (see app rules): enumerated keeps
# obfuscated plugin-visible packages and crashed settings.
-keep class androidx.** { *; }
-keep interface androidx.** { *; }
-keep class coil3.** { *; }
-keep interface coil3.** { *; }
