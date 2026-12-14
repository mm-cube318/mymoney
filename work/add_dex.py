import sys
import zipfile

src, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]

with zipfile.ZipFile(src) as zin:
    infos = zin.infolist()
    data = {i.filename: zin.read(i.filename) for i in infos}

with zipfile.ZipFile(out, "w") as zout:
    for info in infos:
        if info.filename == "classes.dex":
            continue
        zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
        zi.compress_type = zipfile.ZIP_STORED if info.filename == "resources.arsc" else zipfile.ZIP_DEFLATED
        zi.external_attr = info.external_attr
        zi.internal_attr = info.internal_attr
        zi.create_system = info.create_system
        zout.writestr(zi, data[info.filename])
    with open(dex, "rb") as f:
        zi = zipfile.ZipInfo("classes.dex", date_time=(1980, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.external_attr = 0o644 << 16
        zout.writestr(zi, f.read())

print("rebuilt apk with classes.dex ->", out)
