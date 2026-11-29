# Scan Resi

Aplikasi Android: scan label resi J&T lewat kamera, otomatis mengisi dua textbox:

- **Kode Resi** (contoh `JY2330546429, ...`): dibaca dari barcode yang ada di dalam **kotak scanner**.
  Begitu terbaca terdengar bunyi "bip", HP bergetar, dan resi langsung masuk textbox.
  Selain `JY...`, barcode ekspedisi lain (SPX, JNE, dll) dengan minimal 8 digit juga diterima.
- **Kode K** (contoh `K158800, K158729, ...`): dibaca dengan OCR dari teks pada label,
  masuk textbox otomatis setelah terbaca 2 kali berturut-turut.

Textbox atas (**Kode K**) berisi daftar K. Textbox bawah (**Kode K dan Resi**) berisi satu baris per paket:

    K158850 : SPXID06490750595B
    K158851 : SPXID06667170560B

Baris baru dibuat setelah K dan resi dari label yang sama sama-sama terbaca (selisih maksimal 4 detik).
Kedua textbox bisa diedit manual.

## Cara pakai
1. Buka aplikasi, izinkan kamera.
2. Arahkan kamera ke label, posisikan **barcode resi di dalam kotak hijau** (SCAN BARCODE RESI).
   Kode K merah di label cukup terlihat di layar, tidak perlu di dalam kotak.
3. Ikon petir di pojok kamera = lampu. Tombol 1x / 2x / 3x = zoom (membantu barcode kecil).
   Ketuk layar kamera untuk fokus ulang.
4. Teks di bawah kamera menampilkan apa yang sedang terbaca: resi, K, semua isi barcode yang
   terlihat, dan resolusi gambar. Ikon salin menyalin isi textbox, ikon tempat sampah menghapus semua.

## Fitur lain
- **Simpan otomatis:** isi kedua textbox tersimpan terus dan dipulihkan saat aplikasi dibuka lagi
  (tombol tempat sampah menghapusnya).
- **Peringatan duplikat:** kalau paket yang sudah ada discan ulang, status berwarna merah, terdengar
  bunyi lain, dan HP bergetar dua kali.
- **Update otomatis:** lewat GitHub Releases. Lihat `SETUP_UPDATE.md`.

## Build APK
**Android Studio:** File > Open folder ini, tunggu sync, lalu Build > Build APK(s).
Hasil: `app/build/outputs/apk/debug/app-debug.apk`.

**Tanpa Android Studio:** upload folder ini ke repo GitHub, buka tab Actions > "Build APK" > Run workflow,
lalu unduh artifact `ScanResi-debug-apk`.

## Menyesuaikan
Di `MainActivity.kt` bagian `companion object`:
- `OUTPUT_FORMAT` = bentuk tiap baris di textbox bawah (default `{K} : {RESI}`)
- `PAIR_WINDOW_MS` = batas waktu K dan resi dianggap satu paket
- `RESI_REGEX` / `RESI_OCR_REGEX` = format nomor resi
- `K_REGEX` / `K_DIGITS` = format kode K: K + 0-2 huruf + 5 atau 6 digit (K158850, KE452248, KE45249)
- `K_VOTES` / `WEAK_VOTES` = berapa kali OCR harus membaca nilai yang sama sebelum dimasukkan
- `CROP_INFLATE` = toleransi area baca barcode di luar garis kotak

Ukuran kotak ada di `ScanBoxView.kt` (fungsi `onSizeChanged`).
