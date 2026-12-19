#!/usr/bin/env python3
"""Harness CapCut Meowkit (v0.6.2, diperbarui v0.6.3 tahap 2).

Merender frame draft CapCut job templateviral dengan logika yang sama
seperti CapCutPlan/GlRenderer Kotlin (cover-fit, transform setengah
canvas, render_index, keyframe, chroma/mask/blend, efek pendekatan
dengan pemetaan parameter capCutEffectParams yang sama persis), lalu
membandingkannya dengan frame preview API pada timestamp sama.

METODOLOGI FOTO (jujur): foto slot draft SEMUA template CapCut adalah
foto grup pengganti (slots[].key = data/groups/...), sedangkan
preview memakai foto asli kreator. Foto yang sama tidak bisa didapat
dari preview, jadi MAE absolut didominasi beda foto dan TIDAK dipakai
sebagai bukti kesetiaan. Yang sah diukur:
1. MAE wilayah non-foto: piksel yang di render kita tertutup overlay
   bawaan/teks/latar (bukan foto slot) — media itu sama di kedua sisi.
2. Tanda tangan efek yang tidak tergantung foto: simetri cermin,
   energi gradien (blur), dan perbandingan frame berdampingan.
3. Parameter draft (keyframe intensity/shift/blur/distortion/rotate)
   benar-benar menggerakkan efek pendekatan, diverifikasi dari
   sensus parameter 21 template + frame referensi.

Cache job/preview/media di cache-capcut/ (tidak di-commit).
Jalankan: python3 capcut.py --fetch   (unduh 21 template CapCut)
          python3 capcut.py           (render + laporan)
          python3 capcut.py --audio   (cek audio export simulasi)
"""
import json, math, os, subprocess, sys
import numpy as np
from PIL import Image, ImageDraw, ImageFilter

BASE = os.environ.get("CAPCUT_CACHE", "cache-capcut")
OUT = os.environ.get("CAPCUT_OUT", "results/capcut")
API = "https://templateviral.web.id"
# 21 template CapCut katalog 19 Des 2026 (sensus CENSUS.md).
CAPCUT_IDS = [61, 166, 9124, 202, 178, 267, 190, 22, 201, 188, 20,
              254, 179, 16, 11821, 9269, 211, 14, 60, 18, 21]
MAIN_IDS = [166, 267, 202, 22, 9124, 14]

def ease(curve, f):
    f = min(1.0, max(0.0, f))
    if curve == "Line" or curve is None:
        return f
    if curve == "CurveIn":
        return f * f
    if curve == "CurveOut":
        return 1 - (1 - f) ** 2
    if curve in ("CurveInOut", "Curve"):
        return f * f * (3 - 2 * f)
    if "Bounce" in str(curve):
        n1, d1 = 7.5625, 2.75
        if f < 1 / d1: return n1 * f * f
        if f < 2 / d1: f -= 1.5 / d1; return n1 * f * f + 0.75
        if f < 2.5 / d1: f -= 2.25 / d1; return n1 * f * f + 0.9375
        f -= 2.625 / d1; return n1 * f * f + 0.984375
    return f

class KF:
    def __init__(self, lst):
        self.pts = sorted((k["time_offset"], (k.get("values") or [0])[0],
                           k.get("curveType")) for k in lst if k.get("values"))
    def at(self, t_us, default):
        if not self.pts: return default
        if t_us <= self.pts[0][0]: return self.pts[0][1]
        if t_us >= self.pts[-1][0]: return self.pts[-1][1]
        for i in range(1, len(self.pts)):
            if t_us <= self.pts[i][0]:
                t0, v0, _ = self.pts[i - 1]; t1, v1, curve = self.pts[i]
                f = (t_us - t0) / max(1, t1 - t0)
                return v0 + (v1 - v0) * ease(curve, f)
        return self.pts[-1][1]
    def varies(self):
        return len(set(p[1] for p in self.pts)) > 1

def load(tid):
    d = json.load(open(f"{BASE}/jobs/{tid}.json"))
    mats = d["draft"]["materials"]; byid = {}
    for k, v in mats.items():
        if isinstance(v, list):
            for m in v:
                if isinstance(m, dict) and m.get("id"): byid[m["id"]] = (k, m)
    slotmat = {}
    for i, s in enumerate(d.get("slots") or []):
        for mid in s.get("materials") or []: slotmat[mid] = i
    return d, byid, slotmat

def media_path(tid, mat):
    ext = os.path.splitext(mat.get("path", ""))[1].lower() or ".bin"
    p = f"{BASE}/media/{tid}/{mat['id']}{ext}"
    return p if os.path.exists(p) else None

_frame_cache = {}
def video_frame(path, t_s):
    key = (path, round(t_s, 2))
    if key in _frame_cache: return _frame_cache[key]
    os.makedirs("/tmp/mk63cc-vf", exist_ok=True)
    out = f"/tmp/mk63cc-vf/vf_{abs(hash(key))}.png"
    subprocess.run(["ffmpeg", "-v", "error", "-ss", str(max(0, t_s)), "-i", path,
                    "-frames:v", "1", out, "-y"], check=False)
    im = Image.open(out).convert("RGBA") if os.path.exists(out) else None
    _frame_cache[key] = im
    return im

