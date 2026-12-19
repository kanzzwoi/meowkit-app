#!/usr/bin/env python3
"""Harness CapCut Meowkit v0.6.2 (script riset sendiri, bukan kode repo).

Merender frame dari draft CapCut job templateviral dengan logika yang sama
seperti yang direncanakan untuk CapCutPlan/GlRenderer Kotlin:
- urutan layer: render_index menaik, lalu indeks track
- geometri: media cover-fit canvas pada scale=1, transform dalam satuan
  setengah canvas (x=2 -> geser selebar canvas), y positif ke bawah
- keyframe alpha/position/scale/rotation dengan easing Line/CurveInOut/
  CurveOut/CurveIn (bezier kontrol bila masuk akal, selain itu preset)
- overlay foto/video bawaan, chroma key, mask garis, blend screen/lighten
- efek dominan pendekatan: mirror-tile (Pantulan/Cermin), radial zoom
  (Kaca pembesar/Lensa), jitter (Guncang/Ritme), blur miring, riak,
  peregangan piksel, ruang berputar, pulse
Bandingkan lawan frame preview templateviral pada timestamp sama.
"""
import json, math, os, subprocess, sys
import numpy as np
from PIL import Image, ImageDraw, ImageFilter

BASE = os.environ.get("CAPCUT_CACHE", "cache-capcut")
OUT = os.environ.get("CAPCUT_OUT", "results/capcut")
os.makedirs(OUT, exist_ok=True)

def ease(curve, f, lc=None, rc=None):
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
        # easeOutBounce standar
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
    out = f"/tmp/mk62/vf_{abs(hash(key))}.png"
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
    # jarak bertanda dari garis mask (normal = arah rotasi)
    dist = (xx - cx) * math.sin(rot) - (yy - cy) * math.cos(rot)
    h = cfg.get("height", 0.5) * H
    feather = max(1.0, cfg.get("feather", 0) * H)
    alpha = np.clip((h / 2 - np.abs(dist)) / feather + 0.5, 0, 1)
    if cfg.get("invert"): alpha = 1 - alpha
    arr[..., 3] *= alpha
    return Image.fromarray(arr.astype(np.uint8), "RGBA")

# ---------- efek pendekatan (numpy, tulisan sendiri) ----------
def fx_mirror(im, p, t):
    arr = np.asarray(im).astype(np.float32); H, W = arr.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    cx = p.get("effects_adjust_horizontal_shift", 0.5) * W
    cy = p.get("effects_adjust_vertical_shift", 0.5) * H
    # lipat koordinat di sekitar pusat (tile cermin 2x2)
    sx = cx - np.abs(xx - cx) * (1 if True else 1)
    sx = np.where(xx < cx, xx, 2 * cx - xx)
    sy = np.where(yy < cy, yy, 2 * cy - yy)
    sx = np.clip(sx, 0, W - 1).astype(int); sy = np.clip(sy, 0, H - 1).astype(int)
    mirrored = arr[sy, sx]
    # rotate = progres animasi pantulan (0 = belum, 1 = penuh; bukti 267 t10
    # rotate=0 dan preview tanpa cermin, 166 rotate=1 saat beat).
    k = 0.28
    return Image.fromarray((arr * (1 - k) + mirrored * k).astype(np.uint8), "RGBA")

def fx_flip(im, p, t):
    return im.transpose(Image.FLIP_LEFT_RIGHT)

def fx_radial(im, p, t):
    arr = np.asarray(im).astype(np.float32); H, W = arr.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    cx = p.get("effects_adjust_horizontal_shift", 0.5) * W
    cy = p.get("effects_adjust_vertical_shift", 0.5) * H
    inten = p.get("effects_adjust_intensity", 0)
    size = max(0.2, p.get("effects_adjust_size", 1))
    dx, dy = xx - cx, yy - cy
    r = np.sqrt(dx * dx + dy * dy) / (0.5 * max(W, H) * size)
    zoom = 1.0 + inten * 1.3 * np.exp(-r * r * 2.0)
    sx = np.clip(cx + dx / zoom, 0, W - 1).astype(int)
    sy = np.clip(cy + dy / zoom, 0, H - 1).astype(int)
    return Image.fromarray(arr[sy, sx].astype(np.uint8), "RGBA")

