-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn javax.mail.**
-dontwarn javax.activation.**

# Keep CatVod / TVBox spider host APIs and common third-party classes used by DexClassLoader JARs.
-keep class com.github.catvod.** { *; }
-keep interface com.github.catvod.** { *; }
-keep class com.google.gson.** { *; }
-keep class org.jsoup.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class org.json.** { *; }
-dontwarn com.github.catvod.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.jsoup.**