def segment_image(tid, mat, src_t_s):
    p = media_path(tid, mat)
    if not p: return None
    if p.endswith((".mp4", ".mov", ".webm")):
        return video_frame(p, src_t_s)
    try:
        return Image.open(p).convert("RGBA")
    except Exception:
        return None

def cover_resize(im, W, H, crop=None):
    if crop:
        x0 = crop.get("upper_left_x", 0); y0 = crop.get("upper_left_y", 0)
        x1 = crop.get("lower_right_x", 1); y1 = crop.get("lower_right_y", 1)
        if (x0, y0, x1, y1) != (0, 0, 1, 1):
            im = im.crop((int(x0 * im.width), int(y0 * im.height),
                          int(x1 * im.width), int(y1 * im.height)))
    scale = max(W / im.width, H / im.height)
    nw, nh = max(1, round(im.width * scale)), max(1, round(im.height * scale))
    im = im.resize((nw, nh), Image.LANCZOS)
    x = (nw - W) // 2; y = (nh - H) // 2
    return im.crop((x, y, x + W, y + H))

def chroma(im, color_hex, intensity):
    arr = np.asarray(im).astype(np.float32)
    c = color_hex.lstrip("#")
    key = np.array([int(c[i:i+2], 16) for i in (0, 2, 4)], dtype=np.float32)
    dist = np.sqrt(((arr[..., :3] - key) ** 2).sum(axis=2)) / 441.0
    thresh = 0.08 + intensity * 0.55
    alpha = np.clip((dist - thresh * 0.4) / max(0.01, thresh), 0, 1)
    arr[..., 3] *= alpha
    return Image.fromarray(arr.astype(np.uint8), "RGBA")

def mask_line(im, cfg):
    W, H = im.size
    arr = np.asarray(im).astype(np.float32)
    yy, xx = np.mgrid[0:H, 0:W]
    cx = (0.5 + cfg.get("centerX", 0) / 2) * W
    cy = (0.5 + cfg.get("centerY", 0) / 2) * H
    rot = math.radians(cfg.get("rotation", 0))
    dist = (xx - cx) * math.sin(rot) - (yy - cy) * math.cos(rot)
    h = cfg.get("height", 0.5) * H
    feather = max(1.0, cfg.get("feather", 0) * H)
    alpha = np.clip((h / 2 - np.abs(dist)) / feather + 0.5, 0, 1)
    if cfg.get("invert"): alpha = 1 - alpha
    arr[..., 3] *= alpha
    return Image.fromarray(arr.astype(np.uint8), "RGBA")

# ---------- pemetaan parameter: cermin capCutEffectParams Kotlin ----------
def clamp(v, lo, hi): return min(hi, max(lo, v))

def effect_kind(name):
    n = (name or "").strip().lower()
    return {
        "pantulan segala arah": "mirror", "cermin": "flip",
        "kaca pembesar": "radial", "lensa pembesar": "radial",
        "magnifying glass": "radial", "sudut lebar": "radial",
        "perbesar lambat": "radial",
        "ritme layar": "pulse", "screen pulse": "pulse",
        "dorongan close-up": "pulse",
        "peregangan piksel": "stretch",
        "kabur miring": "blur", "oblique blur": "blur",
        "jitter blur": "blur", "blur": "blur",
        "ruang berputar": "swirl", "spinning space": "swirl",
        "guncang": "jitter", "riak": "ripple", "ripple": "ripple",
        "pertajam cerdas": "sharpen", "smart sharpen": "sharpen",
        "mempertajam tepi": "sharpen",
        "kabur krom": "chromatic", "color glitch 2": "chromatic",
        "vignette": "vignette",
    }.get(n)

