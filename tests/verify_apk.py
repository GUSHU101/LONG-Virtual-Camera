"""Verify that the built APK contains the complete, hashed ARM64 payload."""

from hashlib import sha256
from pathlib import Path
from struct import unpack_from
import sys
from zipfile import ZipFile


def verify(apk: Path) -> None:
    prefix = "assets/payload/arm64-v8a/"
    binaries = {"cr_injector", "cr_feed_proc", "libcr_hooks.so"}
    expected = binaries | {"longvc-control.sh"}
    with ZipFile(apk) as archive:
        present = [name.removeprefix(prefix) for name in archive.namelist()
                   if name.startswith(prefix) and not name.endswith("/")]
        if sorted(present) != sorted(expected | {"payload.sha256"}):
            raise ValueError("APK payload has missing, duplicate or unexpected files")
        if any(name.startswith("META-INF/xposed/") or name == "assets/xposed_init"
               for name in archive.namelist()):
            raise ValueError("The Root APK contains Xposed module metadata")
        for name in archive.namelist():
            if name.startswith("classes") and name.endswith(".dex"):
                dex = archive.read(name)
                if b"Lio/github/libxposed/" in dex or b"Lde/robv/android/xposed/" in dex:
                    raise ValueError("The Root APK contains an Xposed API or service dependency")
        records = archive.read(prefix + "payload.sha256").decode().splitlines()
        recorded = set()
        for line in records:
            digest, size, name = line.split()
            if name not in expected or name in recorded:
                raise ValueError(f"Unexpected manifest entry {name!r}")
            data = archive.read(prefix + name)
            if not data or len(data) != int(size) or sha256(data).hexdigest() != digest:
                raise ValueError(f"Size or hash mismatch for {name}")
            if name in binaries and (data[:6] != b"\x7fELF\x02\x01"
                                     or data[18:20] != b"\xb7\x00"):
                raise ValueError(f"{name} is not a little-endian ARM64 ELF binary")
            if name == "longvc-control.sh" and b"\r" in data:
                raise ValueError("Controller script must use LF line endings")
            recorded.add(name)
        if recorded != expected:
            raise ValueError("The APK payload manifest is incomplete")
        proxy = "assets/proxy/arm64-v8a/"
        files = sorted(name.removeprefix(proxy) for name in archive.namelist()
                       if name.startswith(proxy) and not name.endswith("/"))
        if files != ["LICENSE", "SOURCE", "longvc-proxy.sh", "region-locale.dex", "router-dns-probe.dex",
                     "sing-box", "sing-box.sha256"]:
            raise ValueError("APK proxy payload has missing, duplicate or unexpected files")
        core = archive.read(proxy + "sing-box")
        if core[:6] != b"\x7fELF\x02\x01" or core[18:20] != b"\xb7\x00":
            raise ValueError("sing-box is not a little-endian ARM64 ELF binary")
        if sha256(core).hexdigest() != archive.read(proxy + "sing-box.sha256").decode().strip():
            raise ValueError("sing-box hash mismatch")
        launcher = archive.read(proxy + "longvc-proxy.sh")
        if not launcher.startswith(b"#!/system/bin/sh\n") or b"\r" in launcher:
            raise ValueError("Proxy controller script must use LF line endings")
        if b"# LONGVC_ROUTE_CHECKER" in launcher or b"function cover(bits," not in launcher:
            raise ValueError("Proxy controller is missing its embedded route checker")
        if b"# LONGVC_FIREWALL_CHECKER" in launcher or b"function chain_key(" not in launcher:
            raise ValueError("Proxy controller is missing its embedded firewall checker")
        locale = archive.read(proxy + "region-locale.dex")
        if not locale.startswith(b"dex\n") or sha256(locale).hexdigest().encode() not in launcher:
            raise ValueError("Proxy controller cannot verify its system language helper")
        dns_probe = archive.read(proxy + "router-dns-probe.dex")
        if not dns_probe.startswith(b"dex\n") or sha256(dns_probe).hexdigest().encode() not in launcher:
            raise ValueError("Proxy controller cannot verify its router DNS helper")
        if b"GNU GENERAL PUBLIC LICENSE" not in archive.read(proxy + "LICENSE"):
            raise ValueError("Missing sing-box license")
        if b"https://github.com/SagerNet/sing-box/tree/" not in archive.read(proxy + "SOURCE"):
            raise ValueError("Missing sing-box source information")
        preview = archive.read("lib/arm64-v8a/librtmp-jni.so")
        if preview[:6] != b"\x7fELF\x02\x01" or preview[18:20] != b"\xb7\x00":
            raise ValueError("The preview library is not a little-endian ARM64 ELF binary")
        phoff = unpack_from("<Q", preview, 32)[0]
        entry_size, num_entries = unpack_from("<HH", preview, 54)
        loads = [offset for offset in range(phoff, phoff + num_entries * entry_size, entry_size)
                 if unpack_from("<I", preview, offset)[0] == 1]
        if not loads or any(unpack_from("<Q", preview, offset + 48)[0] < 16_384 for offset in loads):
            raise ValueError("The preview library does not support 16 KiB page alignment")
        license_path = "assets/licenses/rtmp-preview/"
        for name in ("Apache-2.0.txt", "librtmp-LGPL-2.1.txt", "SOURCE.txt"):
            if not archive.read(license_path + name):
                raise ValueError(f"Missing RTMP preview attribution: {name}")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
    print("Root-only APK, camera and proxy ARM64 payloads, SHA-256 manifests, and RTMP preview library verified")
