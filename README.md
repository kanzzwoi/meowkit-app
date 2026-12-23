# Meowkit (Android)

Aplikasi Android Meowkit v0.6.12 — Kotlin + Jetpack Compose, package `id.meowku.meowkit`.

Unduh APK: lihat halaman **Releases** repo ini (`meowkit-v0.6.12.apk`), lalu install di HP.
Kalau Android minta izin "install dari sumber tidak dikenal", izinkan untuk browser/file manager yang kamu pakai membuka APK-nya.
Pengguna v0.2.1/v0.2.2 bisa langsung install menimpa; pengguna v0.2.0 (debug key) harus uninstall dulu.


## v0.6.12

- **Fitur template jalan lagi setelah templateviral.web.id pindah ke
  protokol v2.** Klien baru `data/TvProtocol.kt`: handshake kunci server +
  cookie guest `__Host-tv-page`, header `x-tv-proto: 2`, HPKE P-256
  (DHKEM) + HKDF-SHA256 + AES-256-GCM, respons JSON gzip. Semua endpoint
  JSON (katalog, detail, job, resolve-link, imports) lewat jalur ini;
  cookie guest disimpan persisten di SharedPreferences.
- **Aset bertanda tangan:** unduhan `/am/...`, `/media/...`, `/font/...`,
  tracks, shader, audio CapCut, font asli, dan teks live membawa
  `?s={assetSig}` dari job template (tanpa itu server balas 403).
- **Unit test baru:** round-trip HPKE seal/open, penolakan AAD salah dan
  kunci penerima salah, serta penyusunan URL aset bertanda tangan.

## v0.6.7

- **Kelas teks diperbaiki untuk semua template:** layer teks/embed
  tidak lagi kena potong demand-rect v0.6.6; data glyph liveText
  diunduh duluan + retry 3x dan kegagalannya tidak ter-cache
  (dulu teks per-huruf bisa hilang total, font jatuh ke bawaan);
  font asli per `font_key` dimuat sebagai fallback (cache disk
  LRU ~100 MB); kelas font yang tidak tersedia dilabeli di Detail
  + baris info editor; mask teks teranimasi `frameFile`
  (48 layer/20 template), stroke teks (84 layer/17 template),
  dan gradient isi teks kini dirender. Audit 509 template:
  96 template AM berteks, 1.183 layer teks, 91 `font_key`,
  290 layer per-huruf tanpa font_key (glyph satu-satunya
  sumber font benar), 1 template CapCut berteks.
- **Resolusi preview editor kembali ke v0.6.5** (540 → 360 → 270,
  ambang adaptif v0.6.5) atas permintaan user; hemat per frame
  v0.6.6 (TextureView langsung, skip efek identitas, demand-rect
  shape, shader saat loading, frame pause tajam) tetap.
- **Loading lebih ringan:** katalog lazy per halaman saat scroll
  (filter/pencarian memuat katalog utuh, label total akurat),
  prefetch job satu kartu berhenti terlihat, loading editor
  bertahap poster cover + tahap, import menampilkan antrean +
  tahap server.

## v0.6.6

- **Preview editor hemat:** render langsung ke TextureView editor (tanpa
  readback bitmap tiap frame), resolusi adaptif 720 → 540 → 432 dari fps
  nyata (level yang pernah gagal tidak dicoba lagi sesi itu), frame
  pause tajam, shader dikompilasi saat loading, efek identitas
  (exposure netral, motion blur kecepatan ~0, blur strength 0)
  dilewati, layer kecil hanya diraster/di-upload rect kebutuhannya
  (scissor demand-rect), embed berat dibatasi. Export tidak berubah.
- **Katalog lengkap:** pagination mengikuti `next` server sampai habis
  dengan seed konsisten, retry halaman gagal, label total hanya dari
  hasil muat tuntas (509 template 20 Des 2026, bukan 300).
- **Autoplay kartu katalog:** kartu terlihat otomatis muter preview
  muted+loop (maks 4 bersamaan, berhenti saat scroll jauh/pindah tab),
  ketuk kartu buka detail; ketuk-1x play v0.6.5 dihapus. AV1 hanya
  bila decoder perangkat mendukung, fallback H.264.
- **Storage rapi:** video detail dibatasi tinggi, tombol Simpan ke
  galeri/Bagikan/Hapus nempel di bawah selalu terlihat tanpa scroll.