def effect_params(name, p):
    """p: dict parameter draft (tanpa awalan effects_adjust_)."""
    kind = effect_kind(name); n = (name or "").strip().lower()
    g = lambda k, d=0.0: p.get(k, d)
    if kind == "mirror":
        return [clamp(g("horizontal_shift", .5), 0, 1),
                clamp(g("vertical_shift", .5), 0, 1),
                0.3 * clamp(g("range", 1), 0, 1),
                clamp(g("blur", 0), 0, 1)]
    if kind == "radial":
        if n == "lensa pembesar":
            return [.5, .5, clamp(g("range", 0), 0, .5) * 2.2, 1.2]
        if n == "sudut lebar":
            return [.5, .5, -clamp(g("intensity", 0), 0, 1) * .55, 2.4]
        if n == "perbesar lambat":
            return [g("horizontal_shift", .5), g("vertical_shift", .5),
                    clamp(g("range", 0), 0, .5) * .9, 3.0]
        return [clamp(g("horizontal_shift", .5), 0, 1),
                clamp(g("vertical_shift", .5), 0, 1),
                clamp(g("intensity", 0), -.6, 1),
                max(.4, g("size", 1))]
    if kind == "pulse":
        if n == "dorongan close-up":
            return [1 + clamp(g("size", 0), 0, 1) * .09, 0, 0, 0]
        inten = clamp(g("intensity", 0), -1.25, 1)
        size = clamp(g("size", .1), 0, 1.6)
        return [1 + inten * .12 * (.4 + .6 * min(size, 1)), 0, 0, 0]
    if kind == "stretch":
        return [clamp(g("horizontal_shift", 0), 0, 1),
                clamp(g("vertical_shift", 0), 0, 1),
                clamp(g("distortion", 0), 0, .25) * 2.2,
                g("rotate", 0)]
    if kind == "blur":
        return [clamp(abs(g("blur", 0)), 0, 1.2), g("rotate", 0),
                clamp(abs(g("intensity", 0)), 0, 1) * .012
                if n == "jitter blur" else 0, 0]
    if kind == "swirl":
        return [clamp(g("rotate", 0), -1, 1) * .35 *
                clamp(g("distortion", 1), 0, 1),
                max(.4, g("size", 1)), 0, 0]
    if kind == "jitter":
        return [clamp(g("intensity", .05), 0, .5) * .18,
                30 + clamp(g("speed", 1), 0, 2) * 25, 0, 0]
    if kind == "ripple":
        return [clamp(g("distortion", 0), 0, 1) * .012 +
                clamp(g("intensity", 0), 0, 1) * .010,
                6 + clamp(g("speed", 0), -2, 2) * 8, 0, 0]
    if kind == "sharpen":
        return [clamp(g("sharpen", .3), 0, 1), 0, 0, 0]
    if kind == "chromatic":
        return [clamp(abs(g("blur", 0)), 0, 1.2),
                clamp(g("horizontal_chromatic", .5) - .5, -.5, .5),
                clamp(g("vertical_chromatic", .5) - .5, -.5, .5),
                clamp(g("speed", 0), 0, 1)]
    if kind == "vignette":
        return [clamp(g("texture", 0), 0, 1), 0, 0, 0]
    return [0, 0, 0, 0]

def _warp(im, sx, sy):
    arr = np.asarray(im)
    H, W = arr.shape[:2]
    sx = np.clip(sx, 0, W - 1).astype(int); sy = np.clip(sy, 0, H - 1).astype(int)
    return Image.fromarray(arr[sy, sx], im.mode)

def _grid(im):
    H, W = im.height, im.width
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    return xx / W, yy / H, W, H

def _hash(n):
    return (math.sin(n) * 43758.5453) % 1.0