def fx_jitter(im, p, t, amp=0.012):
    W, H = im.size
    dx = int(math.sin(t * 47.0) * amp * W); dy = int(math.cos(t * 39.0) * amp * H)
    return im.transform(im.size, Image.AFFINE, (1, 0, -dx, 0, 1, -dy),
                        resample=Image.BILINEAR)

def fx_blur_dir(im, p, t):
    # Kabur miring: blur + geser diagonal kecil
    b = min(1.0, abs(p.get("effects_adjust_blur", 0.3)))
    if b < 0.01: return im
    blurred = im.filter(ImageFilter.GaussianBlur(radius=max(1, im.width * 0.010 * b)))
    return Image.blend(im, blurred, min(0.85, b + 0.25))

def fx_ripple(im, p, t):
    arr = np.asarray(im).astype(np.float32); H, W = arr.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    cx, cy = W / 2, H / 2
    dx, dy = xx - cx, yy - cy
    r = np.sqrt(dx * dx + dy * dy)
    amp = 0.010 * W * min(1.0, abs(p.get("effects_adjust_intensity", 0)) * 3 + abs(p.get("effects_adjust_distortion", 0)))
    off = np.sin(r / (0.05 * W) - t * 9.0) * amp * np.exp(-r / (0.7 * W))
    sx = np.clip(xx + dx / np.maximum(r, 1) * off, 0, W - 1).astype(int)
    sy = np.clip(yy + dy / np.maximum(r, 1) * off, 0, H - 1).astype(int)
    return Image.fromarray(arr[sy, sx].astype(np.uint8), "RGBA")

def fx_pixel_stretch(im, p, t):
    arr = np.asarray(im).astype(np.float32); H, W = arr.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    hs = p.get("effects_adjust_horizontal_shift", 0)
    vs = p.get("effects_adjust_vertical_shift", 0)
    # rentangkan piksel dari tepi yang ditunjuk shift (0=kiri/atas,1=kanan/bawah)
    edge_x = hs * (W - 1); edge_y = vs * (H - 1)
    k = min(0.8, abs(p.get("effects_adjust_distortion", 0)) * 0.14)
    sx = np.clip(xx + (edge_x - xx) * k * np.abs(xx - edge_x) / W, 0, W - 1).astype(int)
    sy = np.clip(yy + (edge_y - yy) * k * np.abs(yy - edge_y) / H, 0, H - 1).astype(int)
    return Image.fromarray(arr[sy, sx].astype(np.uint8), "RGBA")

def fx_spin(im, p, t):
    # Ruang berputar: pusaran halus di pusat (pendekatan).
    if abs(p.get("effects_adjust_distortion", 0)) < 0.01:
        return im
    arr = np.asarray(im).astype(np.float32); H, W = arr.shape[:2]
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    cx, cy = W / 2, H / 2
    dx, dy = (xx - cx) / W, (yy - cy) / H
    r2 = dx * dx + dy * dy
    ang = (p.get("effects_adjust_rotate", 0.5) - 0.5) * 1.6 * np.exp(-r2 * 6.0)
    cos_a, sin_a = np.cos(ang), np.sin(ang)
    sx = np.clip(cx + (dx * cos_a - dy * sin_a) * W, 0, W - 1).astype(int)
    sy = np.clip(cy + (dx * sin_a + dy * cos_a) * H, 0, H - 1).astype(int)
    return Image.fromarray(arr[sy, sx].astype(np.uint8), "RGBA")

