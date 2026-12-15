# JNI symbols and the segment-finalized callback are looked up by name.
-keepclasseswithmembernames class io.github.hyird.evcam.media.jni.** { native <methods>; }
-keep class io.github.hyird.evcam.domain.storage.PlaybackListEntry { <init>(...); }
-keep class io.github.hyird.evcam.media.recording.RecordingWatermark {
    public static android.graphics.Bitmap bakeAtlas(int,int,float[]);
}
-keepclassmembers class io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer$SegmentListener {
    public void onNativeSegmentFinalized(java.lang.String,byte[]);
}
