"""Build the ARM64 RTMP client for the in-app monitor from pinned source."""

from hashlib import sha256
from pathlib import Path
import os
import sys
import subprocess
from tempfile import NamedTemporaryFile
from urllib.request import urlopen
from zipfile import ZipFile


COMMIT = "3af67842f517f9c6bbd22b961878624d0c44b713"
PROJECT = "LibRtmp-Client-for-Android"
REPO = f"https://github.com/ant-media/{PROJECT}"
SOURCE = f"https://codeload.github.com/ant-media/{PROJECT}/zip/{COMMIT}"
DIGEST = "2dc71ded3ac2eceeab74625471095abe4afe4f335236a3edd0465bb1cdc94552"
NATIVE_FILES = ("amf.c", "hashswf.c", "log.c", "parseurl.c", "rtmp.c")


def stage(sdk: Path, cache: Path, work: Path, output: Path, bridge: Path) -> None:
    name = f"{PROJECT}-{COMMIT}/"
    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / f"{COMMIT}.zip"
    if not archive.exists():
        with urlopen(SOURCE, timeout=40) as response:
            data = response.read(2_000_000)
        if sha256(data).hexdigest() != DIGEST:
            raise ValueError("RTMP client source hash mismatch")
        with NamedTemporaryFile(dir=cache, delete=False) as staged:
            staged.write(data)
        temporary = Path(staged.name)
        try:
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    if sha256(archive.read_bytes()).hexdigest() != DIGEST:
        raise ValueError("Cached RTMP client source hash mismatch")

    src = name + "rtmp-client/src/main/cpp/librtmp/"
    native = work / "librtmp"
    native.mkdir(parents=True, exist_ok=True)
    with ZipFile(archive) as bundle:
        for entry in bundle.namelist():
            if entry.startswith(src) and not entry.endswith("/"):
                target = native / entry.removeprefix(src)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(bundle.read(entry))
        licenses = output / "assets" / "licenses" / "rtmp-preview"
        licenses.mkdir(parents=True, exist_ok=True)
        (licenses / "Apache-2.0.txt").write_bytes(bundle.read(name + "LICENSE"))
        (licenses / "librtmp-LGPL-2.1.txt").write_bytes(bundle.read(src + "COPYING"))
        (licenses / "SOURCE.txt").write_text(
            f"Ant Media RTMP client and librtmp: {REPO}/tree/{COMMIT}\n"
            f"Source archive: {SOURCE}\n"
            "RTMP bridge and SIGPIPE suppression patch are in the LONG Virtual Camera source tree.\n"
            "AndroidX Media3 1.11.1 (Android Open Source Project, Apache-2.0):\n"
            "https://github.com/androidx/media/tree/1.11.1\n",
            encoding="utf-8",
        )

    toolchains = sdk / "ndk"
    preferred = toolchains / "27.3.13750724"
    installed = [path for path in toolchains.iterdir()
                 if all(part.isdecimal() for part in path.name.split(".")) and path.is_dir()]
    ndk = preferred if preferred in installed else max(installed,
              key=lambda path: tuple(int(part) for part in path.name.split(".")))
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt"
    host = next((item for item in prebuilt.iterdir() if item.is_dir()
                 and (item / "bin" / ("clang.exe" if os.name == "nt" else "clang")).is_file()))
    compiler = host / "bin" / ("clang.exe" if os.name == "nt" else "clang")
    # Cancelling the Java socket can race a librtmp send on its duplicate.
    rtmp = native / "rtmp.c"
    code = rtmp.read_text(encoding="utf-8")
    blocking_send = "send(sb->sb_socket, buf, len, 0)"
    if code.count(blocking_send) != 1:
        raise ValueError("Unexpected librtmp socket send implementation")
    rtmp.write_text(code.replace(blocking_send, "send(sb->sb_socket, buf, len, MSG_NOSIGNAL)"), encoding="utf-8")
    library = output / "jni" / "arm64-v8a" / "librtmp-jni.so"
    library.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([
        compiler, "--target=aarch64-linux-android27", "-shared", "-O2", "-fPIC", "-DNO_CRYPTO",
        "-I", native,
        "-Wl,-soname,librtmp-jni.so", "-Wl,-z,max-page-size=16384",
        "-Wl,-z,common-page-size=16384", "-Wl,--no-undefined", "-Wl,-s",
        "-o", library, bridge, *(native / name for name in NATIVE_FILES),
    ], check=True)


if __name__ == "__main__":
    stage(*(Path(arg) for arg in sys.argv[1:]))
