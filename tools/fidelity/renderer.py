#!/usr/bin/env python3
"""Simulasi setia jalur renderer aplikasi untuk harness fidelity.

Cermin TemplateJob.kt (parser, termasuk yang dibuang) + GlRenderer.kt
(GlEngine) v0.5.2, dijalankan di GL desktop (llvmpipe) dengan shader
.frag asli template yang diunduh runtime — sama seperti aplikasi.
Konten layer diraster numpy premultiplied setara Canvas Android.

opts (default = perilaku v0.5.2):
  pixel_params: 'v052' | 'none' | 'fixed'
  screen_size:  'output' | 'scene'
  prelude_scale: True | False
  tex_size:     'target' | 'output'
  held:         'ignore' | 'uv' | 'quad'
  ma:           False | True   (parts.ma + drawToLayer whitelist)
  z_float:      False | True
  extra_shapes: False | True   (poly/sdf/drawing/video-poster)
  copies:       False | True
  clips:        False | True
"""
import json
import math
import os

import numpy as np
from OpenGL import GL as gl
from PIL import Image, ImageDraw, ImageFont

PRELUDE_TYPES = {
    "acScreenSize": "vec2", "acProjectSize": "vec2", "acPreviewSize": "vec2",
    "acLayerScale": "vec2", "acLayerCenter": "vec2",
    "acLayerCenterNorm": "vec2", "acLayerPivot": "vec2",
    "acLayerSize": "vec2", "acLayerSizeNorm": "vec2", "acVelocity": "vec2",
    "acAngularVelocity": "float", "acScaleVelocity": "float",
    "acTime": "float", "acStartTime": "float", "acEndTime": "float",
    "acScreenToLayer": "mat4", "acLayerToScreen": "mat4",
    "drawToLayer": "mat4",
}
KNOWN_SHAPES = {".rect", ".roundrect", ".circle"}
PIXEL_PARAMS_V052 = {"sigma", "sdx", "sdy", "offset", "offset1", "offset2",
                     "offset3", "offset4", "lightDir", "thickness"}
# Terbukti dari shader: offset1-4 dibagi 500, offs/1000, m2/100
# (ternormalisasi, jangan diskalakan). Piksel scene asli: sigma/sdx/sdy
# blur shadow, thickness/lightDir flip3.
PIXEL_PARAMS_FIXED = {"sigma", "sdx", "sdy", "thickness", "lightDir"}
PIXEL_PARAMS_SIGMA = {"sigma", "sdx", "sdy"}

DEFAULT_OPTS = {
    "pixel_params": "v052", "screen_size": "output", "prelude_scale": True,
    "tex_size": "target", "held": "ignore", "ma": False, "z_float": False,
    "extra_shapes": False, "copies": False, "clips": False,
    "matrix_top": False, "prelude_yflip": False, "flip_pipeline": False,
}


def param_components(type_):
    return {"vec2": 2, "vec3": 3, "vec4": 4, "color": 4,
            "mat4": 16}.get(str(type_).lower(), 1)


class ParamValue:
    __slots__ = ("type", "components", "const", "track")

    def __init__(self, type_, components, const, track):
        self.type = type_
        self.components = components
        self.const = const
        self.track = track

    def at(self, rel_frame, tracks):
        out = np.zeros(self.components, dtype=np.float32)
        if self.track and tracks is not None and len(tracks):
            t, s = self.track
            idx = t + max(0, rel_frame) * s
            idx = min(idx, max(0, len(tracks) - s))
            out[:] = tracks[idx:idx + self.components]
            return out
        if self.const is not None:
            out[:len(self.const)] = self.const
        return out

    def scalar(self, rel_frame, tracks):
        return float(self.at(rel_frame, tracks)[0])


def parse_param_value(type_, raw):
    components = param_components(type_)
    if raw is None:
        return None
    if isinstance(raw, dict):
        if "t" not in raw:
            return None
        stride = max(1, raw.get("s") or components)
        return ParamValue(type_, min(components, stride), None,
                          (raw.get("t") or 0, stride))
    if isinstance(raw, list):
        v = np.zeros(components, dtype=np.float32)
        for i in range(min(components, len(raw))):
            v[i] = raw[i] or 0
        return ParamValue(type_, components, v, None)
    if isinstance(raw, bool) or isinstance(raw, (int, float)):
        v = np.zeros(components, dtype=np.float32)
        v[0] = 1.0 if raw is True else 0.0 if raw is False else raw
        return ParamValue(type_, components, v, None)
    return None


