# Keep youtubedl-android's Python runtime assets and reflection entry points.
-keep class com.yausername.** { *; }
-dontwarn com.yausername.**

# Keep Apache Commons Compress & IO (ZipExtraField subclasses are loaded reflectively by ZipFile/ExtraFieldUtils
# when youtubedl-android's ZipUtils.unzip extracts libpython.zip.so on first yt-dlp run).
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**
-keep class org.apache.commons.io.** { *; }
-dontwarn org.apache.commons.io.**

# Keep Jackson annotations and databind classes used by youtubedl-android mappers.
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**

# Keep Room entities/DAOs.
-keep class com.videodownloader.app.data.local.** { *; }

# NewPipe Extractor uses Mozilla Rhino JS engine for some extractors.
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**

# NewPipe Extractor internals.
-keep class org.schabi.newpipe.extractor.** { *; }
-dontwarn org.schabi.newpipe.extractor.**

# Optional desktop JVM references used inside Rhino / NewPipeExtractor.
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**

# Ensure Kotlin Serialization serializers survive R8 minification.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class kotlinx.serialization.json.** { *; }
-keep,includedescriptorclasses class com.videodownloader.app.**$$serializer { *; }
-keepclassmembers class com.videodownloader.app.** {
    *** Companion;
}
