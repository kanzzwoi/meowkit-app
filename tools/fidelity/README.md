# Harness fidelity renderer Meowkit

Simulasi setia jalur render aplikasi (parser + raster konten + shader
.frag asli template di GL headless) dibandingkan frame preview API
templateviral pada timestamp sama, foto slot default yang sama.
Diff = struktur/efek/animasi, bukan beda foto.

## Menjalankan

Butuh python3 + numpy + Pillow + PyOpenGL, ffmpeg/ffprobe, curl,
konteks GL (di VM: Xvfb + Mesa llvmpipe lewat `glctx.py`).

```bash
pip install --target /tmp/pylibs PyOpenGL   # sekali
python3 fetch.py                            # cache 21 template sampel
xvfb-run -a python3 run.py --label baseline --preset v052
xvfb-run -a python3 run.py --label v060 --preset v060
xvfb-run -a python3 run.py --label cek --ids 295 --preset v060
```

Hasil `results/<label>/`: `report.json`, `report.md`, contact sheet
per template (kiri preview referensi, kanan simulasi, berlabel
timestamp + MAE/PSNR/%piksel beda >24). `cache/` dan `results/`
tidak di-commit.

Set uji: template 295 (kasus user) + 20 sampel AM representatif
(208, 292, 222, 340, 65, 353, 107, 260, 611, 608, 1901, 2422, 338,
2675, 1146, 347, 103, 7733, 9100, 194). Preview 9100 gagal diambil
dari API, jadi yang terukur 20 template. Timestamp: 6 fraksi durasi;
295 memakai 11 timestamp momen bug (teks, mirror 21,5 dtk, split
24,8/25,5, diagonal 28).

## Angka 19 Des 2026 (sebelum -> sesudah v0.6.0)

- 295: MAE 17,02 -> 6,62 (diagonal 28 dtk 51,95 -> 4,28).
- 20 template: MAE rata-rata 24,35 -> 15,44, semua membaik.
- Sisa MAE terbesar: 222 (strobe flicker, fase frame), 2675/347/7733
  (grade/strobe), bukan lagi efek hilang total.

## Batas harness

Simulasi bukan HP user: tidak membuktikan shader compile di PowerVR
GE8320, kelancaran preview, kecepatan export, atau audio export.
Itu hanya bisa dibuktikan di realme C25. Audio multi-track dan
probe trek AAC diverifikasi terpisah dari file export.

## Harness CapCut (v0.6.2, diperbarui v0.6.3 tahap 2)

`capcut.py` merender frame draft CapCut dengan logika CapCutPlan
(cover-fit, transform setengah canvas, render_index, keyframe,
chroma/mask/blend, efek pendekatan dengan pemetaan parameter yang
sama persis dengan `capCutEffectParams` Kotlin) untuk SEMUA 21
template CapCut katalog.

```bash
python3 capcut.py --fetch   # unduh job/preview/media 21 template
python3 capcut.py           # sheet + report.json/md di results/capcut/
python3 capcut.py --audio   # simulasi mix audio + ffprobe/volumedetect
```

Metodologi foto (jujur): foto slot draft semua template CapCut adalah
foto grup pengganti (`slots[].key` = `data/groups/...`), sedangkan
preview memakai foto asli kreator, jadi foto yang sama tidak bisa
didapat dan MAE absolut didominasi beda foto. Yang diukur: MAE
wilayah non-foto (overlay/teks/latar yang sama di kedua sisi, dengan
fraksi wilayahnya), tanda tangan efek (simetri, energi gradien),
frame berdampingan kiri=templateviral kanan=Meowkit pada timestamp
sama, dan audit parameter draft dari sensus 21 template. MAE
non-foto pun masih mengandung beda grade/posisi overlay pendekatan,
jadi bukan angka kesetiaan piksel.

