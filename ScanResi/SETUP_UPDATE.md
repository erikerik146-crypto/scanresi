# Setup update otomatis lewat GitHub Releases

Aplikasi mengecek rilis terbaru di GitHub tiap dibuka. Kalau ada versi lebih baru, muncul
dialog "Update tersedia", APK diunduh, lalu Android meminta Anda menekan **Pasang**.
Tombol panah-bawah di baris status = cek update manual.

## Sekali saja

**1. Buat keystore (kunci tanda tangan).** Jalankan di komputer yang punya Java:

    keytool -genkeypair -v -keystore scanresi.jks -alias scanresi -keyalg RSA -keysize 2048 -validity 10000

Catat password-nya. **Simpan file `scanresi.jks` di tempat aman (cadangkan).**
Kalau file ini hilang, HP yang sudah terpasang tidak bisa di-update lagi, harus uninstall dulu.
Jangan masukkan file ini ke repo.

**2. Ubah keystore jadi teks (base64):**

- Linux / Mac: `base64 -w0 scanresi.jks`
- Windows PowerShell: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("scanresi.jks"))`

**3. Buat repo GitHub (harus PUBLIK)** lalu upload isi folder project ini.

**4. Isi secrets:** repo > Settings > Secrets and variables > Actions > New repository secret.

| Nama secret | Isi |
|---|---|
| `KEYSTORE_BASE64` | hasil langkah 2 |
| `KEYSTORE_PASSWORD` | password keystore |
| `KEY_ALIAS` | `scanresi` |
| `KEY_PASSWORD` | password key (sama dengan password keystore bila tidak dibedakan) |

**5. Isi alamat repo di aplikasi:** buka `app/src/main/java/com/scanresi/app/UpdateManager.kt`,
ganti `const val REPO = "OWNER/REPO"` menjadi `"akunanda/namarepo"`, lalu commit.

## Tiap kali merilis versi baru

1. Di `app/build.gradle.kts` naikkan `versionCode` (mis. 9 jadi 10) dan `versionName` (mis. "1.8" jadi "1.9").
2. Commit, lalu buat tag yang sama dengan versionName diawali `v`:

       git tag v1.9
       git push origin v1.9

   (atau lewat GitHub: Releases > Draft a new release > buat tag `v1.9` > Publish)
3. Tab Actions membangun APK bertanda tangan dan melampirkannya di halaman Releases sebagai `ScanResi.apk`.
   Workflow berhenti dengan pesan jelas kalau tag tidak sama dengan versionName.
4. HP yang punya aplikasi ini akan menawarkan update saat aplikasi dibuka berikutnya.

## Catatan
- **Pemasangan pertama dengan kunci baru:** versi 1.7 ke bawah memakai kunci debug yang berbeda.
  Uninstall versi lama sekali, lalu pasang v1.8 hasil GitHub. Setelah itu update jalan mulus.
  Data scan di versi lama ikut hilang saat uninstall, jadi salin dulu kalau perlu.
- Pengguna harus mengizinkan "Pasang aplikasi dari sumber ini" untuk Scan Resi satu kali
  (aplikasi akan membuka pengaturannya sendiri).
- Repo privat tidak didukung karena unduhan butuh login.
