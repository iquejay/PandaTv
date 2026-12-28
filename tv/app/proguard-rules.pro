-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.jspecify.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}

# Android 5.1 ART crashes in the optimized queue's removeFirstOrNull on startup.
-keep class kotlinx.coroutines.internal.LockFreeTaskQueueCore { *; }

# PlayerScreen reads Media3's video decoder counters reflectively for speed/drop-frame QA.
-keepclassmembers class androidx.media3.exoplayer.mediacodec.MediaCodecRenderer {
    androidx.media3.exoplayer.DecoderCounters decoderCounters;
}

# Preserve CatVod/TVBox Spider host ABI and runtime libraries invoked by dynamic DEX jars.
-keep class com.github.catvod.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.google.gson.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.google.zxing.** { *; }
-keep class org.slf4j.** { *; }

# Gson transfers these models between the TV and its plugin service.
-keepattributes Signature
-keep class app.panda.tv.tvbox.TvBoxPluginReply { *; }
-keep class app.panda.tv.tvbox.TvBoxConfig { *; }
-keep class app.panda.tv.tvbox.TvBoxSite { *; }
-keep class app.panda.tv.tvbox.TvBoxParse { *; }
-keep class app.panda.tv.tvbox.TvBoxHostHeader { *; }
-keep class app.panda.tv.tvbox.TvBoxLiveSpec { *; }
-keep class app.panda.tv.tvbox.TvBoxLiveSeed { *; }
-keep class app.panda.tv.tvbox.TvBoxHomeResult { *; }
-keep class app.panda.tv.tvbox.TvBoxCategory { *; }
-keep class app.panda.tv.tvbox.TvBoxVod { *; }
-keep class app.panda.tv.tvbox.TvBoxPlayResult { *; }
-keepclassmembers class app.panda.tv.tvbox.TvBoxSniffer$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class app.panda.tv.tvbox.TvBoxJsRuntime$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.jsoup.**
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**


# 短剧技术预览线路：node-bridge 反射调用 + openhongguo gomobile 绑定类。
-keep class org.fellow99.nodebridge.** { *; }
-keep class dev.openhongguo.** { *; }
-dontwarn org.fellow99.nodebridge.**
-dontwarn dev.openhongguo.**