Perbaikan v0.6.3 tahap 2 dari bukti frame + sensus parameter:
alias Inggris (Magnifying Glass, Screen Pulse, Ripple, Oblique
Blur, Spinning Space, Smart Sharpen) yang sebelumnya jatuh
unsupported; Ritme zoom dari waveform keyframe intensity+size
(bukan sinus bebas); Ruang Berputar sudut di-clamp (rotate statis
17,45/-20,91 di 254 terbukti bersih di referensi, sebelumnya
menghancurkan frame jadi pusaran); Peregangan distortion negatif
besar (267: -6..-20) = bersih, bukan diseret |distortion|;
Pantulan lipat cermin di sumbu shift bergetar sebesar range;
Kabur Miring arah dari rotate; Guncang amplitudo dari intensity;
Riak fase dari speed; Kaca radius dari size; Lensa dari range;
Kabur Krom/Color Glitch pisah kanal RGB. Kelas tak tertiru
(Border Elektrik/Electro Border, Astral, Kilauan/Sparkle, Gempa
Matahari, Bayangan cahaya, Bermain pendulum, Pemutar 3, LUT/HSL/
kurva warna/color wheels, font asli, overlay compound) dilabeli
per template di laporan dan di Detail aplikasi.

Batas harness: animasi masuk/keluar + transisi Kotlin tidak
dicerminkan penuh di harness (fade bisa beda), shader GL di HP
(PowerVR GE8320), kelancaran preview, dan kecepatan export hanya
bisa dibuktikan di realme C25 user. Audio: simulasi mix segmen
(mirror mergeCapCutAudio) + encode AAC + ffprobe/volumedetect;
export asli di HP tetap perlu dites user.

## Kelas layer v0.6.3 (preset v063)

`--preset v063` = v060 + kelas yang hilang dari sensus 479 template:
sdf outline per-frame (`files[frameFile[rel]]`, box statis/track,
fill alpha signed-distance, stroke pita di tepi), poly contours
(base/count/closed, titik statis/track), copies (24 float/copy:
mat4 + alpha + warna), clips (anak di dalam bentuk induk, di atas
efek induk), blend fallback shader untuk mode tanpa blendShader
asli, dan warna fill/stroke, ukuran stroke, radius, z yang bisa
track. Drawing katalog semuanya `empty:true` (tidak menggambar apa
pun). `held` embed adalah metadata rect terlihat: menafsirkannya
sebagai crop UV/quad membuat MAE template 59 naik 6,5 -> 39,8,
jadi tetap diabaikan; embed raksasa dibatasi 4096px di aplikasi.

Bukti frame (19 Des 2026, kiri referensi kanan simulasi):
59 t=5,0 MAE 4,97 -> 4,26 dan t=5,5 4,98 -> 3,75 (garis diagonal
sdf tampil), 1811 t=16,3 35,44 -> 25,55 (teks clips tampil),
590 t=2,0 4,38 -> 3,72 (jejak copies teks), 141 t=10,5 2,68 ->
2,26 (sdf fill), blend darken fallback tanpa blendShader template 1
MAE 4,83 sama dengan blendShader asli (normal: 5,42). Gradient
orientasi lama benar (flip: MAE 4,83 -> 16,51 di template 1).

## Harness penuh v0.6.3 (19 Des 2026 malam)

Fetch awal timeout 900 dtk di tengah (14/22 masuk), dilanjutkan paralel
per template: akhirnya 295 + 20 sampel + 59 = 22 template semua terukur,
termasuk 9100 yang preview-nya kini berhasil diambil. Aset video
103/7733 gagal diunduh (nama file berkurung/spasi; kelas
video-asset-poster memang dilabeli belum dirender). Preset v060
(baseline) vs v063, MAE rata-rata per template:

- 295: 6,62 -> 6,62 (sama persis angka historis v0.6.0).
- 20 sampel: 16,72 -> 16,71. Angka historis v0.6.0 15,44 tidak
  ter-reproduksi pada re-run baseline hari ini (preview/renderer
  bersama sudah berubah sejak itu); yang sah dibandingkan adalah
  pasangan re-run yang sama.
- 59 (fixture garis sdf): 6,77 -> 6,26; t=5,0 4,97 -> 4,26,
  t=5,5 4,98 -> 3,75, t=6,2 4,60 -> 3,46.
- 194 membaik 16,29 -> 15,78 (sdf/poly tampil). 338 naik
  9,67 -> 10,11 (poly kini dirender; selisih terbesar t=12,458
  8,32 -> 10,15, frame berdampingan nyaris identik secara visual,
  diduga beda grade/alpha poly). 292/353 naik 0,01. Sisanya identik:
  kelas v063 memang jarang muncul di sampel ini, perbaikan
  terkonsentrasi di fixture kelasnya (59/141/590/1811/1).
- Unsupported tersisa di 22 template: hanya video-asset-poster
  (340, 260, 611, 103, 7733, 194). `held` tidak lagi dilabeli
  unsupported karena terbukti metadata yang benar diabaikan.