def apply_effect(im, name, p, t):
    """Terapkan efek pendekatan; rumus sama dengan shader Kotlin."""
    kind = effect_kind(name)
    if kind is None: return im
    q = effect_params(name, p)
    if kind == "flip":
        return im.transpose(Image.FLIP_LEFT_RIGHT)
    if kind == "mirror":
        if q[2] < 0.01: return im
        u, v, W, H = _grid(im)
        fx = q[0] - np.abs(u - q[0]); fy = q[1] - np.abs(v - q[1])
        folded = _warp(im, fx * W, fy * H)
        if q[3] > 0.01:
            folded = folded.filter(
                ImageFilter.GaussianBlur(radius=max(1, W * 0.01 * q[3])))
        return Image.blend(im, folded, clamp(q[2], 0, 0.85))
    if kind == "radial":
        if abs(q[2]) < 0.002: return im
        u, v, W, H = _grid(im)
        du, dv = u - q[0], v - q[1]
        r = np.sqrt(du * du + dv * dv) / (0.35 * max(q[3], 0.4))
        zoom = 1.0 + q[2] * 0.9 * np.exp(-r * r * 1.5)
        return _warp(im, (q[0] + du / np.maximum(zoom, 0.2)) * W,
                     (q[1] + dv / np.maximum(zoom, 0.2)) * H)
    if kind == "pulse":
        if abs(q[0] - 1) < 0.001: return im
        u, v, W, H = _grid(im)
        s = max(q[0], 0.5)
        return _warp(im, (0.5 + (u - 0.5) / s) * W, (0.5 + (v - 0.5) / s) * H)
    if kind == "stretch":
        if q[2] < 0.001: return im
        u, v, W, H = _grid(im)
        ang = q[3] * 2 * math.pi
        dx, dy = math.cos(ang), math.sin(ang)
        along = (u - q[0]) * dx + (v - q[1]) * dy
        disp = q[2] * along * np.abs(along)
        return _warp(im, (u - dx * disp) * W, (v - dy * disp) * H)
    if kind == "blur":
        if q[0] < 0.01 and q[2] < 0.0001: return im
        W, H = im.size
        ang = q[1] * 2 * math.pi
        step = (1.0 + 14.0 * q[0])
        dx, dy = math.cos(ang) * step, math.sin(ang) * step
        base = im
        if q[2] > 0.0001:
            frame = math.floor(t * 30.0)
            ox = (_hash(frame) - 0.5) * 2 * q[2] * W
            oy = (_hash(frame + 57.0) - 0.5) * 2 * q[2] * H
            base = im.transform(im.size, Image.AFFINE, (1, 0, -ox, 0, 1, -oy),
                                resample=Image.BILINEAR)
        arr = np.asarray(base).astype(np.float32)
        acc = arr * 0.30
        for k, wgt in ((1, .20), (-1, .20), (2, .10), (-2, .10),
                       (.5, .05), (-.5, .05)):
            shifted = base.transform(
                im.size, Image.AFFINE, (1, 0, -dx * k, 0, 1, -dy * k),
                resample=Image.BILINEAR)
            acc += np.asarray(shifted).astype(np.float32) * wgt
        blurred = Image.fromarray(np.clip(acc, 0, 255).astype(np.uint8), im.mode)
        return Image.blend(im, blurred, clamp(q[0] * 1.1, 0, 0.92))
    if kind == "swirl":
        if abs(q[0]) < 0.001: return im
        u, v, W, H = _grid(im)
        du, dv = u - 0.5, v - 0.5
        sigma = 0.30 * max(q[1], 0.4)
        ang = q[0] * np.exp(-(du * du + dv * dv) / (2 * sigma * sigma))
        ca, sa = np.cos(ang), np.sin(ang)
        return _warp(im, (0.5 + du * ca - dv * sa) * W,
                     (0.5 + du * sa + dv * ca) * H)
    if kind == "jitter":
        W, H = im.size
        frame = math.floor(t * max(q[1], 1.0))
        ox = (_hash(frame) - 0.5) * 2 * q[0] * W
        oy = (_hash(frame + 131.0) - 0.5) * 2 * q[0] * H
        return im.transform(im.size, Image.AFFINE, (1, 0, -ox, 0, 1, -oy),
                            resample=Image.BILINEAR)
    if kind == "ripple":
        if q[0] < 0.0001: return im
        u, v, W, H = _grid(im)
        du, dv = u - 0.5, v - 0.5
        r = np.sqrt(du * du + dv * dv)
        off = np.sin(r * 44.0 - t * q[1]) * q[0] * np.exp(-r * 1.6)
        denom = np.maximum(r, 0.001)
        return _warp(im, (u + du / denom * off) * W, (v + dv / denom * off) * H)
    if kind == "sharpen":
        k = clamp(q[0], 0, 1) * 0.8
        blur = im.filter(ImageFilter.GaussianBlur(radius=1))
        arr = np.asarray(im).astype(np.float32)
        out = arr + (arr - np.asarray(blur).astype(np.float32)) * k
        return Image.fromarray(np.clip(out, 0, 255).astype(np.uint8), im.mode)
    if kind == "chromatic":
        W, H = im.size
        frame = math.floor(t * (6.0 + 24.0 * q[3]))
        sx = (q[1] * 0.03 + 0.004 + 0.010 * q[0] +
              (_hash(frame) - 0.5) * 0.008 * q[3]) * W
        sy = q[2] * 0.03 * H
        arr = np.asarray(im).copy()
        for ch, (ox, oy) in ((0, (sx, sy)), (2, (-sx, -sy))):
            shifted = im.transform(im.size, Image.AFFINE,
                                   (1, 0, -ox, 0, 1, -oy),
                                   resample=Image.BILINEAR)
            arr[..., ch] = np.asarray(shifted)[..., ch]
        out = Image.fromarray(arr, im.mode)
        if q[0] > 0.01:
            blurred = out.filter(ImageFilter.GaussianBlur(
                radius=max(1, W * 0.006 * q[0])))
            out = Image.blend(out, blurred, clamp(q[0], 0, 0.8))
        return out
    if kind == "vignette":
        if q[0] < 0.01: return im
        u, v, W, H = _grid(im)
        d = np.sqrt((u - .5) ** 2 + (v - .5) ** 2)
        f = 1.0 - q[0] * np.clip((d - .45) / .5, 0, 1) ** 2 * 0.7
        arr = np.asarray(im).astype(np.float32)
        arr[..., :3] *= f[..., None]
        return Image.fromarray(np.clip(arr, 0, 255).astype(np.uint8), im.mode)
    return im

def raw_params(mat, seg, t_us):
    p = {}
    for a in mat.get("adjust_params") or []:
        name = a["name"].replace("effects_adjust_", "")
        p[name] = a["value"]
    rel = t_us - seg["target_timerange"]["start"]
    for c in seg.get("common_keyframes") or []:
        kf = KF(c.get("keyframe_list") or [])
        if kf.pts:
            name = c["property_type"].replace("effects_adjust_", "")
            p[name] = kf.at(rel, p.get(name, 0))
    return p

def labels(tid):
    """supported/unsupported per template, cermin parser Kotlin."""
    d, byid, slotmat = load(tid)
    supported, unsupported = [], []
    for tr in d["draft"]["tracks"]:
        if tr["type"] != "effect": continue
        for s in tr.get("segments") or []:
            k, m = byid.get(s["material_id"], ("?", {}))
            name = m.get("name", "efek")
            label = f"{name} (pendekatan)" if effect_kind(name) else f"efek {name}"
            lst = supported if effect_kind(name) else unsupported
            if label not in lst: lst.append(label)
    return supported, unsupported

