# PlatformIO pre-script of the boards without effects by the LED map (SUPPORT_MAP_EFFECTS=0, see platformio.ini):
# the file system image is built from a copy of data/ that has no painting page (paint.htm, paint.js). On esp01s
# the page would take more than the two blocks that are kept free for saving the settings, and its effect is not
# in that firmware.
import os
import shutil

Import("env")  # noqa: F821, given by PlatformIO

source = env.subst("$PROJECT_DATA_DIR")  # noqa: F821
target = os.path.join(env.subst("$BUILD_DIR"), "data")  # noqa: F821

if os.path.isdir(source):
    shutil.rmtree(target, ignore_errors=True)
    shutil.copytree(source, target, ignore=shutil.ignore_patterns("paint.*"))
    env.Replace(PROJECT_DATA_DIR=target)  # noqa: F821
