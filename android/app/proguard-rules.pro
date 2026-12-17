# No project-specific rules yet.
-keep class dev.migi.app.NativeQuicClient { *; }
-keep class dev.migi.app.NativeCallbacks { *; }
-keep class dev.migi.app.NativeReleaseDownload {
    boolean isCancelled();
    boolean onTransfer(long);
}
-keep class dev.migi.app.SpeechTransfer {
    boolean receive(byte[]);
    boolean isCancelled();
}
