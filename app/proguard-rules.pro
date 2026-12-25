-keep class com.eazaz.ezplayer.** { *; }
# Called from native code and by name
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class androidx.media3.decoder.DecoderInputBuffer { *; }
-keep class androidx.media3.decoder.SimpleDecoderOutputBuffer { *; }
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.j2objc.annotations.**
-dontwarn org.checkerframework.**
-dontwarn javax.annotation.**
