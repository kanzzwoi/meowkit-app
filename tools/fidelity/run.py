#!/usr/bin/env python3
"""Harness fidelity: frame simulasi jalur aplikasi vs preview API.

  python3 fetch.py                  # unduh cache sampel (sekali)
  xvfb-run -a python3 run.py --label baseline
  xvfb-run -a python3 run.py --label fixed \
      --opts '{"held":"uv","pixel_params":"fixed","ma":true}'

Butuh PyOpenGL + konteks GL (glctx.py: Xvfb+Mesa llvmpipe di VM ini).
Foto slot default sama dengan preview, jadi diff = struktur/efek.
Hasil results/<label>/: report.json/md + contact sheet per template
(kiri preview referensi, kanan simulasi). Metrik: MAE, PSNR, % >24.
"""
import argparse
import io
import json
import math
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, "/tmp/pylibs")

import numpy as np
from PIL import Image, ImageDraw

import glctx
import renderer

HERE = os.path.dirname(os.path.abspath(__file__))
CACHE = os.path.join(HERE, "cache")
FRACTIONS = [0.08, 0.25, 0.45, 0.65, 0.85, 0.97]
SPECIAL_TIMES = {"295": [2.5, 5.0, 12.0, 19.0, 21.5, 22.0, 24.8, 25.5,
                         27.45, 28.0, 28.6],
                 "59": [5.0, 5.5, 6.2, 8.0, 17.5, 24.0],
                 "1811": [9.0, 16.3],
                 "590": [2.0]}


def probe(path):
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v:0",
         "-show_entries", "stream=width,height,duration", "-of", "json",
         path], capture_output=True, text=True)
    s = json.loads(out.stdout)["streams"][0]
    return int(s["width"]), int(s["height"]), float(s["duration"])


def preview_frame(path, t, w, h):
    out = subprocess.run(
        ["ffmpeg", "-v", "error", "-ss", str(t), "-i", path,
         "-frames:v", "1", "-f", "image2pipe", "-vcodec", "png", "-"],
        capture_output=True)
    img = Image.open(io.BytesIO(out.stdout)).convert("RGB")
    return img.resize((w, h)) if img.size != (w, h) else img