## v0.6.5

- **Preview editor lebih lancar:** resolusi preview adaptif sisi panjang
  540 → 360 → 270 berdasarkan frame time terukur (turun bila berat, naik
  lagi bila ringan, hysteresis anti-flapping), pacing + frame-skip
  mengikuti jam dinding supaya musik sinkron tanpa lompat kasar, cache
  lokasi uniform/atribut shader dan buffer readback/quad. Preview dan
  export tetap jalur render yang sama; kualitas/semantik export tidak
  berubah.
- **Export latar belakang + antrean maks 1:** render berjalan sebagai
  foreground service dengan notifikasi progres (persen, nama template,
  batal), selesai, dan gagal. Menghapus aplikasi dari recent apps tidak
  menghentikan render. Render lain antre FIFO dan terlihat di Storage,
  bisa dibatalkan. Force stop dari Pengaturan tetap menghentikan render
  (batas Android); proses yang dibunuh sistem/hemat baterai tercatat
  Terhenti di Storage dan bisa dicoba lagi dengan parameter tersimpan.
- **Tab Storage** (Beranda, Template, Storage): video selesai masuk
  Storage, tidak otomatis masuk galeri. Tersimpan 24 jam dari selesai
  lalu terhapus otomatis (dicek saat aplikasi dibuka + alarm terjadwal),
  bisa dihapus manual dengan konfirmasi. Ketuk video untuk preview,
  lalu simpan ke galeri atau bagikan WhatsApp/Instagram/Lainnya.
- **Gestur katalog baru:** autoplay idle dihapus. Ketuk area video =
  play/pause preview (ikon play lingkaran kecil tipis di tengah, maks 2
  pemutar bersamaan, berhenti saat scroll jauh/pindah tab/buka detail),
  ketuk papan putih deskripsi = buka detail, ketuk dua kali cepat area
  video = buka detail.
- Izin baru hanya `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`,
  dan `POST_NOTIFICATIONS` (dijelaskan di aplikasi sebelum diminta;
  ditolak render tetap jalan, progres terlihat di Storage).

## v0.6.4

- Total template selalu terlihat di katalog, menempel di baris filter yang
  tetap tampil saat scroll, dan mengikuti filter/pencarian aktif.

## v0.6.3

- Alight Motion: kelas layer yang sebelumnya hilang kini dirender — bentuk
  sdf (garis/outline + fill), poly, copies (penggandaan layer), clips (anak
  di dalam bentuk induk), blend fallback W3C untuk mode tanpa shader blend
  asli, blendShader fallback, pinnedLast + track z, dan warna fill/stroke,
  ukuran stroke, radius yang bisa beranimasi. Drawing di katalog semuanya
  kosong (tidak menggambar apa pun), jadi tidak ada yang hilang di sana.
- CapCut mode pendekatan diperbaiki dari parameter draft aslinya: alias efek
  bahasa Inggris (Magnifying Glass, Screen Pulse, Ripple, Oblique Blur,
  Spinning Space, Smart Sharpen) kini terpetakan; Ruang Berputar, Ritme
  Layar, Pantulan, Peregangan Piksel, Kaca Pembesar, Kabur Miring, Guncang,
  dan Riak memakai keyframe intensity/size/rotate/distortion/speed dengan
  clamp yang terbukti dari frame referensi.
- Sisa yang belum bisa ditiru tetap dilabeli per template di Detail
  aplikasi, bukan hilang diam-diam: efek khusus CapCut (Border
  Elektrik/Electro Border, Astral, Kilauan/Sparkle, Gempa Matahari,
  Bayangan cahaya, Bermain pendulum, Pemutar 3, dll), LUT/HSL/kurva
  warna/color wheels, font asli teks, overlay compound, video bawaan
  template, dan efek AM yang shader-nya tidak disediakan server atau gagal
  compile di HP. Ini bukan mesin CapCut/Alight Motion asli.

## v0.6.2

- Preview autoplay katalog/detail memakai TextureView ter-clip, tidak tembus ke kartu sebelah.
- Musik editor tidak ngeloop di detik awal setelah ganti foto/durasi habis/diulang; cache audio atomik tervalidasi.
- Template CapCut dirender mode pendekatan native (keyframe, overlay, transisi, musik segmen, efek dominan shader sendiri), bukan mesin CapCut; efek khusus tertentu dilabeli bisa berbeda.

