# PlatformIO pre-script of the boards without effects by the LED map (SUPPORT_MAP_EFFECTS=0, see platformio.ini):
# the file system image is built from a copy of data/ that
# - has no painting page (paint.htm, paint.js): on esp01s it would take more than the two blocks that are kept free
#   for saving the settings, and its effect is not in that firmware;
# - has the scripts and the styles compressed, as <name>.gz: with the texts in two languages they would take those
#   blocks as well. The web server prefers such a file (webFileRead() in src/web.cpp) and the browser unpacks it.
#   The pages stay as they are, the firmware fills in their {{placeholders}}.
import gzip
import os
import shutil

Import("env")  # noqa: F821, given by PlatformIO

source = env.subst("$PROJECT_DATA_DIR")  # noqa: F821
target = os.path.join(env.subst("$BUILD_DIR"), "data")  # noqa: F821

if os.path.isdir(source):
    shutil.rmtree(target, ignore_errors=True)
    shutil.copytree(source, target, ignore=shutil.ignore_patterns("paint.*"))
    for name in os.listdir(target):
        path = os.path.join(target, name)
        if not name.endswith((".js", ".css")):
            continue
        with open(path, "rb") as plain, open(path + ".gz", "wb") as packed:
            # no name and no time inside: the same data/ gives the same image
            with gzip.GzipFile(filename="", mode="wb", compresslevel=9, fileobj=packed, mtime=0) as out:
                shutil.copyfileobj(plain, out)
        os.remove(path)
    env.Replace(PROJECT_DATA_DIR=target)  # noqa: F821
