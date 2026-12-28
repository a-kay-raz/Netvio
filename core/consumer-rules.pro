# Consumer proguard rules for :core module
-keep class kotlin.coroutines.jvm.internal.SpillingKt { *; }
-keep class com.dokar.quickjs.** { *; }
-keep class com.netvio.core.sync.supabase.** { *; }
-keepclassmembers class com.netvio.core.sync.supabase.** { *; }
-keep class com.netvio.core.gifts.** { *; }
-keepclassmembers class com.netvio.core.gifts.** { *; }
