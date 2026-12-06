import zipfile, os, time, shutil

ROOT = r"C:\Users\33095\Doubao\chats\2026-10-21\new-chat\jwh-launcher"
SRC = os.path.join(ROOT, "target", "JWH-Launcher.jar")
ART = os.path.join(ROOT, "build-multiplatform", "artifacts")
M2 = os.path.join(os.environ["USERPROFILE"], ".m2", "repository", "org", "openjfx")
VER = "21.0.5"
STAMP = (2026, 12, 6, 12, 0, 0)

PLAT = {
    "linux": ("JWH-Launcher-linux.jar", "linux"),
    "mac-aarch64": ("JWH-Launcher-mac-aarch64.jar", "mac-aarch64"),
    "mac-x64": ("JWH-Launcher-mac.jar", "mac"),
    "win": ("JWH-Launcher-win.jar", "win"),
}


def native_ext(name):
    low = name.lower()
    return low.endswith((".dll", ".so", ".dylib"))


def platform_root_natives(plat):
    out = {}
    for a in ["base", "graphics", "controls", "media"]:
        p = os.path.join(M2, "javafx-" + a, VER, "javafx-{}-{}-{}.jar".format(a, VER, plat))
        with zipfile.ZipFile(p) as z:
            for n in z.namelist():
                if "/" not in n and native_ext(n) and not n.endswith("/"):
                    out[n] = z.read(n)
    return out


os.makedirs(ART, exist_ok=True)
with zipfile.ZipFile(SRC) as zs:
    src_names = zs.namelist()
    src_info = {i.filename: i for i in zs.infolist()}
    dropped = [n for n in src_names if "/" not in n and native_ext(n)]
    keep = [n for n in src_names if n not in set(dropped)]
    print("src entries={} root-natives-dropped={}".format(len(src_names), len(dropped)))

    for key, (out_name, plat) in PLAT.items():
        add = platform_root_natives(plat)
        outp = os.path.join(ART, out_name)
        tmp = outp + ".tmp"
        if os.path.exists(tmp):
            os.remove(tmp)
        with zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as zo:
            for n in keep:
                data = zs.read(n)
                zi = zipfile.ZipInfo(n, date_time=STAMP)
                src = src_info[n]
                zi.external_attr = src.external_attr
                zi.compress_type = zipfile.ZIP_DEFLATED
                zo.writestr(zi, data)
            for n, data in add.items():
                zi = zipfile.ZipInfo(n, date_time=STAMP)
                zi.external_attr = 0o644 << 16
                zi.compress_type = zipfile.ZIP_DEFLATED
                zo.writestr(zi, data)
        if os.path.exists(outp):
            os.remove(outp)
        os.rename(tmp, outp)
        with zipfile.ZipFile(outp) as zc:
            names = zc.namelist()
            so = len([x for x in names if x.endswith(".so")])
            dy = len([x for x in names if x.endswith(".dylib")])
            dl = len([x for x in names if x.endswith(".dll") and "/" not in x])
            bad = zc.testzip()
            ver = ""
            for x in names:
                if x.endswith("version.properties"):
                    ver = zc.read(x).decode("utf-8", "replace").strip().replace("\n", " | ")
        print("{:32s} size={:>9d} entries={} rootso={} rootdylib={} rootdll={} testzip={} ver={}".format(
            out_name, os.path.getsize(outp), len(names), so, dy, dl, bad, ver))
print("DONE")
