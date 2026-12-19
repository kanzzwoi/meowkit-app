# Meowkit (Android)

Aplikasi Android Meowkit v0.2.1 — Kotlin + Jetpack Compose, package `id.meowku.meowkit`.

Unduh APK: lihat halaman **Releases** repo ini (`meowkit-v0.2.1.apk`), lalu install di HP.
Kalau Android minta izin "install dari sumber tidak dikenal", izinkan untuk browser/file manager yang kamu pakai membuka APK-nya.

## Isi aplikasi

- **Tab Beranda** — WebView ke https://meowkit.zone.id (JavaScript + DOM storage aktif,
  user-agent ditambah penanda `MeowkitApp/0.2.1` supaya web bisa mendeteksi aplikasi).
  Unduhan dari web (downloader, HD Video, dll) disimpan ke folder **Download** HP,
  termasuk unduhan blob. Upload file dari galeri didukung (file chooser WebView).
  Tombol back mundur di WebView dulu, baru keluar aplikasi.
- **Tab Template** — katalog template viral native dari API
  `https://templateviral.web.id/api/templates` (tidak ditanam di APK):
  grid cover 2 kolom, badge aplikasi/durasi/jumlah foto, infinite scroll,
  filter Semua/CapCut/Alight Motion, pencarian judul.
  Ketuk template untuk halaman detail dengan preview video (ExoPlayer/media3)
  dan tombol **Pakai Template**: pilih foto dari galeri sejumlah slot, lalu
  **Export Video** jadi MP4 langsung di HP.

## Export template (v0.2.0)

Data template dibaca dari `GET https://templateviral.web.id/api/t/{id}/job`
saat layar "Pakai Template" dibuka. Sebelum export, aplikasi menampilkan
mode render yang dipakai dan daftar yang belum didukung — tidak ada yang
diam-diam hilang.

- **Template Alight Motion — mode layer template.** Subset scene dirender
  native: layer media/warna/gradien dengan timing start/stop, urutan
  (z + urutan array), opacity, blending umum (normal/screen/multiply/
  overlay/linear-dodge), bentuk rect/roundrect/circle, dan transform
  per frame dari matriks `acLayerToScreen` + `tracks.bin.gz` yang memang
  disediakan server. Foto user di-crop cover ke aspek slot aslinya
  (atau di-stretch bila template memang begitu).
- **Template CapCut — mode sederhana.** Mesin render CapCut proprietary,
  jadi foto tampil full-frame cover-crop mengikuti `start_us` tiap slot
  (slot terakhir sampai durasi template), transisi crossfade pendek,
  zoom pelan (Ken Burns). Mode ini juga jadi fallback bila data layer
  Alight Motion gagal diunduh.
- **Video:** MediaCodec hardware encoder AVC, 30 fps, resolusi template
  dibatasi maks setara 720×1280. Frame digambar Canvas 2D lalu diunggah
  ke input surface encoder via OpenGL dengan presentation time persis.
- **Musik:** musik template diunduh (Alight Motion `am/media/audio.*`,
  CapCut material audio pertama) lalu di-mux ke MP4 dan dipotong ke
  durasi template. AAC disalin apa adanya; format lain (mis. MP3)
  di-transcode ke AAC di HP. Kalau musik gagal diambil/digabungkan,
  video tetap jadi tanpa suara dan aplikasi memberi tahu.
- **Hasil:** tersimpan ke galeri folder **Movies/Meowkit** (MediaStore),
  ada progress export, tombol batal, dan tombol Buka/Bagikan setelah jadi.

## Batas v0.2 (jujur)

- **Efek shader template belum dirender** (motion blur, wave warp, tile,
  gaussian blur, wipe, luma key, pixelate, dll). Daftar efek yang belum
  didukung per template ditampilkan di aplikasi sebelum export; hasil
  mengikuti gerakan/timing layer tapi tanpa efek itu, jadi bisa beda
  dari preview terutama di bagian transisi/efek.
- Layer teks, grup/overlay bersarang (embed), video bawaan template,
  penggandaan layer (copies), bentuk khusus (sdf/poly), dan track musik
  tambahan juga belum dirender — semuanya didaftar di aplikasi.
- Filter dan pencarian template bekerja client-side atas halaman katalog yang
  sudah dimuat (aplikasi otomatis mengambil halaman berikutnya bila hasil sedikit).
- Sejak v0.2.1 APK ditandatangani **release key** resmi. Pengguna v0.2.0
  (debug key) harus **uninstall dulu** sebelum install v0.2.1 karena kunci
  tanda tangannya berubah dan Android menolak menimpa aplikasi beda key.
  Update berikutnya bisa langsung timpa selama key-nya sama.

## Arsitektur

```
app/src/main/java/id/meowku/meowkit/
├── MainActivity.kt          # navigasi bawah 2 tab (Beranda / Template)
├── data/TemplateApi.kt      # klien API katalog templateviral
├── render/
│   ├── TemplateRenderer.kt  # antarmuka renderer + NativeRenderer
│   ├── TemplateJob.kt       # baca job template -> rencana render (mode + batas)
│   ├── RenderPlan.kt        # logika murni: matriks, timing slot, ukuran output
│   ├── VideoExporter.kt     # gambar frame, encode AVC, mux musik, simpan galeri
│   └── GlQuad.kt            # Bitmap -> input surface MediaCodec via OpenGL
└── ui/
    ├── WebScreen.kt         # WebView meowkit.zone.id + unduhan + file chooser
    ├── TemplateScreen.kt    # grid katalog + filter + pencarian
    ├── DetailScreen.kt      # preview video ExoPlayer + info template
    ├── UseTemplateScreen.kt # pilih foto, info mode render, export + progress
    └── Neo.kt               # gaya neo-brutalism ringan (kuning/hitam/putih)
```

- WebView untuk toolbox yang sudah ada di web; katalog + render template native.
- Versi: AGP 8.5.2, Kotlin 2.0.20, Compose BOM 2024.09.00, media3 1.4.1,
  compileSdk/targetSdk 34, minSdk 24, JDK 17, Gradle 8.7 (wrapper termasuk di repo).
- Unit test logika renderer di `app/src/test/.../RenderPlanTest.kt`,
  dijalankan CI sebelum build APK.

## Cara build

Tidak perlu Android Studio: setiap push ke branch `main` menjalankan workflow
`.github/workflows/build-apk.yml` di GitHub Actions (JDK 17, unit test,
`./gradlew assembleRelease`), mengunggah artifact, dan membuat/memperbarui
GitHub Release `v0.2.1` berisi `meowkit-v0.2.1.apk`.

Build lokal (kalau punya JDK 17 + Android SDK):

```bash
./gradlew assembleRelease
# hasil: app/build/outputs/apk/release/app-release.apk
```

## Signing release

APK rilis ditandatangani release key yang keystore dan password-nya hanya
tersimpan sebagai GitHub Actions secrets repo ini (`KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`). Workflow men-decode
keystore ke file sementara di runner saat build; tidak ada key atau password
di repo. Build lokal tanpa secrets otomatis memakai debug key.

**Jangan hapus secrets itu.** Kalau keystore/password hilang, aplikasi tidak
bisa lagi di-update dengan identitas tanda tangan yang sama dan pengguna
harus uninstall-install ulang untuk key baru.