def diff_metrics(ref, sim):
    a = np.asarray(ref, dtype=np.float64)
    b = np.asarray(sim, dtype=np.float64)
    d = np.abs(a - b)
    mse = float(((a - b) ** 2).mean())
    return {
        "mae": round(float(d.mean()), 2),
        "psnr": round(99.0 if mse == 0 else 10 * math.log10(65025 / mse), 2),
        "pct_diff_gt24": round(float((d.max(axis=2) > 24).mean() * 100), 2),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--label", default="baseline")
    ap.add_argument("--opts", default="{}")
    ap.add_argument("--preset", default="v060",
                    choices=["v052", "v060", "v063", "v067"])
    ap.add_argument("--ids", default="")
    args = ap.parse_args()
    # v052 = semantik aplikasi lama (top-origin, parameter piksel
    # diskalakan, poly/sdf/video dibuang). v060 = semantik sesudah
    # perbaikan kesetiaan (flip pipeline bottom-origin dkk).
    opts = {} if args.preset == "v052" else {
        "flip_pipeline": True, "pixel_params": "sigma",
        "prelude_scale": False, "extra_shapes": True,
        "ma": True, "z_float": True,
    }
    if args.preset in ("v063", "v067"):
        # Kelas layer v0.6.3: sdf outline per-frame + stroke band,
        # poly contours/track, copies, clips, blend fallback shader,
        # warna/z/stroke/radius track. held tetap diabaikan (metadata
        # rect terlihat; crop UV/quad terbukti jauh lebih buruk).
        opts["v063"] = True
    if args.preset == "v067":
        # Kelas teks v0.6.7: frameFile mask per frame, gradient
        # teks, stroke teks (demand-rect/liveText-retry adalah
        # perilaku Android, tidak dimodelkan simulasi).
        opts["v067"] = True
    opts.update(json.loads(args.opts))
    ids = args.ids.split(",") if args.ids else sorted(
        d for d in os.listdir(CACHE)
        if os.path.isdir(os.path.join(CACHE, d)))
    out_dir = os.path.join(HERE, "results", args.label)
    os.makedirs(out_dir, exist_ok=True)
    glctx.make_current()

    report = {"label": args.label, "opts": opts, "templates": {}}
    for tid in ids:
        job_path = os.path.join(CACHE, tid, "job.json")
        preview = os.path.join(CACHE, tid, "preview.mp4")
        if not os.path.exists(job_path) or not os.path.exists(preview):
            print(tid, "cache belum lengkap, lewati")
            continue
        job = json.load(open(job_path))
        if job.get("engine") != "am":
            continue
        pw, ph, _ = probe(preview)
        scene = job["scene"]
        duration = scene["frames"] / scene["fps"]
        times = SPECIAL_TIMES.get(
            tid, [round(duration * f, 3) for f in FRACTIONS])
        try:
            data = renderer.load_template(CACHE, tid)
            frames, rows = [], []
            plan = failed = None
            for t in times:
                frame = min(scene["frames"] - 1,
                            int(t * scene["fps"]))
                sim, plan, failed = renderer.render_frame(
                    data, frame, pw, ph, opts)
                ref = preview_frame(preview, t, pw, ph)
                m = diff_metrics(ref, sim)
                m.update({"t": t, "frame": frame})
                frames.append(m)
                sim.save(os.path.join(out_dir, f"{tid}-sim-{t}.png"))
                ref.save(os.path.join(out_dir, f"{tid}-ref-{t}.png"))
                tw = 240
                th = max(1, round(ph * tw / pw))
                row = Image.new("RGB", (tw * 2, th + 18), "white")
                row.paste(ref.resize((tw, th)), (0, 18))
                row.paste(sim.resize((tw, th)), (tw, 18))
                ImageDraw.Draw(row).text(
                    (4, 4), f"{tid} t={t}s ref|sim MAE={m['mae']} "
                            f"PSNR={m['psnr']} diff%={m['pct_diff_gt24']}",
                    fill="black")
                rows.append(row)
            sheet = Image.new("RGB", (rows[0].width,
                                      sum(r.height for r in rows)), "white")
            y = 0
            for r in rows:
                sheet.paste(r, (0, y))
                y += r.height
            sheet.save(os.path.join(out_dir, f"{tid}-contact.png"))
            entry = {
                "title": job.get("meta", {}).get("title", ""),
                "size": [pw, ph], "duration": round(duration, 2),
                "frames": frames,
                "mae_mean": round(sum(f["mae"] for f in frames)
                                  / len(frames), 2),
                "unsupported": plan["unsupported"],
                "failed_shaders": failed,
            }
            report["templates"][tid] = entry
            print(tid, entry["title"][:40], "MAE", entry["mae_mean"],
                  "unsupported", entry["unsupported"][:6],
                  "failed", failed[:4], flush=True)
        except Exception as e:
            import traceback
            traceback.print_exc()
            report["templates"][tid] = {"error": str(e)[:500]}
            print(tid, "GAGAL", e, flush=True)

    ok = [v for v in report["templates"].values() if "mae_mean" in v]
    if ok:
        report["mae_mean_all"] = round(
            sum(v["mae_mean"] for v in ok) / len(ok), 2)
        report["template_count"] = len(ok)
    json.dump(report, open(os.path.join(out_dir, "report.json"), "w"),
              indent=1)
    lines = [f"# Fidelity {args.label}", "",
             f"Opts: `{json.dumps(opts)}`",
             f"Template: {report.get('template_count', 0)}, "
             f"MAE rata-rata: {report.get('mae_mean_all')}", "",
             "| id | judul | MAE | unsupported | shader gagal |",
             "|---|---|---:|---|---|"]
    for tid, v in report["templates"].items():
        if "mae_mean" not in v:
            lines.append(f"| {tid} | ERROR | | {v.get('error', '')[:80]} | |")
        else:
            lines.append(
                f"| {tid} | {v['title'][:40]} | {v['mae_mean']} | "
                f"{', '.join(v['unsupported'][:8])} | "
                f"{', '.join(v['failed_shaders'][:4])} |")
    open(os.path.join(out_dir, "report.md"), "w").write(
        "\n".join(lines) + "\n")
    print("MAE rata-rata semua:", report.get("mae_mean_all"),
          "->", os.path.join(out_dir, "report.md"))


if __name__ == "__main__":
    main()
