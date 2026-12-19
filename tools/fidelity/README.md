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