def affine_from_matrix16(m):
    if m is None or len(m) < 8:
        return (1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
    a, b, tx, c, d, ty = m[0], m[1], m[3], m[4], m[5], m[7]
    return (float(a), float(-b), float(tx + b),
            float(-c), float(d), float(1 - ty - d))


def color_rgba(arr):
    if not arr or len(arr) < 3:
        return None
    ch = lambda i: int(round(min(1.0, max(0.0, arr[i] or 0)) * 255))
    a = min(1.0, max(0.0, arr[3])) if len(arr) > 3 else 1.0
    return (ch(0), ch(1), ch(2), a)


# ------------------------------------------------------------------ parser
class Ctx:
    def __init__(self, opts, slot_keys, texts_by_id, shader_files):
        self.opts = opts
        self.slot_keys = slot_keys
        self.texts_by_id = texts_by_id
        self.shader_files = shader_files
        self.supported_effects = set()
        self.unsupported_effects = set()
        self.features = set()
        self.slot_layer_found = False


def parse_effect(e, ctx):
    if not e.get("id"):
        return None
    groups = []
    for g in e.get("groups") or []:
        passes = []
        for p in g.get("passes") or []:
            passes.append({
                "src": p.get("src") or "-", "target": p.get("target") or "-",
                "blend": p.get("blend") or "",
                "textures": [{
                    "id": t.get("id") or "inputImg",
                    "src_type": t.get("srcType") or "content",
                    "downsample": max(1, t.get("downsample") or 1),
                } for t in p.get("textures") or []],
                "sub": parse_effect(p["subEffect"], ctx)
                       if p.get("subEffect") else None,
            })
        groups.append({
            "shader": g.get("shader") or "",
            "on": parse_param_value("bool", g.get("on")),
            "iters": parse_param_value("int", g.get("iters")),
            "passes": passes,
        })
    params = {}
    for name, p in (e.get("params") or {}).items():
        pv = parse_param_value(p.get("type") or "float", p.get("value"))
        if pv:
            params[name] = pv
    runnable = bool(groups) and all(
        g["shader"] and g["shader"] in ctx.shader_files for g in groups)
    (ctx.supported_effects if runnable
     else ctx.unsupported_effects).add(e["id"])
    return {"id": e["id"], "groups": groups, "params": params}


def parse_scene(obj, ctx, depth):
    layers = []
    for i, l in enumerate(obj.get("layers") or []):
        parsed = parse_layer(i, l, ctx, depth)
        if parsed:
            layers.append(parsed)
    return {
        "width": max(2, obj.get("width") or 720),
        "height": max(2, obj.get("height") or 1280),
        "bg": color_rgba(obj.get("bg")) or (0, 0, 0, 0.0),
        "overdraw": parse_param_value("float", obj.get("overdraw")),
        "layers": layers,
    }


def parse_layer(index, l, ctx, depth):
    opts = ctx.opts
    kind_name = l.get("kind") or "shape"
    effects = [e for e in (parse_effect(e, ctx)
                           for e in l.get("effects") or []) if e]
    if l.get("copies") and not opts["copies"]:
        ctx.features.add("copies")
    if l.get("clips") and not opts["clips"]:
        ctx.features.add("clips")
    prelude = {}
    for name, raw in (l.get("prelude") or {}).items():
        type_ = PRELUDE_TYPES.get(name)
        if not type_:
            continue
        if name == "drawToLayer" and not opts["ma"]:
            continue
        pv = parse_param_value(type_, raw)
        if pv:
            prelude[name] = pv
    layer_size = prelude.get("acLayerSize")
    layer_size = layer_size.const if layer_size else None
    layer = {
        "index": index, "start": l.get("start") or 0,
        "stop": l.get("stop") or 0, "pinned": bool(l.get("pinnedLast")),
        "z": (l.get("z") or 0) if opts["z_float"] else int(l.get("z") or 0),
        "blending": l.get("blending") or "normal",
        "blend_shader": l.get("blendShader") or None,
        "opacity": parse_param_value("float", l.get("opacity")),
        "prelude": prelude, "effects": effects,
        "layer_width": float(layer_size[0]) if layer_size is not None else 0.0,
        "layer_height": float(layer_size[1]) if layer_size is not None else 0.0,
        "copies": l.get("copies") if opts["copies"] else None,
        "clips": l.get("clips") or [] if opts["clips"] else [],
        "held": None, "shape": ".rect", "radius": 0.0, "fill": "none",
        "slot_index": -1, "asset_file": None, "media_w": 0, "media_h": 0,
        "media_fill": "fill", "fill_color": None, "gradient": None,
        "stroke_color": None, "stroke_size": 0.0, "embed": None,
        "text": None, "poly": None, "sdf": None, "drawing": None,
        "times_ms": None, "media_kind": None,
    }
    content = l.get("content")

    if kind_name == "embed":
        if not content or not content.get("scene") or depth >= 6:
            ctx.features.add("embed")
            return None
        layer["kind"] = "embed"
        layer["embed"] = parse_scene(content["scene"], ctx, depth + 1)
        if content.get("held"):
            if opts["held"] != "ignore":
                held = content["held"]
                layer["held"] = held if isinstance(held, list) else \
                    parse_param_value("vec4", held)
            else:
                ctx.features.add("held")
        return layer

    if kind_name == "text":
        if not content:
            ctx.features.add("text")
            return None
        entry = ctx.texts_by_id.get(l.get("id")) or {}
        text = entry.get("text") or ""
        program_key = (content.get("files") or [None])[0]
        if not text and not program_key:
            ctx.features.add("text")
            return None

        def rect_of(arr):
            return arr[:4] if arr and len(arr) >= 4 and arr[2] > 0 \
                and arr[3] > 0 else None

        rect = rect_of(content.get("rect"))
        box = rect_of(content.get("box")) or rect or [0, 0, 1, 1]
        parts = []
        for p in content.get("parts") or []:
            tile, part_rect = rect_of(p.get("tile")), rect_of(p.get("rect"))
            if not tile or not part_rect:
                continue
            parts.append({
                "tile": tile, "rect": part_rect,
                "mb": parse_param_value("vec4", p.get("mb")),
                "fc": parse_param_value("vec4", p.get("fc")),
                "ma": p.get("ma") if opts["ma"] else None,
            })
            if p.get("ma") and not opts["ma"] and p["ma"] != [1, 0, 0, 1]:
                ctx.features.add("parts.ma")
        layer["kind"] = "text"
        layer["text"] = {
            "text": text, "align": entry.get("align") or "center",
            "fill": color_rgba(content.get("fillColor")) or (255, 255, 255, 1.0),
            "stroke": color_rgba(content.get("strokeColor")),
            "box": box, "rect": rect or box,
            "layer_w_px": float(layer_size[0]) if layer_size is not None else 0,
            "layer_h_px": float(layer_size[1]) if layer_size is not None else 0,
            "program": program_key, "parts": parts,
        }
        return layer

    if kind_name == "drawing":
        if not opts["extra_shapes"]:
            ctx.features.add("drawing")
            return None
        layer["kind"] = "drawing"
        layer["drawing"] = content
        return layer

    if kind_name != "shape":
        ctx.features.add("kind:" + kind_name)
        return None
    if not content:
        return None
    layer["kind"] = "shape"
    layer["shape"] = content.get("shape") or ".rect"
    if layer["shape"] not in KNOWN_SHAPES:
        if opts["extra_shapes"] and layer["shape"] in ("poly", "sdf"):
            layer["poly"] = content.get("points") or content.get("poly")
            layer["sdf"] = content.get("sdf") or content
        else:
            ctx.features.add("shape:" + layer["shape"])
            return None
    fill_name = content.get("fill") or "none"
    if fill_name == "media":
        media = content.get("media")
        if not media:
            return None
        layer["media_kind"] = media.get("kind") or "image"
        layer["times_ms"] = media.get("timesMs")
        layer["media_w"] = media.get("width") or 0
        layer["media_h"] = media.get("height") or 0
        layer["media_fill"] = content.get("mediaFill") or "fill"
        slot_key = media.get("slotKey") or ""
        file = media.get("file") or ""
        if slot_key:
            idx = ctx.slot_keys.index(slot_key) \
                if slot_key in ctx.slot_keys else -1
            if idx < 0:
                import re
                m = re.search(r"slot-(\d+)", slot_key)
                idx = int(m.group(1)) - 1 if m else -1
            if idx < 0:
                # slotKey tak ada di daftar slot user: media bawaan.
                if not file:
                    return None
                layer["asset_file"] = file
                layer["fill"] = "media-asset"
                return layer
            layer["slot_index"] = idx
            layer["fill"] = "media-slot"
            layer["asset_file"] = file or None
            ctx.slot_layer_found = True
        elif (media.get("kind") or "image") == "image" and file:
            layer["asset_file"] = file
            layer["fill"] = "media-asset"
        elif opts["extra_shapes"] and file:
            layer["asset_file"] = file
            layer["fill"] = "media-asset"
            ctx.features.add("video-asset-poster")
        else:
            ctx.features.add("video")
            return None
    elif fill_name == "color":
        layer["fill"] = "color"
        layer["fill_color"] = color_rgba(content.get("fillColor"))
    elif fill_name == "gradient":
        g = content.get("gradient")
        if not g:
            return None
        layer["fill"] = "gradient"
        layer["gradient"] = {
            "type": g.get("type") or "linear",
            "start": g.get("start") or [0, 0], "end": g.get("end") or [1, 1],
            "start_color": color_rgba(g.get("startColor")),
            "end_color": color_rgba(g.get("endColor")),
        }
    elif fill_name == "none":
        layer["fill"] = "none"
    else:
        ctx.features.add("fill:" + fill_name)
        return None
    if content.get("stroke"):
        layer["stroke_color"] = color_rgba(content["stroke"].get("color"))
        layer["stroke_size"] = content["stroke"].get("size") or 0
    layer["radius"] = content.get("radius") or 0
    if layer["fill"] == "none" and layer["stroke_size"] <= 0:
        return None
    return layer


def parse_job(job, opts):
    scene = job["scene"]
    ctx = Ctx(opts,
              [s.get("am_key") or "" for s in job.get("slots") or []],
              {t["id"]: t for t in job.get("texts") or [] if t.get("id")},
              scene.get("shaders") or {})
    root = parse_scene(scene["root"], ctx, 0)
    return {
        "width": scene["width"], "height": scene["height"],
        "fps": scene.get("fps") or 30, "frames": scene.get("frames") or 0,
        "root": root, "audio": scene.get("audio") or [],
        "unsupported": sorted("effect:" + e for e in ctx.unsupported_effects)
                       + sorted(ctx.features),
        "supported_effects": sorted(ctx.supported_effects),
        "slot_layer_found": ctx.slot_layer_found,
    }


# ------------------------------------------------------------------ data
def load_template(cache_dir, tid):
    base = os.path.join(cache_dir, tid)
    job = json.load(open(os.path.join(base, "job.json")))
    scene = job["scene"]
    tracks = None
    if scene.get("tracks"):
        raw = open(os.path.join(base, "am", scene["tracks"]), "rb").read()
        if raw[:2] == b"\x1f\x8b":
            import gzip
            raw = gzip.decompress(raw)
        tracks = np.frombuffer(raw[:len(raw) // 4 * 4],
                               dtype="<f4").astype(np.float32)
    shaders = {}
    for key, file in (scene.get("shaders") or {}).items():
        path = os.path.join(base, "am", file)
        if os.path.exists(path):
            shaders[key] = open(path).read()
    images = {}

    def walk(sc):
        for layer in sc.get("layers") or []:
            c = layer.get("content") or {}
            media = c.get("media") or {}
            if media.get("file"):
                path = os.path.join(base, "am", media["file"])
                if os.path.exists(path) and not media["file"].lower().endswith(
                        (".mp4", ".mov", ".webm")):
                    try:
                        images[media["file"]] = Image.open(path).convert("RGBA")
                    except Exception:
                        pass
            sdf = c.get("sdf") or {}
            for f in sdf.get("files") or []:
                path = os.path.join(base, "am", f)
                if os.path.exists(path):
                    try:
                        images[f] = Image.open(path).convert("RGBA")
                    except Exception:
                        pass
            if c.get("scene"):
                walk(c["scene"])

    walk(scene["root"])
    live_text = None
    if scene.get("liveText"):
        path = os.path.join(base, "am", scene["liveText"])
        if os.path.exists(path):
            live_text = parse_live_text(open(path, "rb").read())
    return {"job": job, "tracks": tracks, "shaders": shaders,
            "images": images, "live_text": live_text, "base": base}


def parse_live_text(data):
    if not data or len(data) < 8:
        return None
    header_len = int.from_bytes(data[:4], "little")
    if header_len <= 0 or 4 + header_len > len(data):
        return None
    header = json.loads(data[4:4 + header_len])
    return {"header": header, "pixels": data[4 + header_len:], "cache": {}}


def program_image(live_text, key, fill):
    """Bitmap program glyph ditint fill (mask) / painted apa adanya."""
    if not live_text or not key:
        return None
    cache_key = (key, fill)
    if cache_key in live_text["cache"]:
        return live_text["cache"][cache_key]
    prog = (live_text["header"].get("programs") or {}).get(key)
    img = None
    if prog:
        w = min(4096, max(1, prog["size"][0]))
        h = min(4096, max(1, prog["size"][1]))
        arr = np.zeros((h, w, 4), dtype=np.float64)  # premultiplied 0..255
        glyphs = live_text["header"].get("glyphs") or []
        pixels = live_text["pixels"]
        for draw in prog.get("draws") or []:
            if draw[0] >= len(glyphs):
                continue
            offset, gw, gh, channels = glyphs[draw[0]]
            x0, y0 = draw[1], draw[2]
            # Potong glyph ke batas program.
            gx0, gy0 = max(0, -x0), max(0, -y0)
            gx1, gy1 = min(gw, w - x0), min(gh, h - y0)
            if gx1 <= gx0 or gy1 <= gy0:
                continue
            raw = np.frombuffer(
                pixels, dtype=np.uint8,
                count=gw * gh * channels, offset=offset)
            if raw.size < gw * gh * channels:
                continue
            g = raw.reshape(gh, gw, channels)[gy0:gy1, gx0:gx1].astype(np.float64)
            dst = arr[y0 + gy0:y0 + gy1, x0 + gx0:x0 + gx1]
            if prog.get("painted") and channels >= 3:
                src = np.zeros_like(dst)
                src[..., :3] = g[..., :3]
                src[..., 3] = 255
            else:
                a = g[..., 0] * (fill[3] if fill else 1.0)
                src = np.zeros_like(dst)
                f = fill or (255, 255, 255, 1.0)
                src[..., 0] = f[0] * a / 255
                src[..., 1] = f[1] * a / 255
                src[..., 2] = f[2] * a / 255
                src[..., 3] = a
            sa = src[..., 3:4] / 255
            arr[y0 + gy0:y0 + gy1, x0 + gx0:x0 + gx1] = \
                src + dst * (1 - sa)
        img = arr  # premultiplied float
    live_text["cache"][cache_key] = img
    return img


# ------------------------------------------------------------------ raster
def sample_bilinear(src, u, v):
    """src HxWx4 float premultiplied; u/v array fraksi. Di luar = 0."""
    h, w = src.shape[:2]
    x = u * w - 0.5
    y = v * h - 0.5
    x0 = np.floor(x).astype(np.int64)
    y0 = np.floor(y).astype(np.int64)
    fx = (x - x0)[..., None]
    fy = (y - y0)[..., None]

    def px(xx, yy):
        valid = (xx >= 0) & (xx < w) & (yy >= 0) & (yy < h)
        out = src[np.clip(yy, 0, h - 1), np.clip(xx, 0, w - 1)]
        return out * valid[..., None]

    return (px(x0, y0) * (1 - fx) * (1 - fy) + px(x0 + 1, y0) * fx * (1 - fy)
            + px(x0, y0 + 1) * (1 - fx) * fy + px(x0 + 1, y0 + 1) * fx * fy)


def image_premult(img):
    arr = np.asarray(img, dtype=np.float64)
    if arr.shape[2] == 3:
        arr = np.dstack([arr, np.full(arr.shape[:2], 255.0)])
    arr[..., :3] *= arr[..., 3:4] / 255
    return arr


class Engine:
    VS_FULL = """
attribute vec2 aPosition;
varying vec2 v_uv;
void main() {
  gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
  v_uv = vec2(aPosition.x * 0.5 + 0.5, 0.5 - aPosition.y * 0.5);
}"""
    VS_QUAD = """
attribute vec2 aPosition;
attribute vec2 aUv;
varying vec2 v_uv;
void main() {
  gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
  v_uv = aUv;
}"""
    FS_BLIT = """
precision mediump float;
varying vec2 v_uv;
uniform sampler2D uTexture;
uniform vec4 uUvRect;
uniform float uOpacity;
void main() {
  vec2 uv = mix(uUvRect.xy, uUvRect.zw, v_uv);
  gl_FragColor = texture2D(uTexture, uv) * uOpacity;
}"""

    def __init__(self, shader_sources, live_text, opts, base=None):
        self.base = base
        self.video_cache = {}
        self.shader_sources = shader_sources
        self.live_text = live_text
        self.opts = opts
        self.programs = {}
        self.failed_shaders = set()
        self.pool = {}
        self.image_cache = {}
        vs_full = self.VS_FULL
        vs_quad = self.VS_QUAD
        if opts.get("flip_pipeline"):
            # Konvensi bottom-origin seperti shader: v_uv.y=0 di bawah.
            vs_full = vs_full.replace(
                "gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);",
                "gl_Position = vec4(aPosition, 0.0, 1.0);").replace(
                "v_uv = vec2(aPosition.x * 0.5 + 0.5, 0.5 - aPosition.y * 0.5);",
                "v_uv = vec2(aPosition.x * 0.5 + 0.5, aPosition.y * 0.5 + 0.5);")
        self.blit_program = self.build_program(vs_full, self.FS_BLIT)
        self.quad_program = self.build_program(vs_quad, self.FS_BLIT)
        self.vs_full = vs_full

    # ------------------------------------------------------------ GL dasar
    def build_program(self, vs, fs):
        def compile_(type_, src):
            sh = gl.glCreateShader(type_)
            # Shader efek format GLSL ES 1.00. GL desktop: #version 130
            # + buang definisi helper int max/abs/min/clamp (Mesa menolak
            # overload itu dan merusak resolusi built-in; built-in GLSL
            # 1.30 menutup panggilan int-nya, semantik sama).
            if not src.lstrip().startswith("#version"):
                import re
                src = re.sub(r"int (?:max|abs|min|clamp)\(int[^)]*\) "
                             r"\{[^}]*\}", "", src)
                src = "#version 130\n" + src
            gl.glShaderSource(sh, src)
            gl.glCompileShader(sh)
            if not gl.glGetShaderiv(sh, gl.GL_COMPILE_STATUS):
                log = gl.glGetShaderInfoLog(sh)
                gl.glDeleteShader(sh)
                raise RuntimeError(f"compile: {log}")
            return sh

        prog = gl.glCreateProgram()
        gl.glAttachShader(prog, compile_(gl.GL_VERTEX_SHADER, vs))
        gl.glAttachShader(prog, compile_(gl.GL_FRAGMENT_SHADER, fs))
        gl.glLinkProgram(prog)
        if not gl.glGetProgramiv(prog, gl.GL_LINK_STATUS):
            raise RuntimeError(f"link: {gl.glGetProgramInfoLog(prog)}")
        uniforms = {}
        for i in range(gl.glGetProgramiv(prog, gl.GL_ACTIVE_UNIFORMS)):
            name, size, type_ = gl.glGetActiveUniform(prog, i)
            name = name.decode() if isinstance(name, bytes) else name
            uniforms[name] = (gl.glGetUniformLocation(prog, name), type_)
        return {"prog": prog, "uniforms": uniforms,
                "a_pos": gl.glGetAttribLocation(prog, "aPosition"),
                "a_uv": gl.glGetAttribLocation(prog, "aUv")}

    def program_for(self, key):
        if key in self.programs:
            return self.programs[key]
        if key in self.failed_shaders:
            return None
        src = self.shader_sources.get(key)
        if src is None:
            self.failed_shaders.add(key)
            return None
        try:
            prog = self.build_program(self.vs_full, src)
        except RuntimeError:
            self.failed_shaders.add(key)
            return None
        self.programs[key] = prog
        return prog

    def acquire(self, w, h):
        w, h = max(2, w), max(2, h)
        lst = self.pool.get((w, h))
        if lst:
            return lst.pop()
        tex = gl.glGenTextures(1)
        gl.glBindTexture(gl.GL_TEXTURE_2D, tex)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_MIN_FILTER,
                           gl.GL_LINEAR)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_MAG_FILTER,
                           gl.GL_LINEAR)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_WRAP_S,
                           gl.GL_CLAMP_TO_EDGE)
        gl.glTexParameteri(gl.GL_TEXTURE_2D, gl.GL_TEXTURE_WRAP_T,
                           gl.GL_CLAMP_TO_EDGE)
        gl.glTexImage2D(gl.GL_TEXTURE_2D, 0, gl.GL_RGBA, w, h, 0, gl.GL_RGBA,
                        gl.GL_UNSIGNED_BYTE, None)
        fbo = gl.glGenFramebuffers(1)
        gl.glBindFramebuffer(gl.GL_FRAMEBUFFER, fbo)
        gl.glFramebufferTexture2D(gl.GL_FRAMEBUFFER, gl.GL_COLOR_ATTACHMENT0,
                                  gl.GL_TEXTURE_2D, tex, 0)
        gl.glBindFramebuffer(gl.GL_FRAMEBUFFER, 0)
        return {"tex": tex, "fbo": fbo, "w": w, "h": h}

    def release(self, target):
        lst = self.pool.setdefault((target["w"], target["h"]), [])
        if len(lst) < 6:
            lst.append(target)

    def bind(self, target):
        gl.glBindFramebuffer(gl.GL_FRAMEBUFFER, target["fbo"])
        gl.glViewport(0, 0, target["w"], target["h"])

    def clear(self, target, color):
        self.bind(target)
        if color:
            a = color[3]
            gl.glClearColor(color[0] / 255 * a, color[1] / 255 * a,
                            color[2] / 255 * a, a)
        else:
            gl.glClearColor(0, 0, 0, 0)
        gl.glClear(gl.GL_COLOR_BUFFER_BIT)

    def draw_fullscreen(self, program):
        buf = gl.glGenBuffers(1)
        gl.glBindBuffer(gl.GL_ARRAY_BUFFER, buf)
        gl.glBufferData(gl.GL_ARRAY_BUFFER,
                        np.array([-1, -1, 1, -1, -1, 1, 1, 1],
                                 dtype=np.float32), gl.GL_STREAM_DRAW)
        gl.glEnableVertexAttribArray(program["a_pos"])
        gl.glVertexAttribPointer(program["a_pos"], 2, gl.GL_FLOAT, False, 0,
                                 None)
        gl.glDrawArrays(gl.GL_TRIANGLE_STRIP, 0, 4)
        gl.glDisableVertexAttribArray(program["a_pos"])
        gl.glDeleteBuffers(1, [buf])

    def draw_blit(self, program, source, uv_rect, opacity):
        gl.glUseProgram(program["prog"])
        gl.glActiveTexture(gl.GL_TEXTURE0)
        gl.glBindTexture(gl.GL_TEXTURE_2D, source["tex"])
        u = program["uniforms"]
        if "uTexture" in u:
            gl.glUniform1i(u["uTexture"][0], 0)
        if "uUvRect" in u:
            gl.glUniform4f(u["uUvRect"][0], *uv_rect)
        if "uOpacity" in u:
            gl.glUniform1f(u["uOpacity"][0], opacity)
        self.draw_fullscreen(program)

    @staticmethod
    def crop_rect(od):
        lo = od / (1 + 2 * od)
        hi = (1 + od) / (1 + 2 * od)
        return (lo, lo, hi, hi)

    @staticmethod
    def overdraw_at(scene, frame, tracks):
        v = scene["overdraw"].scalar(frame, tracks) \
            if scene["overdraw"] else 0.0
        return min(0.5, max(0.0, v))

    # ------------------------------------------------------------ scene
    def render_scene(self, scene, frame, out_w, out_h, images, tracks):
        od = self.overdraw_at(scene, frame, tracks)
        backing_w = max(2, round(out_w * (1 + 2 * od)))
        backing_h = max(2, round(out_h * (1 + 2 * od)))
        comp = self.acquire(backing_w, backing_h)
        self.clear(comp, scene["bg"])
        pixel_scale = out_w / max(1, scene["width"])
        ordered = sorted(scene["layers"],
                         key=lambda l: (l["pinned"], l["z"], l["index"]))
        for layer in ordered:
            if not (frame >= layer["start"] and
                    (layer["stop"] <= layer["start"]
                     or frame < layer["stop"])):
                continue
            rel = frame - layer["start"]
            opacity = min(1.0, max(0.0, layer["opacity"].scalar(rel, tracks))) \
                if layer["opacity"] else 1.0
            if opacity <= 0.001:
                continue
            content = self.render_layer_content(
                layer, rel, scene, od, backing_w, backing_h, out_w, out_h,
                images, tracks)
            if content is None:
                continue
            for effect in layer["effects"]:
                content = self.apply_effect(
                    effect, content, comp, layer, rel, tracks, od,
                    backing_w, backing_h, pixel_scale, out_w, out_h, scene)
            comp = self.composite(
                content, comp, layer, rel, tracks, od, backing_w, backing_h,
                pixel_scale, out_w, out_h, opacity, scene)
            self.release(content)
        return comp

    @staticmethod
    def layer_affine(layer, rel, tracks):
        m = layer["prelude"].get("acLayerToScreen")
        return affine_from_matrix16(m.at(rel, tracks) if m else None)

    def render_layer_content(self, layer, rel, scene, od, backing_w,
                             backing_h, out_w, out_h, images, tracks):
        target = self.acquire(backing_w, backing_h)
        self.clear(target, None)
        affine = self.layer_affine(layer, rel, tracks)
        if layer["kind"] == "embed":
            embed = layer["embed"]
            scale = out_w / max(1, scene["width"])
            child_w = max(64, round(embed["width"] * scale))
            child_h = max(64, round(embed["height"] * scale))
            child_od = self.overdraw_at(embed, rel, tracks)
            child = self.render_scene(embed, rel, child_w, child_h,
                                      images, tracks)
            self.bind(target)
            gl.glEnable(gl.GL_BLEND)
            gl.glBlendFunc(gl.GL_ONE, gl.GL_ONE_MINUS_SRC_ALPHA)
            held = None
            if layer["held"] is not None:
                held = layer["held"] if isinstance(layer["held"], list) \
                    else list(layer["held"].at(rel, tracks))
            crop = self.crop_rect(child_od)
            positions, uvs = [], []
            for u, v in [(0, 0), (1, 0), (0, 1), (1, 1)]:
                lu, lv, cu, cv = u, v, u, v
                if held and self.opts["held"] == "uv":
                    cu = held[0] + u * held[2]
                    cv = held[1] + v * held[3]
                elif held and self.opts["held"] == "quad":
                    lu = held[0] + u * held[2]
                    lv = held[1] + v * held[3]
                nx = affine[0] * lu + affine[1] * lv + affine[2]
                ny = affine[3] * lu + affine[4] * lv + affine[5]
                py = 1 - ((ny + od) / (1 + 2 * od)) * 2
                if self.opts.get("flip_pipeline"):
                    py = -py
                positions += [((nx + od) / (1 + 2 * od)) * 2 - 1, py]
                if self.opts.get("flip_pipeline"):
                    cv = 1 - cv
                uvs += [crop[0] + cu * (crop[2] - crop[0]),
                        crop[1] + cv * (crop[3] - crop[1])]
            program = self.quad_program
            gl.glUseProgram(program["prog"])
            gl.glActiveTexture(gl.GL_TEXTURE0)
            gl.glBindTexture(gl.GL_TEXTURE_2D, child["tex"])
            u = program["uniforms"]
            if "uTexture" in u:
                gl.glUniform1i(u["uTexture"][0], 0)
            if "uUvRect" in u:
                gl.glUniform4f(u["uUvRect"][0], 0, 0, 1, 1)
            if "uOpacity" in u:
                gl.glUniform1f(u["uOpacity"][0], 1)
            for attrib, data in [(program["a_pos"], positions),
                                 (program["a_uv"], uvs)]:
                if attrib < 0:
                    continue
                buf = gl.glGenBuffers(1)
                gl.glBindBuffer(gl.GL_ARRAY_BUFFER, buf)
                gl.glBufferData(gl.GL_ARRAY_BUFFER,
                                np.array(data, dtype=np.float32),
                                gl.GL_STREAM_DRAW)
                gl.glEnableVertexAttribArray(attrib)
                gl.glVertexAttribPointer(attrib, 2, gl.GL_FLOAT, False, 0,
                                         None)
            gl.glDrawArrays(gl.GL_TRIANGLE_STRIP, 0, 4)
            gl.glDisableVertexAttribArray(program["a_pos"])
            if program["a_uv"] >= 0:
                gl.glDisableVertexAttribArray(program["a_uv"])
            gl.glDisable(gl.GL_BLEND)
            self.release(child)
            return target

        arr = self.raster_content(layer, affine, od, backing_w, backing_h,
                                  images, rel, tracks)
        if arr is None:
            self.release(target)
            return None
        gl.glBindFramebuffer(gl.GL_FRAMEBUFFER, 0)
        gl.glActiveTexture(gl.GL_TEXTURE0)
        gl.glBindTexture(gl.GL_TEXTURE_2D, target["tex"])
        gl.glPixelStorei(gl.GL_UNPACK_ALIGNMENT, 1)
        if self.opts.get("flip_pipeline"):
            arr = arr[::-1]
        gl.glTexSubImage2D(gl.GL_TEXTURE_2D, 0, 0, 0, backing_w, backing_h,
                           gl.GL_RGBA, gl.GL_UNSIGNED_BYTE,
                           np.clip(np.ascontiguousarray(arr), 0, 255)
                           .astype(np.uint8))
        return target

    # ------------------------------------------------------------ raster
    def local_coords(self, affine, od, backing_w, backing_h):
        """Koordinat lokal layer (u,v) per piksel backing + mask bentuk."""
        ys, xs = np.mgrid[0:backing_h, 0:backing_w]
        nx = (xs + 0.5) / backing_w * (1 + 2 * od) - od
        ny = (ys + 0.5) / backing_h * (1 + 2 * od) - od
        a, b, tx, c, d, ty = affine
        det = a * d - b * c
        if abs(det) < 1e-12:
            return None, None
        u = (d * (nx - tx) - b * (ny - ty)) / det
        v = (-c * (nx - tx) + a * (ny - ty)) / det
        return u, v

    def shape_mask(self, layer, u, v):
        shape = layer["shape"]
        if shape == ".circle":
            return ((u - 0.5) ** 2 + (v - 0.5) ** 2) <= 0.25
        if shape == ".roundrect":
            ru = min(0.5, max(0.0, layer["radius"] / layer["layer_width"])) \
                if layer["layer_width"] > 0 else 0.05
            # SDF rounded rect satuan.
            qx = np.abs(u - 0.5) - (0.5 - ru)
            qy = np.abs(v - 0.5) - (0.5 - ru)
            dist = np.hypot(np.maximum(qx, 0), np.maximum(qy, 0)) + \
                np.minimum(np.maximum(qx, qy), 0) - ru
            return dist <= 0
        if shape == "poly" and layer["poly"]:
            # points: koordinat piksel layer berpusat di 0, y ke atas.
            pts = layer["poly"].get("points") or []
            lw = layer["layer_width"] or 1
            lh = layer.get("layer_height") or lw
            flat = []
            for i in range(0, len(pts) - 1, 2):
                flat += [pts[i] / lw + 0.5, 0.5 - pts[i + 1] / lh]
            inside = np.zeros(u.shape, dtype=bool)
            n = len(flat) // 2
            for i in range(n):
                x1, y1 = flat[2 * i], flat[2 * i + 1]
                x2, y2 = flat[2 * ((i + 1) % n)], flat[2 * ((i + 1) % n) + 1]
                cond = ((y1 > v) != (y2 > v)) & \
                    (u < (x2 - x1) * (v - y1) / (y2 - y1 + 1e-12) + x1)
                inside ^= cond
            return inside
        if shape == "sdf":
            return (u >= 0) & (u <= 1) & (v >= 0) & (v <= 1)
        return (u >= 0) & (u <= 1) & (v >= 0) & (v <= 1)

    def raster_content(self, layer, affine, od, backing_w, backing_h,
                       images, rel, tracks):
        u, v = self.local_coords(affine, od, backing_w, backing_h)
        if u is None:
            return np.zeros((backing_h, backing_w, 4))
        out = np.zeros((backing_h, backing_w, 4), dtype=np.float64)

        if layer["kind"] == "text":
            spec = layer["text"]
            glyph = program_image(self.live_text, spec["program"],
                                  spec["fill"])
            if glyph is not None and spec["parts"]:
                for part in spec["parts"]:
                    rotation = offset_y = 0.0
                    alpha = 1.0
                    if part["mb"]:
                        vals = part["mb"].at(rel, tracks)
                        rotation, offset_y = float(vals[0]), float(vals[1])
                        alpha = min(1.0, max(0.0, float(vals[2])))
                    if alpha <= 0.001:
                        continue
                    # Balik transform potong: offset, rotasi, ma.
                    pu, pv = u, v - offset_y * part["rect"][3]
                    ccx = part["rect"][0] + part["rect"][2] / 2
                    ccy = part["rect"][1] + part["rect"][3] / 2
                    if rotation:
                        th = math.radians(-rotation)
                        du, dv = pu - ccx, pv - ccy
                        pu = ccx + du * math.cos(th) - dv * math.sin(th)
                        pv = ccy + du * math.sin(th) + dv * math.cos(th)
                    if part["ma"]:
                        ma = part["ma"]
                        if isinstance(ma, dict):
                            ma = list(parse_param_value("vec4", ma)
                                      .at(rel, tracks))
                        det = ma[0] * ma[3] - ma[1] * ma[2]
                        if abs(det) > 1e-12:
                            du, dv = pu - ccx, pv - ccy
                            pu = ccx + (ma[3] * du - ma[1] * dv) / det
                            pv = ccy + (-ma[2] * du + ma[0] * dv) / det
                    tu = part["tile"][0] + (pu - part["rect"][0]) / \
                        part["rect"][2] * part["tile"][2]
                    tv = part["tile"][1] + (pv - part["rect"][1]) / \
                        part["rect"][3] * part["tile"][3]
                    inside = (pu >= part["rect"][0]) & \
                        (pu <= part["rect"][0] + part["rect"][2]) & \
                        (pv >= part["rect"][1]) & \
                        (pv <= part["rect"][1] + part["rect"][3])
                    src = sample_bilinear(glyph, tu, tv) * alpha
                    src = src * inside[..., None]
                    out = src + out * (1 - src[..., 3:4] / 255)
                return out
            if glyph is not None:
                tu = (u - spec["box"][0]) / spec["box"][2]
                tv = (v - spec["box"][1]) / spec["box"][3]
                inside = (tu >= 0) & (tu <= 1) & (tv >= 0) & (tv <= 1)
                return sample_bilinear(glyph, tu, tv) * inside[..., None]
            if spec["text"]:
                return self.raster_text_fallback(layer, affine, od,
                                                 backing_w, backing_h)
            return out

        if layer["kind"] == "drawing":
            return self.raster_drawing(layer, affine, od, backing_w,
                                       backing_h)

        mask = self.shape_mask(layer, u, v)
        if layer["fill"] in ("media-slot", "media-asset"):
            img = images.get(layer["asset_file"])
            if layer.get("media_kind") == "video" and layer.get("times_ms"):
                img = self.video_frame(layer, rel) or img
            if img is None:
                return out
            cache_key = (layer["asset_file"], id(img))
            if cache_key not in self.image_cache:
                self.image_cache[cache_key] = image_premult(img)
            src_img = self.image_cache[cache_key]
            su, sv = u, v
            if layer["media_fill"] != "stretch" and layer["media_w"] \
                    and layer["media_h"]:
                aspect = layer["media_w"] / layer["media_h"]
                src_aspect = img.width / img.height
                if src_aspect > aspect:
                    w_frac = aspect / src_aspect
                    su = (1 - w_frac) / 2 + u * w_frac
                else:
                    h_frac = src_aspect / aspect
                    sv = (1 - h_frac) / 2 + v * h_frac
            out = sample_bilinear(src_img, su, sv) * mask[..., None]
        elif layer["fill"] == "color" and layer["fill_color"]:
            col = layer["fill_color"]
            rgba = np.array([col[0] * col[3], col[1] * col[3],
                             col[2] * col[3], col[3] * 255])
            if layer["shape"] == "sdf" and layer.get("sdf"):
                sdf = layer["sdf"]
                files = sdf.get("files") or []
                outline = images.get(files[0]) if files else None
                if outline is not None:
                    if files[0] not in self.image_cache:
                        self.image_cache[files[0]] = image_premult(outline)
                    box = sdf.get("box") or [0, 0, 1, 1]
                    lw = layer["layer_width"] or 1
                    lh = layer.get("layer_height") or lw
                    u0, u1 = box[0] / lw + 0.5, (box[0] + box[2]) / lw + 0.5
                    v0 = 0.5 - (box[1] + box[3]) / lh
                    v1 = 0.5 - box[1] / lh
                    alpha = sample_bilinear(
                        self.image_cache[files[0]],
                        (u - u0) / (u1 - u0), (v - v0) / (v1 - v0))[..., 3:4]
                    out = rgba * (alpha / 255)
                else:
                    out = rgba * mask[..., None]
            else:
                out = rgba * mask[..., None]
        elif layer["fill"] == "gradient" and layer["gradient"]:
            g = layer["gradient"]
            if g["type"] == "radial":
                ccx = (g["start"][0] + g["end"][0]) / 2
                ccy = (g["start"][1] + g["end"][1]) / 2
                r = max(0.01, math.hypot(g["end"][0] - g["start"][0],
                                         g["end"][1] - g["start"][1]) / 2)
                t = np.clip(np.hypot(u - ccx, v - ccy) / r, 0, 1)
            else:
                dx, dy = g["end"][0] - g["start"][0], \
                    g["end"][1] - g["start"][1]
                denom = dx * dx + dy * dy or 1.0
                t = np.clip(((u - g["start"][0]) * dx +
                             (v - g["start"][1]) * dy) / denom, 0, 1)
            c0 = np.array(g["start_color"][:3] + (g["start_color"][3] * 255,))
            c1 = np.array(g["end_color"][:3] + (g["end_color"][3] * 255,))
            c0[:3] *= g["start_color"][3]
            c1[:3] *= g["end_color"][3]
            out = (c0 * (1 - t[..., None]) + c1 * t[..., None]) * \
                mask[..., None]
        # Stroke: pita di tepi mask (approx).
        if layer["stroke_size"] > 0 and layer["stroke_color"]:
            width_unit = layer["stroke_size"] / layer["layer_width"] \
                if layer["layer_width"] > 0 else 0.01
            edge = mask & ((u < width_unit) | (u > 1 - width_unit) |
                           (v < width_unit) | (v > 1 - width_unit))
            col = layer["stroke_color"]
            rgba = np.array([col[0] * col[3], col[1] * col[3],
                             col[2] * col[3], col[3] * 255])
            out = np.where(edge[..., None], rgba, out)
        return out

    def video_frame(self, layer, rel):
        if not self.base or not layer["asset_file"]:
            return None
        times = layer["times_ms"]
        ms = times[min(max(0, rel), len(times) - 1)]
        key = (layer["asset_file"], ms)
        if key in self.video_cache:
            return self.video_cache[key]
        import subprocess
        src_path = os.path.join(self.base, "am", layer["asset_file"])
        out_path = src_path + f".frame-{ms}.png"
        img = None
        if os.path.exists(src_path):
            if not os.path.exists(out_path):
                subprocess.run(
                    ["ffmpeg", "-v", "error", "-y", "-ss", str(ms / 1000),
                     "-i", src_path, "-frames:v", "1", out_path],
                    capture_output=True)
            if os.path.exists(out_path):
                try:
                    img = Image.open(out_path).convert("RGBA")
                except Exception:
                    img = None
        self.video_cache[key] = img
        return img

    def raster_text_fallback(self, layer, affine, od, backing_w, backing_h):
        spec = layer["text"]
        # Gambar teks di ruang piksel layer lalu petakan seperti glyph.
        layer_w = int(spec["layer_w_px"] or 1000)
        layer_h = int(spec["layer_h_px"] or 1000)
        img = Image.new("RGBA", (layer_w, layer_h), (0, 0, 0, 0))
        draw = ImageDraw.Draw(img)
        lines = spec["text"].split("\n")
        box_x, box_y = spec["box"][0] * layer_w, spec["box"][1] * layer_h
        box_w = max(1, spec["box"][2] * layer_w)
        box_h = max(1, spec["box"][3] * layer_h)
        size = max(8, int(box_h / len(lines) * 0.92))
        try:
            font = ImageFont.truetype(
                "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", size)
        except Exception:
            font = ImageFont.load_default()
        widest = max(draw.textlength(t, font=font) for t in lines) or 1
        if widest > box_w:
            size = max(8, int(size * box_w / widest))
            try:
                font = ImageFont.truetype(
                    "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
                    size)
            except Exception:
                pass
        fill = spec["fill"]
        for i, line in enumerate(lines):
            tw = draw.textlength(line, font=font)
            x = box_x if spec["align"] == "left" else \
                box_x + box_w - tw if spec["align"] == "right" else \
                box_x + (box_w - tw) / 2
            y = box_y + i * box_h / len(lines)
            draw.text((x, y), line, font=font,
                      fill=(fill[0], fill[1], fill[2],
                            int(fill[3] * 255)))
        u, v = self.local_coords(affine, od, backing_w, backing_h)
        return sample_bilinear(image_premult(img), u, v)

    def raster_drawing(self, layer, affine, od, backing_w, backing_h):
        content = layer["drawing"] or {}
        u, v = self.local_coords(affine, od, backing_w, backing_h)
        out = np.zeros((backing_h, backing_w, 4))
        strokes = content.get("strokes") or content.get("paths") or []
        for s in strokes:
            pts = s.get("points") or s
            if not isinstance(pts, list) or len(pts) < 2:
                continue
            flat = [c for p in pts for c in p] \
                if isinstance(pts[0], list) else pts
            col = color_rgba(s.get("color") or content.get("strokeColor")
                             or content.get("fillColor")) or (255, 255, 255, 1)
            width = (s.get("width") or content.get("strokeSize") or 4) / \
                max(1.0, layer["layer_width"] or 1000)
            dist = np.full(u.shape, 1e9)
            for i in range(len(flat) // 2 - 1):
                x1, y1, x2, y2 = flat[2 * i:2 * i + 4]
                dx, dy = x2 - x1, y2 - y1
                denom = dx * dx + dy * dy or 1e-12
                t = np.clip(((u - x1) * dx + (v - y1) * dy) / denom, 0, 1)
                dist = np.minimum(dist, np.hypot(u - (x1 + t * dx),
                                                 v - (y1 + t * dy)))
            mask = dist <= width / 2
            rgba = np.array([col[0] * col[3], col[1] * col[3],
                             col[2] * col[3], col[3] * 255])
            src = rgba * mask[..., None]
            out = src + out * (1 - src[..., 3:4] / 255)
        return out

    # ------------------------------------------------------------ effects
    def apply_effect(self, effect, current, comp, layer, rel, tracks, od,
                     backing_w, backing_h, pixel_scale, out_w, out_h, scene):
        for group in effect["groups"]:
            if group["on"] and group["on"].scalar(rel, tracks) <= 0.5:
                continue
            program = self.program_for(group["shader"])
            if not program:
                continue
            iterations = min(8, max(1, int(group["iters"].scalar(rel, tracks)))) \
                if group["iters"] else 1
            for iteration in range(iterations):
                buffers = {}
                for pass_index, pass_ in enumerate(group["passes"]):
                    if pass_["sub"]:
                        sub_source = buffers.get(pass_["src"], current)
                        sub_input = self.copy_target(sub_source)
                        result = self.apply_effect(
                            pass_["sub"], sub_input, comp, layer, rel, tracks,
                            od, backing_w, backing_h, pixel_scale, out_w,
                            out_h, scene)
                        if pass_["target"] == "-":
                            if result is not current:
                                self.release(current)
                                current = result
                        else:
                            old = buffers.get(pass_["target"])
                            if old is not None and old is not result:
                                self.release(old)
                            buffers[pass_["target"]] = result
                        continue
                    downsample = next(
                        (t["downsample"] for t in pass_["textures"]
                         if t["id"] == pass_["target"]), 1)
                    target_w = backing_w if pass_["target"] == "-" else \
                        max(2, backing_w // downsample)
                    target_h = backing_h if pass_["target"] == "-" else \
                        max(2, backing_h // downsample)
                    out = self.acquire(target_w, target_h)
                    self.bind(out)
                    if pass_["blend"] == "add":
                        gl.glEnable(gl.GL_BLEND)
                        gl.glBlendFunc(gl.GL_ONE, gl.GL_ONE)
                        gl.glClearColor(0, 0, 0, 0)
                        gl.glClear(gl.GL_COLOR_BUFFER_BIT)
                    else:
                        gl.glDisable(gl.GL_BLEND)
                    gl.glUseProgram(program["prog"])
                    self.set_common_uniforms(
                        program, layer, rel, tracks, od, backing_w, backing_h,
                        pixel_scale, out_w, out_h, pass_index, iteration,
                        scene)
                    self.set_param_uniforms(program, effect["params"], rel,
                                            tracks, pixel_scale)
                    self.bind_textures(program, pass_, current, comp, buffers,
                                       out_w, out_h)
                    self.draw_fullscreen(program)
                    gl.glDisable(gl.GL_BLEND)
                    if pass_["target"] == "-":
                        self.release(current)
                        current = out
                    else:
                        old = buffers.get(pass_["target"])
                        if old is not None:
                            self.release(old)
                        buffers[pass_["target"]] = out
                for buf in buffers.values():
                    if buf is not current:
                        self.release(buf)
        return current

    def copy_target(self, source):
        out = self.acquire(source["w"], source["h"])
        self.bind(out)
        gl.glDisable(gl.GL_BLEND)
        self.draw_blit(self.blit_program, source, (0, 0, 1, 1), 1)
        return out

    def bind_textures(self, program, pass_, current, comp, buffers,
                      out_w, out_h):
        textures = pass_["textures"] or [
            {"id": "inputImg", "src_type": "content", "downsample": 1}]
        for unit, tex in enumerate(textures):
            if tex["src_type"] == "comp":
                target = comp
            elif tex["src_type"] == "buffer":
                target = buffers.get(tex["id"], current)
            elif pass_["src"] != "-" and tex["id"] == "inputImg":
                target = buffers.get(pass_["src"], current)
            else:
                target = current
            gl.glActiveTexture(gl.GL_TEXTURE0 + unit)
            gl.glBindTexture(gl.GL_TEXTURE_2D, target["tex"])
            u = program["uniforms"]
            if tex["id"] + ".texture" in u:
                gl.glUniform1i(u[tex["id"] + ".texture"][0], unit)
            if tex["id"] + ".size" in u:
                if self.opts["tex_size"] == "output":
                    gl.glUniform2f(u[tex["id"] + ".size"][0], out_w, out_h)
                else:
                    gl.glUniform2f(u[tex["id"] + ".size"][0],
                                   target["w"], target["h"])

    def set_uniform(self, program, name, type_, values):
        u = program["uniforms"].get(name)
        if not u:
            return
        loc = u[0]
        t = str(type_).lower()
        if t in ("bool", "int"):
            gl.glUniform1i(loc, int(round(values[0])))
        elif t == "vec2":
            gl.glUniform2f(loc, values[0], values[1])
        elif t == "vec3":
            gl.glUniform3f(loc, values[0], values[1], values[2])
        elif t in ("vec4", "color"):
            gl.glUniform4f(loc, values[0], values[1], values[2], values[3])
        elif t == "mat4":
            gl.glUniformMatrix4fv(loc, 1, False,
                                  np.asarray(values, dtype=np.float32))
        else:
            gl.glUniform1f(loc, values[0])

    def set_common_uniforms(self, program, layer, rel, tracks, od,
                            backing_w, backing_h, pixel_scale, out_w, out_h,
                            pass_index, iteration, scene):
        u = program["uniforms"]

        def set1f(name, v):
            if name in u:
                gl.glUniform1f(u[name][0], v)

        def set2f(name, x, y):
            if name in u:
                gl.glUniform2f(u[name][0], x, y)

        def set1i(name, v):
            if name in u:
                gl.glUniform1i(u[name][0], v)

        set1f("u_amOd", od)
        set2f("u_amBackingSize", backing_w, backing_h)
        set1i("acPass", pass_index)
        set1i("acIter", iteration)
        set1i("acShowGuides", 0)
        for name, pv in layer["prelude"].items():
            if name not in u:
                continue
            values = pv.at(rel, tracks)
            if name in ("acScreenSize", "acProjectSize", "acPreviewSize"):
                if self.opts["screen_size"] == "scene":
                    set2f(name, scene["width"], scene["height"])
                else:
                    set2f(name, out_w, out_h)
            elif name in ("acLayerCenter", "acLayerSize", "acLayerPivot",
                          "acVelocity"):
                s = pixel_scale if self.opts["prelude_scale"] else 1.0
                y = values[1] * s
                if self.opts["prelude_yflip"] and name != "acLayerSize":
                    y = -y
                set2f(name, values[0] * s, y)
            elif name == "acScaleVelocity":
                set1f(name, values[0] *
                      (pixel_scale if self.opts["prelude_scale"] else 1.0))
            elif pv.type == "mat4" and (self.opts["matrix_top"] is True or self.opts["matrix_top"] == name):
                m = values.reshape(4, 4).copy()
                # Flip o M o Flip: bottom-origin -> top-origin.
                m[0, 1] *= -1; m[0, 3] += values[1]
                m[1, 0] *= -1; m[1, 3] = 1 - values[7] - values[5]
                self.set_uniform(program, name, pv.type, m.reshape(-1))
            else:
                self.set_uniform(program, name, pv.type, values)

    def set_param_uniforms(self, program, params, rel, tracks, pixel_scale):
        pixel_set = {"v052": PIXEL_PARAMS_V052, "fixed": PIXEL_PARAMS_FIXED,
                     "sigma": PIXEL_PARAMS_SIGMA}.get(
                         self.opts["pixel_params"])
        for name, pv in params.items():
            if name not in program["uniforms"]:
                continue
            values = pv.at(rel, tracks)
            if pixel_set and name in pixel_set:
                values = values * pixel_scale
            self.set_uniform(program, name, pv.type, values)

    # ------------------------------------------------------------ composite
    def composite(self, content, comp, layer, rel, tracks, od, backing_w,
                  backing_h, pixel_scale, out_w, out_h, opacity, scene):
        if layer["blend_shader"]:
            program = self.program_for(layer["blend_shader"])
            if program:
                out = self.acquire(backing_w, backing_h)
                self.bind(out)
                gl.glDisable(gl.GL_BLEND)
                gl.glUseProgram(program["prog"])
                self.set_common_uniforms(
                    program, layer, rel, tracks, od, backing_w, backing_h,
                    pixel_scale, out_w, out_h, 0, 0, scene)
                self.bind_textures(program, {
                    "src": "-", "target": "-", "blend": "",
                    "textures": [
                        {"id": "inputImg", "src_type": "content",
                         "downsample": 1},
                        {"id": "comp", "src_type": "comp", "downsample": 1},
                    ]}, content, comp, {}, out_w, out_h)
                self.draw_fullscreen(program)
                if opacity < 0.999:
                    self.bind(comp)
                    gl.glEnable(gl.GL_BLEND)
                    gl.glBlendFunc(gl.GL_CONSTANT_ALPHA,
                                   gl.GL_ONE_MINUS_CONSTANT_ALPHA)
                    gl.glBlendColor(0, 0, 0, opacity)
                    self.draw_blit(self.blit_program, out, (0, 0, 1, 1), 1)
                    gl.glDisable(gl.GL_BLEND)
                    self.release(out)
                    return comp
                self.release(comp)
                return out
        self.bind(comp)
        gl.glEnable(gl.GL_BLEND)
        gl.glBlendEquation(gl.GL_FUNC_ADD)
        blending = layer["blending"]
        if blending == "mask":
            gl.glBlendFunc(gl.GL_ZERO, gl.GL_SRC_ALPHA)
        elif blending == "exclude":
            gl.glBlendFunc(gl.GL_ZERO, gl.GL_ONE_MINUS_SRC_ALPHA)
        elif blending == "screen":
            gl.glBlendFunc(gl.GL_ONE, gl.GL_ONE_MINUS_SRC_COLOR)
        elif blending == "multiply":
            gl.glBlendFunc(gl.GL_DST_COLOR, gl.GL_ONE_MINUS_SRC_ALPHA)
        elif blending in ("linear-dodge", "add"):
            gl.glBlendFunc(gl.GL_ONE, gl.GL_ONE)
        elif blending == "subtract":
            gl.glBlendEquation(gl.GL_FUNC_REVERSE_SUBTRACT)
            gl.glBlendFunc(gl.GL_ONE, gl.GL_ONE)
        else:
            gl.glBlendFunc(gl.GL_ONE, gl.GL_ONE_MINUS_SRC_ALPHA)
        self.draw_blit(self.blit_program, content, (0, 0, 1, 1), opacity)
        gl.glBlendEquation(gl.GL_FUNC_ADD)
        gl.glDisable(gl.GL_BLEND)
        return comp

    def read_image(self, comp, out_w, out_h, od):
        cropped = self.acquire(out_w, out_h)
        self.bind(cropped)
        gl.glDisable(gl.GL_BLEND)
        self.draw_blit(self.blit_program, comp, self.crop_rect(od), 1)
        gl.glPixelStorei(gl.GL_PACK_ALIGNMENT, 1)
        pixels = gl.glReadPixels(0, 0, out_w, out_h, gl.GL_RGBA,
                                 gl.GL_UNSIGNED_BYTE)
        self.release(cropped)
        arr = np.frombuffer(pixels, dtype=np.uint8).reshape(out_h, out_w, 4)
        # Baris pertama readPixels = baris bawah FBO = baris atas gambar.
        if self.opts.get("flip_pipeline"):
            arr = arr[::-1]
        return Image.fromarray(arr[:, :, :3].copy(), "RGB")


def render_frame(data, frame, out_w, out_h, opts_in=None):
    opts = dict(DEFAULT_OPTS)
    opts.update(opts_in or {})
    plan = parse_job(data["job"], opts)
    engine = Engine(data["shaders"], data["live_text"], opts,
                    data.get("base"))
    od = engine.overdraw_at(plan["root"], frame, data["tracks"])
    comp = engine.render_scene(plan["root"], frame, out_w, out_h,
                               data["images"], data["tracks"])
    img = engine.read_image(comp, out_w, out_h, od)
    engine.release(comp)
    return img, plan, sorted(engine.failed_shaders)