def render(tid, t_s, W=360, effects=True, return_mask=False):
    """Render frame; mask non-foto opsional (1 = bukan foto slot)."""
    d, byid, slotmat = load(tid)
    cw, ch = d["meta"]["width"], d["meta"]["height"]
    H = round(W * ch / cw)
    t_us = int(t_s * 1e6)
    comp = Image.new("RGBA", (W, H), (0, 0, 0, 255))
    mask = np.ones((H, W), np.float32)  # latar = non-foto
    segs = []; eff_segs = {}; global_eff = []
    for ti, tr in enumerate(d["draft"]["tracks"]):
        for s in tr.get("segments") or []:
            if tr["type"] == "effect":
                eff_segs[s["material_id"]] = s
                mk, mat = byid.get(s["material_id"], ("?", {}))
                if mat.get("apply_target_type") == 2:
                    global_eff.append((s.get("render_index", 0), ti, s, mat))
            elif tr["type"] in ("video", "text", "sticker"):
                segs.append((ti, tr["type"], s))
    segs.sort(key=lambda x: (x[2].get("render_index", 0), x[0],
                             x[2]["target_timerange"]["start"]))
    for ti, typ, s in segs:
        tt = s["target_timerange"]
        if not (tt["start"] <= t_us < tt["start"] + tt["duration"]): continue
        if s.get("visible") is False: continue
        mk, mat = byid.get(s["material_id"], ("?", {}))
        rel = t_us - tt["start"]
        kfs = {c["property_type"]: KF(c.get("keyframe_list") or [])
               for c in s.get("common_keyframes") or []}
        clip = s.get("clip") or {}
        alpha = kfs["KFTypeAlpha"].at(rel, clip.get("alpha", 1)) \
            if "KFTypeAlpha" in kfs and kfs["KFTypeAlpha"].pts else clip.get("alpha", 1)
        if alpha <= 0.003: continue
        is_slot = s["material_id"] in slotmat
        if typ == "text" or mk == "texts":
            layer = _text_layer(mat, W, H, clip)
            if layer is None: continue
        else:
            src = s.get("source_timerange") or {}
            src_t = (src.get("start", 0) + rel * (s.get("speed") or 1)) / 1e6
            im = segment_image(tid, mat, src_t)
            if im is None: continue
            layer = cover_resize(im, W, H, mat.get("crop"))
        blend = None
        for e in s.get("extra_material_refs") or []:
            ek, em = byid.get(e, ("?", {}))
            if ek == "chromas":
                layer = chroma(layer, em.get("color", "#000000FF"),
                               em.get("intensity_value", 0.2))
            elif ek in ("masks", "common_mask"):
                layer = mask_line(layer, em.get("config") or {})
            elif ek == "effects" and em.get("type") == "mix_mode":
                blend = em.get("name")
            elif ek == "video_effects" and effects:
                eseg = eff_segs.get(e)
                if eseg:
                    ett = eseg["target_timerange"]
                    if ett["start"] <= t_us < ett["start"] + ett["duration"]:
                        layer = apply_effect(
                            layer, em.get("name"),
                            raw_params(em, eseg, t_us), t_s)
        tr_ = clip.get("transform") or {}
        px = kfs["KFTypePositionX"].at(rel, tr_.get("x", 0)) \
            if "KFTypePositionX" in kfs and kfs["KFTypePositionX"].pts else tr_.get("x", 0)
        py = kfs["KFTypePositionY"].at(rel, tr_.get("y", 0)) \
            if "KFTypePositionY" in kfs and kfs["KFTypePositionY"].pts else tr_.get("y", 0)
        sc = clip.get("scale") or {}
        sx = kfs["KFTypeScaleX"].at(rel, sc.get("x", 1)) \
            if "KFTypeScaleX" in kfs and kfs["KFTypeScaleX"].varies() else sc.get("x", 1)
        sy = kfs["KFTypeScaleY"].at(rel, sc.get("y", 1)) \
            if "KFTypeScaleY" in kfs and kfs["KFTypeScaleY"].varies() else sc.get("y", 1)
        rot = kfs["KFTypeRotation"].at(rel, clip.get("rotation", 0)) \
            if "KFTypeRotation" in kfs and kfs["KFTypeRotation"].pts else clip.get("rotation", 0)
        flip = clip.get("flip") or {}
        if flip.get("horizontal"): layer = layer.transpose(Image.FLIP_LEFT_RIGHT)
        if flip.get("vertical"): layer = layer.transpose(Image.FLIP_TOP_BOTTOM)
        if typ != "text" and (abs(sx - 1) > 0.001 or abs(sy - 1) > 0.001):
            nw, nh = max(2, round(W * sx)), max(2, round(H * sy))
            layer = layer.resize((nw, nh), Image.LANCZOS)
        if rot:
            layer = layer.rotate(-rot, resample=Image.BILINEAR, expand=True)
        cx = W / 2 + px * W / 2
        cy = H / 2 + py * H / 2
        x = round(cx - layer.width / 2); y = round(cy - layer.height / 2)
        if alpha < 1:
            a = layer.split()[3].point(lambda v: int(v * alpha))
            layer.putalpha(a)
        # mask non-foto: slot menutup mask, overlay menambah mask
        top = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        top.alpha_composite(layer, (x, y))
        ta = np.asarray(top)[..., 3].astype(np.float32) / 255.0
        if blend in ("Filter", "Percerah", "Menerangkan"):
            # Blend screen/lighten hanya menutup di piksel terang
            # (mis. teks putih di video overlay hitam).
            lum = np.asarray(top)[..., :3].astype(np.float32).mean(axis=2) / 255.0
            eff = ta * lum
        elif blend == "Geser":
            lum = np.asarray(top)[..., :3].astype(np.float32).mean(axis=2) / 255.0
            eff = ta * (1 - lum)
        elif blend == "Overlay":
            lum = np.asarray(top)[..., :3].astype(np.float32).mean(axis=2) / 255.0
            eff = ta * np.abs(lum - 0.5) * 2
        else:
            eff = ta
        if is_slot:
            mask = mask * (1 - eff)
        else:
            mask = np.maximum(mask, eff)
        if blend in ("Filter", "Percerah", "Geser", "Overlay", "Menerangkan"):
            base = np.asarray(comp).astype(np.float32)
            ta3 = np.asarray(top).astype(np.float32)
            if blend in ("Filter", "Menerangkan"):
                out = 255 - (255 - base[..., :3]) * (255 - ta3[..., :3]) / 255
            elif blend == "Percerah":
                out = np.maximum(base[..., :3], ta3[..., :3])
            elif blend == "Overlay":
                b = base[..., :3] / 255; tcol = ta3[..., :3] / 255
                out = np.where(b < .5, 2 * b * tcol,
                               1 - 2 * (1 - b) * (1 - tcol)) * 255
            else:
                out = base[..., :3] * ta3[..., :3] / 255
            m = ta[..., None]
            comp = Image.fromarray(
                np.dstack([base[..., :3] * (1 - m) + out * m,
                           np.full((H, W, 1), 255, np.float32)]).astype(np.uint8),
                "RGBA")
        else:
            comp.alpha_composite(layer, (x, y))
    if effects:
        for ri, ti, s, mat in sorted(global_eff, key=lambda z: (z[0], z[1])):
            tt = s["target_timerange"]
            if tt["start"] <= t_us < tt["start"] + tt["duration"]:
                comp = apply_effect(comp, mat.get("name"),
                                    raw_params(mat, s, t_us), t_s)
                mask_im = Image.fromarray(
                    (mask * 255).astype(np.uint8), "L").convert("RGBA")
                mask_im = apply_effect(mask_im, mat.get("name"),
                                       raw_params(mat, s, t_us), t_s)
                mask = np.asarray(mask_im)[..., 0].astype(np.float32) / 255.0
    out = comp.convert("RGB")
    if return_mask:
        return out, mask
    return out

