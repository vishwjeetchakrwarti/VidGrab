# Keep youtubedl-android's Python runtime assets and reflection entry points.
-keep class com.yausername.** { *; }
-dontwarn com.yausername.**

# Keep Room entities/DAOs.
-keep class com.videodownloader.app.data.local.** { *; }

# NewPipe Extractor uses Mozilla Rhino JS engine for some extractors.
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**

# NewPipe Extractor internals.
-keep class org.schabi.newpipe.extractor.** { *; }
-dontwarn org.schabi.newpipe.extractor.**
