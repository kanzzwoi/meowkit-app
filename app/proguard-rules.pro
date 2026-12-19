# Meowkit release: R8 minify + shrinkResources aktif sejak v0.2.2.
# Library AndroidX/Compose/Media3/Coil membawa consumer rules masing-masing.

# Jembatan unduhan blob dipanggil dari JavaScript WebView lewat nama metode,
# jadi nama metode @JavascriptInterface tidak boleh diobfuscate.
-keepclassmembers class id.meowku.meowkit.ui.BlobDownloadBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Atribut yang dibutuhkan refleksi ringan library (generics/annotations).
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
