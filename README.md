# Meowkit (Android)

Aplikasi Android Meowkit v0.1.0 — Kotlin + Jetpack Compose, package `id.meowku.meowkit`.

Unduh APK: lihat halaman **Releases** repo ini (`meowkit-v0.1.0.apk`), lalu install di HP.
Kalau Android minta izin "install dari sumber tidak dikenal", izinkan untuk browser/file manager yang kamu pakai membuka APK-nya.

## Isi aplikasi

- **Tab Beranda** — WebView ke https://meowkit.zone.id (JavaScript + DOM storage aktif,
  user-agent ditambah penanda `MeowkitApp/0.1.0` supaya web bisa mendeteksi aplikasi).
  Unduhan dari web (downloader, HD Video, dll) disimpan ke folder **Download** HP,
  termasuk unduhan blob. Upload file dari galeri didukung (file chooser WebView).
  Tombol back mundur di WebView dulu, baru keluar aplikasi.
- **Tab Template** — katalog template viral native dari API
  `https://templateviral.web.id/api/templates` (tidak ditanam di APK):
  grid cover 2 kolom, badge aplikasi/durasi/jumlah foto, infinite scroll,
  filter Semua/CapCut/Alight Motion, pencarian judul.
  Ketuk template untuk halaman detail dengan preview video (ExoPlayer/media3)
  dan tombol **Pakai Template**: pilih foto dari galeri sejumlah slot template
  dan lihat pratinjau urutannya.

## Batas v1 (jujur)

- **Export/render template di HP belum tersedia di v0.1.0.** Riset format template
  (scene CapCut/Alight Motion) masih berjalan terpisah. Layar "Pakai Template"
  sudah bisa memilih dan mengurutkan foto, dan menjelaskan status export apa adanya.
  Struktur kode renderer disiapkan di package `render/` supaya tinggal diisi.
- Filter dan pencarian template bekerja client-side atas halaman katalog yang
  sudah dimuat (aplikasi otomatis mengambil halaman berikutnya bila hasil sedikit).
- APK ditandatangani **debug key** (bukan keystore rilis), supaya bisa langsung
  diinstall dari GitHub Release. Konsekuensinya: update versi berikutnya harus
  ditandatangani key yang sama, atau uninstall dulu sebelum install versi baru
  bila key-nya diganti.

## Arsitektur

```
app/src/main/java/id/meowku/meowkit/
├── MainActivity.kt          # navigasi bawah 2 tab (Beranda / Template)
├── data/TemplateApi.kt      # klien API katalog templateviral
├── render/TemplateRenderer.kt  # modul renderer (belum tersedia di v1)
└── ui/
    ├── WebScreen.kt         # WebView meowkit.zone.id + unduhan + file chooser
    ├── TemplateScreen.kt    # grid katalog + filter + pencarian
    ├── DetailScreen.kt      # preview video ExoPlayer + info template
    ├── UseTemplateScreen.kt # pilih foto sejumlah slot + status export
    └── Neo.kt               # gaya neo-brutalism ringan (kuning/hitam/putih)
```

- WebView untuk toolbox yang sudah ada di web; katalog template native dari API;
  render template direncanakan jalan di HP (package `render/`).
- Versi: AGP 8.5.2, Kotlin 2.0.20, Compose BOM 2024.09.00, media3 1.4.1,
  compileSdk/targetSdk 34, minSdk 24, JDK 17, Gradle 8.7 (wrapper termasuk di repo).

## Cara build

Tidak perlu Android Studio: setiap push ke branch `main` menjalankan workflow
`.github/workflows/build-apk.yml` di GitHub Actions (JDK 17, `./gradlew assembleRelease`),
mengunggah artifact, dan membuat/memperbarui GitHub Release `v0.1.0` berisi
`meowkit-v0.1.0.apk`.

Build lokal (kalau punya JDK 17 + Android SDK):

```bash
./gradlew assembleRelease
# hasil: app/build/outputs/apk/release/app-release.apk
```
