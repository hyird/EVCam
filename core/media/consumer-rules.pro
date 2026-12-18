# JNI symbols and segment transaction callbacks are looked up by name.
-keepclasseswithmembernames class io.github.hyird.evcam.media.jni.** { native <methods>; }
-keep class io.github.hyird.evcam.domain.storage.PlaybackListEntry { <init>(...); }
-keep class io.github.hyird.evcam.media.recording.RecordingWatermark {
    public static android.graphics.Bitmap bakeAtlas(int,int,float[]);
}
-keep class io.github.hyird.evcam.domain.storage.PlaybackIdentity { <init>(...); }
-keepclassmembers class io.github.hyird.evcam.media.playback.SegmentListener {
    public long bindNativeSession();
    public void onNativeSegmentResult(long,long,long,int,int,java.lang.String,byte[],io.github.hyird.evcam.domain.storage.PlaybackIdentity);
}