def _text_layer(mat, W, H, clip):
    text = ""
    content = mat.get("content", "")
    if content:
        try:
            text = json.loads(content).get("text", "")
        except Exception:
            text = content
    if not text:
        text = mat.get("text", "")
    if not text:
        return None
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    dr = ImageDraw.Draw(layer)
    tr_ = (clip or {}).get("transform") or {}
    cx = (0.5 + tr_.get("x", 0) / 2) * W
    cy = (0.5 + tr_.get("y", 0) / 2) * H
    dr.multiline_text((cx, cy), text, fill=(255, 255, 255, 255),
                      anchor="mm", align="center")
    return layer

def preview_frame(tid, t_s, W=360):
    os.makedirs("/tmp/mk63cc-vf", exist_ok=True)
    out = f"/tmp/mk63cc-vf/pf_{tid}_{t_s}.png"
    subprocess.run(["ffmpeg", "-v", "error", "-ss", str(t_s), "-i",
                    f"{BASE}/preview/{tid}.mp4", "-frames:v", "1", out, "-y"],
                   check=False)
    im = Image.open(out).convert("RGB")
    return im.resize((W, round(W * im.height / im.width)), Image.LANCZOS)

def mae(a, b):
    if a.size != b.size: b = b.resize(a.size, Image.LANCZOS)
    return float(np.abs(np.asarray(a, np.float32) -
                        np.asarray(b, np.float32)).mean())

def mae_nonphoto(ref, mine, mask):
    """MAE hanya wilayah non-foto (overlay/teks/latar yang sama)."""
    if ref.size != mine.size:
        mine = mine.resize(ref.size, Image.LANCZOS)
    if mask.shape != (ref.height, ref.width):
        mask = np.asarray(Image.fromarray(
            (mask * 255).astype(np.uint8)).resize(ref.size)) / 255.0
    sel = mask > 0.7
    frac = float(sel.mean())
    if sel.sum() < 50:
        return None, frac
    diff = np.abs(np.asarray(ref, np.float32) - np.asarray(mine, np.float32))
    return float(diff[sel].mean()), frac

