#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 build-multiplatform/artifacts 里的各平台 jar 装进 app 目录，并打出可发布的 tar.gz。

用法：py -3.14 tools/build-multiplatform-tar.py
产物：build-multiplatform/out/JWH-Launcher-v<ver>-<suffix>.tar.gz
"""
import os
import re
import shutil
import tarfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
BASE = os.path.join(ROOT, "build-multiplatform")
ART = os.path.join(BASE, "artifacts")
OUT = os.path.join(BASE, "out")
STAMP = (2026, 12, 6, 12, 0, 0)

PLATFORMS = [
    ("linux", "JWH-Launcher-linux.jar", "linux-x64"),
    ("macos-arm64", "JWH-Launcher-mac-aarch64.jar", "macos-arm64"),
    ("macos-x64", "JWH-Launcher-mac.jar", "macos-x64"),
]

EXEC_SUFFIXES = (".sh", ".command")


def read_version():
    pom = os.path.join(ROOT, "pom.xml")
    with open(pom, "r", encoding="utf-8") as f:
        text = f.read()
    m = re.search(
        r"<groupId>com\.jwh</groupId>\s*<artifactId>jwh-launcher</artifactId>\s*<version>\s*([^<\s]+)\s*</version>",
        text,
    )
    if not m:
        raise SystemExit("无法从 pom.xml 解析版本号")
    return m.group(1).strip()


def mode_for(name, is_dir):
    if is_dir:
        return 0o755
    if name.lower().endswith(EXEC_SUFFIXES):
        return 0o755
    return 0o644


def add_tree(tf, src_dir, arc_root):
    entries = []
    for dirpath, dirnames, filenames in os.walk(src_dir):
        dirnames.sort()
        rel_dir = os.path.relpath(dirpath, src_dir)
        entries.append((dirpath, rel_dir, True))
        for fn in sorted(filenames):
            entries.append((os.path.join(dirpath, fn), os.path.join(rel_dir, fn) if rel_dir != "." else fn, False))
    entries.sort(key=lambda e: (e[1], not e[2]))

    for full, rel, is_dir in entries:
        arc = arc_root + "/" + ("" if rel == "." else rel.replace("\\", "/"))
        arc = arc.rstrip("/") if is_dir else arc
        if is_dir and rel == ".":
            arc = arc_root
        info = tarfile.TarInfo(arc + ("/" if is_dir else ""))
        info.mtime = int(__import__("time").mktime(STAMP + (0, 0, -1)))
        info.uid = 0
        info.gid = 0
        info.uname = "root"
        info.gname = "root"
        info.mode = mode_for(rel, is_dir)
        if is_dir:
            info.type = tarfile.DIRTYPE
            tf.addfile(info)
        else:
            info.type = tarfile.REGTYPE
            info.size = os.path.getsize(full)
            with open(full, "rb") as fh:
                tf.addfile(info, fh)


def main():
    ver = read_version()
    print("version=" + ver)
    os.makedirs(OUT, exist_ok=True)
    for folder, jar_name, suffix in PLATFORMS:
        app = os.path.join(BASE, folder, "JWH-Launcher")
        src_jar = os.path.join(ART, jar_name)
        if not os.path.isdir(app):
            print("SKIP 目录缺失 " + app)
            continue
        if not os.path.isfile(src_jar):
            print("SKIP jar 缺失 " + src_jar)
            continue
        dst_jar = os.path.join(app, "JWH-Launcher.jar")
        shutil.copyfile(src_jar, dst_jar)
        out_name = "JWH-Launcher-v{}-{}.tar.gz".format(ver, suffix)
        out_path = os.path.join(OUT, out_name)
        if os.path.exists(out_path):
            os.remove(out_path)
        with tarfile.open(out_path, "w:gz") as tf:
            add_tree(tf, app, "JWH-Launcher")
        print("TAR {} size={}".format(out_name, os.path.getsize(out_path)))
    print("DONE")


if __name__ == "__main__":
    main()