## Isi aplikasi

- **Tab Beranda** — WebView terkunci ke https://meowkit.zone.id (JavaScript + DOM storage aktif,
  user-agent ditambah penanda `MeowkitApp/0.6.3`). Unduhan dari web disimpan ke folder
  **Download** HP, termasuk unduhan blob. Upload file dari galeri didukung.
  Tombol back mundur di WebView dulu, baru keluar aplikasi.
- **Tab Template** — katalog template viral native dari API
  `https://templateviral.web.id/api/templates` (tidak ditanam di APK).
  Seluruh katalog dimuat halaman demi halaman (60 per halaman sampai habis,
  419 template saat v0.4.0 dibuat) dengan grid cover 2 kolom, pencarian judul,
  dan filter Semua/CapCut/Alight Motion. Posisi scroll, filter, dan pencarian
  dipertahankan saat kembali dari detail/editor dan saat pindah tab.

## Editor template (v0.5.0)

Ketuk template untuk detail + preview video, lalu **Pakai Template** membuka editor:

- **Foto per kotak slot.** Ketuk kotak kosong untuk memilih 1 foto slot itu;
  ketuk kotak terisi untuk Ganti, Crop (geser + cubit zoom di bingkai rasio
  template), atau Hapus foto slot itu saja.
- **Preview video dengan foto kamu.** Canvas besar memainkan animasi template
  dengan foto yang sudah diisi (slot kosong tampil sebagai penanda "Foto n"),
  lengkap dengan play/pause, scrubber/timeline, penanda waktu, dan musik
  template yang ikut bunyi, tersinkron saat play/pause/scrub, dan berhenti
  di akhir durasi (tidak loop; pencet play untuk putar ulang dari awal).
  Canvas pas rasio template, mis. 1:1 tampil persegi tanpa bar hitam.
  Preview dirender di resolusi lebih rendah demi kelancaran, tetapi komposisi
  dan efeknya sama dengan export karena memakai jalur render yang sama.
- **Tata letak editor seperti templateviral/CapCut** (bar atas ✕ + judul +
  Export, canvas besar, kontrol waktu + play/pause + suara, strip slot foto
  bernomor dengan ikon pensil, satu layar) dengan desain neo-brutalism kuning
  khas Meowkit. Paragraf penjelasan panjang diringkas ke tombol Detail.
- **Pilihan export** sebelum render: 540p hemat / 720p HD / 1080p Full HD
  mengikuti rasio template, pilihan 30/60 fps, dengan perkiraan ukuran file.
  Default 720p 30 fps.
- **Musik hasil export diperbaiki:** audio template selalu di-transcode ke
  AAC-LC (format mentah ADTS/HE-AACv2 bisa diterima muxer tapi bisu di
  pemutar), titik mulai di file musik (`src`) di-seek dan di-trim, titik
  mulai di timeline (`start`) dihormati, dan file final diverifikasi
  mengandung trek audio sebelum disimpan. Template tanpa musik diberi
  peringatan jujur di sheet export sebelum render.
- **Sheet hasil export** melayang setelah selesai: info tersimpan di galeri
  Movies/Meowkit, tombol bagikan WhatsApp/Instagram/lainnya, Putar, Tutup.
- **Varian ukuran:** template yang sama beda ukuran memakai field resmi
  `projects` dari API (mis. 1:1 dan 9:16); kartu berlabel "n ukuran",
  diketuk muncul pemilih ukuran dengan cover tiap opsi. Kartu yang terlihat
  memutar preview otomatis (muted, loop, maks 4 bersamaan) dan berhenti di
  luar layar/detail/editor.
- **Tempel link template lain:** bar impor di katalog menerima link CapCut /
  Alight Motion (langsung) dan TikTok / YouTube (preset dicari dari video).
  Cookie guest server disimpan persisten karena polling impor wajib memakai
  cookie yang sama. Hasil impor langsung masuk editor; bila ada beberapa
  ukuran, pemilih ukuran muncul dulu. Template hasil impor berstatus pending
  di server (tidak masuk katalog publik, preview video bisa tidak ada).

## Render & efek

Data template dibaca dari `GET https://templateviral.web.id/api/t/{id}/job`
saat editor dibuka. Aplikasi menampilkan mode render, daftar efek yang ikut
dirender, dan daftar yang belum didukung — tidak ada yang diam-diam hilang.