def symmetry(im):
    """Skor simetri kiri-kanan & atas-bawah (0..1, tanda tangan cermin)."""
    a = np.asarray(im.convert("L"), np.float32) / 255.0
    lr = 1 - np.abs(a - a[:, ::-1]).mean()
    tb = 1 - np.abs(a - a[::-1, :]).mean()
    return round(float(lr), 3), round(float(tb), 3)

def gradient_energy(im):
    a = np.asarray(im.convert("L"), np.float32)
    return round(float(np.abs(np.diff(a, axis=1)).mean() +
                       np.abs(np.diff(a, axis=0)).mean()), 2)

# ---------- fetch ----------
def _get(url, dest):
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        return True
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    part = dest + ".part"
    for _ in range(2):
        r = subprocess.run(
            ["curl", "-sL", "--fail", "--max-time", "120",
             "--speed-limit", "2048", "--speed-time", "25",
             "-A", "MeowkitApp/0.6.2 (Android)", url, "-o", part],
            capture_output=True, timeout=150)
        if r.returncode == 0 and os.path.exists(part) and \
                os.path.getsize(part) > 0:
            os.rename(part, dest); return True
    if os.path.exists(part): os.remove(part)
    print("FAIL", url)
    return False

def fetch_all(ids=None):
    from concurrent.futures import ThreadPoolExecutor
    ids = ids or CAPCUT_IDS
    def fetch_tpl(tid):
        if not _get(f"{API}/api/t/{tid}/job", f"{BASE}/jobs/{tid}.json"):
            return f"{tid} job gagal"
        d = json.load(open(f"{BASE}/jobs/{tid}.json"))
        tasks = [(f"{API}/api/t/{tid}/preview", f"{BASE}/preview/{tid}.mp4")]
        kinds = ("videos", "images", "stickers") + \
            (("audios",) if tid in MAIN_IDS else ())
        for kind in kinds:
            for m in d["draft"]["materials"].get(kind) or []:
                ext = os.path.splitext(m.get("path", ""))[1].lower() or ".bin"
                tasks.append((f"{API}/api/t/{tid}/media/{m['id']}",
                              f"{BASE}/media/{tid}/{m['id']}{ext}"))
        with ThreadPoolExecutor(max_workers=4) as ex:
            res = list(ex.map(lambda t: _get(*t), tasks))
        return f"{tid} {d['meta']['title'][:34]} {sum(res)}/{len(tasks)}"
    with ThreadPoolExecutor(max_workers=3) as ex:
        for line in ex.map(fetch_tpl, ids):
            print(line, flush=True)

# ---------- audio simulasi ----------
def audio_specs(tid):
    """Cermin parseAudioSegment + mergeCapCutAudio Kotlin."""
    d, byid, slotmat = load(tid)
    specs = []
    for tr in d["draft"]["tracks"]:
        if tr["type"] != "audio": continue
        for s in tr.get("segments") or []:
            tt = s["target_timerange"]
            specs.append({
                "id": s["material_id"], "start": tt["start"] / 1e6,
                "dur": tt["duration"] / 1e6,
                "src": (s.get("source_timerange") or {}).get("start", 0) / 1e6,
                "volume": s.get("volume", 1.0),
                "speed": s.get("speed") or 1.0})
    audible = sorted([s for s in specs
                      if s["volume"] > 0.001 and s["dur"] > 0.001],
                     key=lambda s: s["start"])
    merged = []
    for spec in audible:
        last = merged[-1] if merged else None
        if last and last["id"] == spec["id"] and \
                abs(last["volume"] - spec["volume"]) < 0.001 and \
                abs(last["speed"] - spec["speed"]) < 0.001 and \
                abs(last["start"] + last["dur"] - spec["start"]) < 0.02 and \
                abs(last["src"] + last["dur"] * last["speed"] -
                    spec["src"]) < 0.02:
            last["dur"] += spec["dur"]
        else:
            merged.append(dict(spec))
    return specs, merged

