// Cronet, Chrome's network stack: video bytes over QUIC (no Play Services).
// Not in the F-Droid edition (-Pfdroid=true), whose recipe removes this file: Cronet comes prebuilt from Google.
dependencies {
    // (without its Play Services part: not free software, and never used, as Chrome's stack comes with the app)
    "implementation"("androidx.media3:media3-datasource-cronet:1.11.1") { exclude(group = "com.google.android.gms") }
    "implementation"("org.chromium.net:cronet-embedded:143.7445.0")
}