- **Template Alight Motion — mode layer + efek.** Scene dirender native di
  OpenGL ES 2: layer media/warna/gradien (linear + radial), teks yang digambar
  ulang, dan grup bersarang (embed, rekursif dengan offset timing), lengkap
  dengan timing, urutan (z + urutan array), opacity, blending (termasuk
  mask/exclude/screen/multiply/linear-dodge dan shader blend asli), bentuk
  rect/roundrect/circle, dan transform per frame dari `tracks.bin.gz`.
  **Efek dirender memakai file shader `.frag` asli template** yang diunduh
  runtime dari server (tidak ditanam di APK) lewat satu runner generik:
  grup/pass/buffer ping-pong, parameter konstan maupun track animasi, prelude
  layer, dan tekstur content/comp/buffer. Ini mencakup efek yang paling
  sering dipakai template: tile, lift, motion blur, exposure, wave warp,
  saturation/vibrance, circular ripple, gaussian blur, sharpen, displacement
  map, luma key, vignette, shadow, zoom blur, transform, RGB split, mirror,
  hue shift, wipe, dan efek lain yang shader-nya tersedia dari server.
  Shader yang gagal compile di HP tertentu dilewati aman (layer tetap tampil
  tanpa efek itu) dan dicatat di aplikasi, bukan crash atau layar hitam.
- **Template CapCut — mode sederhana.** Mesin render CapCut proprietary, jadi
  foto tampil full-frame cover-crop mengikuti `start_us` tiap slot dengan
  transisi fade dan zoom pelan, musik template ikut. Mode ini juga jadi
  fallback bila data layer Alight Motion gagal diunduh, dan dilabeli jujur.
- **Video:** MediaCodec hardware encoder AVC, 30 fps, resolusi template
  dibatasi maks setara 720×1280, presentation time per frame persis.
- **Musik:** musik template diunduh lalu di-mux ke MP4 dan dipotong ke durasi
  template. AAC disalin apa adanya; format lain di-transcode ke AAC di HP.
  Kalau musik gagal diambil/digabungkan, video tetap jadi tanpa suara dan
  aplikasi memberi tahu.

## Batas (jujur)

- Belum paritas penuh CapCut/Alight Motion. Yang masih belum dirender dan
  didaftar di aplikasi per template: video bawaan template, track musik
  tambahan, efek khusus CapCut tertentu, LUT/HSL/kurva warna, overlay
  compound, dan efek AM yang file shader-nya tidak disediakan server atau
  gagal compile di HP. Copies, sdf/poly, dan clips kini dirender (v0.6.3);
  drawing katalog kosong.
- Font teks template tidak disediakan server, jadi teks digambar ulang dengan
  font pendekatan; bentuk huruf bisa beda dari aslinya.
- Preview dirender lebih kecil dari export dan bisa melewati frame di HP
  kentang supaya tetap real-time; export tetap merender semua frame.
- Aplikasi hanya meminta izin INTERNET dan ACCESS_NETWORK_STATE.

## Arsitektur

```
app/src/main/java/id/meowku/meowkit/
├── MainActivity.kt          # navigasi bawah 2 tab + state katalog awet
├── data/TemplateApi.kt      # klien API katalog templateviral
├── render/
│   ├── TemplateRenderer.kt  # antarmuka renderer + NativeRenderer
│   ├── TemplateJob.kt       # baca job template -> rencana render rekursif
│   ├── RenderPlan.kt        # logika murni: matriks, timing, parameter efek
│   ├── GlRenderer.kt        # mesin OpenGL: layer, efek .frag, blending, embed
│   ├── RenderSession.kt     # sesi preview+export yang sama per template+foto
│   └── VideoExporter.kt     # encode AVC, mux musik, simpan galeri
└── ui/
    ├── Theme.kt             # bahasa desain bersih v0.4.0 + tombol full-width
    ├── WebScreen.kt         # tab Beranda (WebView terkunci domain sendiri)
    ├── TemplateScreen.kt    # katalog penuh + pencarian/filter
    ├── DetailScreen.kt      # detail + preview video template
    └── UseTemplateScreen.kt # editor: slot per kotak, preview, export
```

Build APK hanya lewat GitHub Actions (`.github/workflows/build-apk.yml`):
unit test, build release dengan release key dari secrets, verifikasi
fingerprint signer, lalu GitHub Release dengan APK terlampir.