def check_audio(tid):
    d, byid, slotmat = load(tid)
    dur = d["meta"]["duration_s"]
    specs, merged = audio_specs(tid)
    inputs = []; filters = []
    for i, spec in enumerate(merged):
        mk, mat = byid.get(spec["id"], ("?", {}))
        path = media_path(tid, mat)
        if not path:
            return {"id": tid, "error": f"media audio {spec['id']} tidak ada"}
        inputs += ["-i", path]
        delay = int(spec["start"] * 1000)
        filters.append(
            f"[{i}:a]atrim=start={spec['src']}:duration={spec['dur'] * spec['speed']},"
            f"asetpts=PTS-STARTPTS,atempo={spec['speed']},"
            f"volume={spec['volume']},adelay={delay}|{delay}[a{i}]")
    out = f"/tmp/mk63cc-vf/audio_{tid}.m4a"
    fc = ";".join(filters) + ";" + \
        "".join(f"[a{i}]" for i in range(len(merged))) + \
        f"amix=inputs={len(merged)}:duration=longest:normalize=0," \
        f"atrim=0:{dur},aresample=44100[aout]"
    r = subprocess.run(["ffmpeg", "-v", "error", "-y"] + inputs +
                       ["-filter_complex", fc, "-map", "[aout]",
                        "-c:a", "aac", "-b:a", "128k", out],
                       capture_output=True, text=True)
    if r.returncode != 0:
        return {"id": tid, "error": r.stderr[-300:]}
    probe = subprocess.run(
        ["ffprobe", "-v", "error", "-show_entries",
         "stream=codec_name,duration", "-of", "json", out],
        capture_output=True, text=True)
    streams = json.loads(probe.stdout).get("streams", [])
    vol = subprocess.run(["ffmpeg", "-i", out, "-af", "volumedetect",
                          "-f", "null", "-"], capture_output=True, text=True)
    mean_vol = [ln.strip() for ln in vol.stderr.splitlines()
                if "mean_volume" in ln]
    return {"id": tid, "segments": len(specs), "merged": len(merged),
            "template_dur_s": round(dur, 2),
            "streams": streams, "mean_volume": mean_vol}

# ---------- main ----------
def main():
    os.makedirs(OUT, exist_ok=True)
    report = {}
    for tid in CAPCUT_IDS:
        if not os.path.exists(f"{BASE}/jobs/{tid}.json"):
            print(tid, "cache kosong, jalankan --fetch dulu"); continue
        d, byid, slotmat = load(tid)
        dur = d["meta"]["duration_s"]
        times = [round(dur * f, 2) for f in (0.08, 0.25, 0.45, 0.65, 0.85)]
        rows = []; cells = []
        for t in times:
            ref = preview_frame(tid, t)
            mine, mask = render(tid, t, return_mask=True)
            m_all = mae(ref, mine)
            m_np, frac = mae_nonphoto(ref, mine, mask)
            rows.append({
                "t": t, "mae_all_photo_diff": round(m_all, 2),
                "mae_nonphoto": None if m_np is None else round(m_np, 2),
                "nonphoto_frac": round(frac, 3),
                "sym_ref": symmetry(ref), "sym_ours": symmetry(mine),
                "grad_ref": gradient_energy(ref),
                "grad_ours": gradient_energy(mine)})
            lab = Image.new("RGB", (ref.width * 2, ref.height + 22),
                            (20, 20, 20))
            lab.paste(ref, (0, 22)); lab.paste(mine.resize(ref.size),
                                               (ref.width, 22))
            np_txt = "n/a" if m_np is None else f"{m_np:.2f}"
            ImageDraw.Draw(lab).text(
                (6, 5),
                f"{tid} t={t}s kiri=templateviral kanan=Meowkit "
                f"MAE-nonfoto={np_txt} ({frac:.0%}) MAE-total={m_all:.1f}",
                fill=(255, 255, 0))
            cells.append(lab)
        W = max(c.width for c in cells); H = sum(c.height for c in cells)
        sheet = Image.new("RGB", (W, H), (0, 0, 0)); y = 0
        for c in cells:
            sheet.paste(c, (0, y)); y += c.height
        sheet.save(f"{OUT}/capcut-{tid}.jpg", quality=85)
        sup, unsup = labels(tid)
        report[tid] = {"title": d["meta"]["title"], "rows": rows,
                       "supported": sup, "unsupported": unsup}
        np_vals = [r["mae_nonphoto"] for r in rows
                   if r["mae_nonphoto"] is not None]
        print(tid, d["meta"]["title"][:30],
              "MAE-nonfoto", np_vals,
              "unsupported", unsup)
    json.dump(report, open(f"{OUT}/capcut-report.json", "w"),
              indent=1, ensure_ascii=False)
    with open(f"{OUT}/capcut-report.md", "w") as f:
        f.write("# Harness CapCut — MAE wilayah non-foto\n\n")
        f.write("Foto slot draft adalah foto grup pengganti, preview "
                "foto asli kreator: MAE total didominasi beda foto "
                "dan bukan bukti kesetiaan. MAE-nonfoto hanya wilayah "
                "overlay/teks/latar yang sama di kedua sisi.\n\n")
        f.write("| id | judul | MAE-nonfoto per timestamp | "
                "belum ditiru (label Detail) |\n|---|---|---|---|\n")
        for tid, r in report.items():
            vals = ", ".join(
                "n/a" if row["mae_nonphoto"] is None
                else f"{row['mae_nonphoto']:.1f}@{row['t']}s"
                for row in r["rows"])
            f.write(f"| {tid} | {r['title']} | {vals} | "
                    f"{'; '.join(r['unsupported']) or '-'} |\n")

if __name__ == "__main__":
    if "--fetch" in sys.argv:
        fetch_all()
    elif "--audio" in sys.argv:
        for tid in MAIN_IDS:
            print(json.dumps(check_audio(tid), ensure_ascii=False))
    else:
        main()
