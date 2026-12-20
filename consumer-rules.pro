# torrent-engine: rules applied to the app that uses this library.

# gomobile: the Go side calls back into these classes by name through JNI
-keep class go.** { *; }
-keep class io.github.shikaban33.torrentengine.gobind.** { *; }
-dontwarn go.**
