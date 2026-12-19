#!/usr/bin/env python3
"""Unduh data uji fidelity ke cache lokal (tidak di-commit).

Untuk tiap template: job JSON, tracks, shader .frag, aset gambar
(slot default + media bawaan + liveText), dan preview MP4 referensi.
Foto slot default yang sama dipakai renderer simulasi, jadi diff
terhadap preview adalah diff struktur/efek, bukan beda foto.
"""
import json
import os
import subprocess
import sys

BASE = "https://templateviral.web.id"
CACHE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "cache")

# 295 (kasus user) + 20 AM tersebar merata di katalog (inventaris 19 Des 2026).
SAMPLE_IDS = ["295", "208", "292", "222", "340", "65", "353", "107", "260",
              "611", "608", "1901", "2422", "338", "2675", "1146", "347",
              "103", "7733", "9100", "194"]


def get(url):
    # curl, bukan urllib: server memutus koneksi urllib di tengah body.
    out = subprocess.run(
        ["curl", "-sL", "--fail", "--retry", "3", "-A",
         "MeowkitApp/0.5.0 (Android)", url],
        capture_output=True, timeout=120)
    if out.returncode != 0:
        raise RuntimeError(f"curl {url} gagal: {out.stderr.decode()[:200]}")
    return out.stdout


def save(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(data)


def asset_files(job):
    """Semua file aset yang dirujuk scene: slot, media, liveText, effectImages."""
    scene = job.get("scene") or {}
    files = set()
    if scene.get("tracks"):
        files.add(scene["tracks"])
    if scene.get("liveText"):
        files.add(scene["liveText"])
    for f in (scene.get("shaders") or {}).values():
        files.add(f)
    for f in (scene.get("effectImages") or {}).values():
        if isinstance(f, str):
            files.add(f)

    def walk(sc):
        for layer in sc.get("layers") or []:
            content = layer.get("content") or {}
            media = content.get("media") or {}
            if media.get("file"):
                files.add(media["file"])
            sdf = content.get("sdf") or {}
            for f in sdf.get("files") or []:
                files.add(f)
            if content.get("scene"):
                walk(content["scene"])

    if scene.get("root"):
        walk(scene["root"])
    return sorted(files)


def fetch_template(tid, force=False):
    out = os.path.join(CACHE, tid)
    job_path = os.path.join(out, "job.json")
    if os.path.exists(job_path) and not force:
        job = json.load(open(job_path))
    else:
        raw = get(f"{BASE}/api/t/{tid}/job")
        save(job_path, raw)
        job = json.loads(raw)
    if job.get("engine") != "am":
        print(tid, "engine", job.get("engine"), "- dilewati (bukan AM)")
        return False
    for f in asset_files(job):
        dest = os.path.join(out, "am", f)
        if os.path.exists(dest) and not force:
            continue
        try:
            save(dest, get(f"{BASE}/api/t/{tid}/am/{f}"))
        except Exception as e:
            print(tid, "aset gagal", f, e)
    preview = os.path.join(out, "preview.mp4")
    if not os.path.exists(preview) or force:
        try:
            save(preview, get(f"{BASE}/api/t/{tid}/preview"))
        except Exception as e:
            print(tid, "preview gagal", e)
    print(tid, "ok", job.get("meta", {}).get("title", "")[:50])
    return True


if __name__ == "__main__":
    ids = sys.argv[1:] or SAMPLE_IDS
    force = "--force" in ids
    ids = [i for i in ids if i != "--force"]
    ok = sum(1 for tid in ids if fetch_template(tid, force))
    print(f"{ok}/{len(ids)} template AM siap di {CACHE}")
