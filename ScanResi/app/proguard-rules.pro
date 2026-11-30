# Aturan ProGuard / R8 untuk ScanResi (ML Kit, CameraX, ZXing)

# Pertahankan kelas aplikasi utama & custom view dari XML layout
-keep class com.scanresi.app.** { *; }

# ML Kit Vision (Barcode & Text Recognition JNI bridges)
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text_common.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# CameraX & Camera2 interop
-keep class androidx.camera.** { *; }
-keepclassmembers class * implements androidx.camera.core.impl.ConfigProvider {
    public <init>();
}

# ZXing Barcode Reader
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# Abaikan referensi anotasi compile-only dari library pihak ketiga saat R8 berjalan
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.**
-dontwarn com.google.j2objc.**
-dontwarn org.codehaus.mojo.**
-dontwarn kotlin.jvm.**
-dontwarn kotlinx.coroutines.**
