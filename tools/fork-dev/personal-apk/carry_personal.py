"""Copy the wallpaper, pocket labels and No-Intro lists of an earlier personal APK into the APK being built (in place,
before zip-align and signing). PERSONAL APK ONLY. Usage: python3 carry_personal.py <earlier.apk> <building.apk>
"""
import sys
import zipfile

WANTED = ("assets/personal/wallpaper.png", "assets/personal/labels/", "assets/personal/dats/")


def carry(src, dst):
    with zipfile.ZipFile(src) as old, zipfile.ZipFile(dst, "a") as new:
        have = set(new.namelist())
        added = 0
        for info in old.infolist():
            if info.filename.startswith(WANTED) and info.filename not in have:
                new.writestr(info, old.read(info), compress_type=info.compress_type)
                added += 1
    return added


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    print("carried %d wallpaper/label/list files from the earlier personal APK" % carry(sys.argv[1], sys.argv[2]))