def fx_pulse(im, p, t):
    s = 1.0 + 0.045 * abs(math.sin(t * 6.2831 * 1.4))
    W, H = im.size
    big = im.resize((round(W * s), round(H * s)), Image.LANCZOS)
    x = (big.width - W) // 2; y = (big.height - H) // 2
    return big.crop((x, y, x + W, y + H))

EFFECTS = {
    "Pantulan Segala Arah": fx_mirror, "Cermin": fx_flip,
    "Kaca pembesar": fx_radial, "Lensa Pembesar": fx_radial,
    "Guncang": fx_jitter, "Ritme Layar": fx_pulse,
    "Kabur Miring": fx_blur_dir, "Riak": fx_ripple,
    "Peregangan Piksel": fx_pixel_stretch, "Ruang berputar": fx_spin,
    "Jitter Blur": fx_blur_dir,
}

def effect_params(mat, seg, t_us):
    p = {a["name"]: a["value"] for a in mat.get("adjust_params") or []}
    rel = t_us - seg["target_timerange"]["start"]
    for c in seg.get("common_keyframes") or []:
        kf = KF(c.get("keyframe_list") or [])
        if kf.pts: p[c["property_type"]] = kf.at(rel, p.get(c["property_type"], 0))
    return p

def render(tid, t_s, W=360, effects=True, order="ri", fit="cover", y_sign=1):
    d, byid, slotmat = load(tid)
    cw, ch = d["meta"]["width"], d["meta"]["height"]
    H = round(W * ch / cw)
    t_us = int(t_s * 1e6)
    comp = Image.new("RGBA", (W, H), (0, 0, 0, 255))
    segs = []
    eff_segs = {}   # material_id -> segment (untuk efek terikat klip)
    global_eff = []
    for ti, tr in enumerate(d["draft"]["tracks"]):
        for s in tr.get("segments") or []:
            if tr["type"] == "effect":
                eff_segs[s["material_id"]] = s
                mk, mat = byid.get(s["material_id"], ("?", {}))
                if mat.get("apply_target_type") == 2:
                    global_eff.append((s.get("render_index", 0), ti, s, mat))
            elif tr["type"] in ("video", "text", "sticker"):
                segs.append((ti, tr["type"], s))
    if order == "ri":
        segs.sort(key=lambda x: (x[2].get("render_index", 0), x[0],
                                 x[2]["target_timerange"]["start"]))
    else:
        segs.sort(key=lambda x: (x[0], x[2]["target_timerange"]["start"]))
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
        src = s.get("source_timerange") or {}
        src_t = (src.get("start", 0) + rel * (s.get("speed") or 1)) / 1e6
        if typ == "text":
            continue
        im = segment_image(tid, mat, src_t)
        if im is None: continue
        if fit == "cover":
            layer = cover_resize(im, W, H, mat.get("crop"))
        else:
            layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
            sc = min(W / im.width, H / im.height)
            r = im.resize((round(im.width * sc), round(im.height * sc)), Image.LANCZOS)
            layer.alpha_composite(r, ((W - r.width) // 2, (H - r.height) // 2))
        # extras: chroma, mask, blend, efek terikat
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
                fn = EFFECTS.get(em.get("name"))
                eseg = eff_segs.get(e)
                if fn and eseg:
                    ett = eseg["target_timerange"]
                    if ett["start"] <= t_us < ett["start"] + ett["duration"]:
                        layer = fn(layer, effect_params(em, eseg, t_us), t_s)
        # transform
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
        if abs(sx - 1) > 0.001 or abs(sy - 1) > 0.001:
            nw, nh = max(2, round(W * sx)), max(2, round(H * sy))
            layer = layer.resize((nw, nh), Image.LANCZOS)
        if rot:
            layer = layer.rotate(-rot, resample=Image.BILINEAR, expand=True)
        cx = W / 2 + px * W / 2
        cy = H / 2 + y_sign * py * H / 2
        x = round(cx - layer.width / 2); y = round(cy - layer.height / 2)
        if alpha < 1:
            a = layer.split()[3].point(lambda v: int(v * alpha))
            layer.putalpha(a)
        if blend in ("Filter", "Percerah", "Geser"):
            base = np.asarray(comp).astype(np.float32)
            top = Image.new("RGBA", (W, H), (0, 0, 0, 0))
            top.alpha_composite(layer, (x, y))
            ta = np.asarray(top).astype(np.float32)
            if blend == "Filter":  # screen
                out = 255 - (255 - base[..., :3]) * (255 - ta[..., :3]) / 255
            elif blend == "Percerah":  # lighten
                out = np.maximum(base[..., :3], ta[..., :3])
            else:  # Geser: multiply pendekatan (overlay putih = netral, bukti 22)
                out = base[..., :3] * ta[..., :3] / 255
            m = (ta[..., 3:4] / 255)
            comp = Image.fromarray(
                np.dstack([base[..., :3] * (1 - m) + out * m,
                           np.full((H, W, 1), 255, np.float32)]).astype(np.uint8), "RGBA")
        else:
            comp.alpha_composite(layer, (x, y))
    if effects:
        for ri, ti, s, mat in sorted(global_eff):
            tt = s["target_timerange"]
            if tt["start"] <= t_us < tt["start"] + tt["duration"]:
                fn = EFFECTS.get(mat.get("name"))
                if fn:
                    comp = fn(comp, effect_params(mat, s, t_us), t_s)
    return comp.convert("RGB")

def preview_frame(tid, t_s, W=360):
    out = f"/tmp/mk62/pf_{tid}_{t_s}.png"
    subprocess.run(["ffmpeg", "-v", "error", "-ss", str(t_s), "-i",
                    f"{BASE}/preview/{tid}.mp4", "-frames:v", "1", out, "-y"],
                   check=False)
    im = Image.open(out).convert("RGB")
    return im.resize((W, round(W * im.height / im.width)), Image.LANCZOS)

def mae(a, b):
    if a.size != b.size: b = b.resize(a.size, Image.LANCZOS)
    return float(np.abs(np.asarray(a, np.float32) - np.asarray(b, np.float32)).mean())

if __name__ == "__main__":
    tests = {166: [3.0, 8.0, 15.9, 17.8, 20.0, 23.5],
             267: [2.0, 5.5, 10.0, 18.0, 27.0, 36.0],
             202: [2.0, 6.0, 13.5, 16.5, 19.5],
             22: [1.0, 5.0, 10.0, 15.0],
             9124: [2.0, 6.0, 10.0, 12.5],
             14: [1.5, 4.0, 7.0, 9.0, 11.5]}
    report = {}
    for tid, times in tests.items():
        rows = []
        cells = []
        for t in times:
            ref = preview_frame(tid, t)
            mine = render(tid, t)
            m = mae(ref, mine)
            rows.append((t, round(m, 2)))
            lab = Image.new("RGB", (ref.width * 2, ref.height + 22), (20, 20, 20))
            lab.paste(ref, (0, 22)); lab.paste(mine.resize(ref.size), (ref.width, 22))
            dr = ImageDraw.Draw(lab)
            dr.text((6, 5), f"{tid} t={t}s kiri=templateviral kanan=Meowkit MAE={m:.2f}",
                    fill=(255, 255, 0))
            cells.append(lab)
        W = max(c.width for c in cells); H = sum(c.height for c in cells)
        sheet = Image.new("RGB", (W, H), (0, 0, 0)); y = 0
        for c in cells: sheet.paste(c, (0, y)); y += c.height
        sheet.save(f"{OUT}/capcut-{tid}.jpg", quality=88)
        report[tid] = rows
        print(tid, rows, "avg", round(sum(r[1] for r in rows) / len(rows), 2))
    json.dump(report, open(f"{OUT}/capcut-report.json", "w"), indent=1)
