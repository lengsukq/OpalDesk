#!/usr/bin/env python3
"""Check DEX class isolation and signed plugin release byte consistency."""
import argparse
import hashlib
import os
import base64
from pathlib import Path
import struct
import subprocess
import tempfile
import zipfile

PREFIX = "Lio/github/lengsukq/opaldesk/extensions/"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def classes(dex):
    require(dex[:4] == b"dex\n" and len(dex) >= 112, "Invalid DEX")
    get = lambda offset: struct.unpack_from("<I", dex, offset)[0]
    require(get(32) == len(dex) and get(36) == 112 and get(40) == 0x12345678, "Invalid DEX header")
    str_count, str_off = get(56), get(60)
    typ_count, typ_off = get(64), get(68)
    count, off = get(96), get(100)
    names = set()
    for i in range(count):
        typ = get(off + i * 32)
        require(typ < typ_count, "Invalid DEX type")
        index = get(typ_off + typ * 4)
        require(index < str_count, "Invalid DEX string")
        pos = get(str_off + index * 4)
        while dex[pos] & 128:
            pos += 1
        pos += 1
        end = dex.index(0, pos)
        names.add(dex[pos:end].decode("utf-8"))
    return names


def contains_dex_string(dex, value):
    """Check the exact DEX string table, rather than an arbitrary byte substring."""
    count, offset = struct.unpack_from("<II", dex, 56)
    expected = value.encode("ascii")
    for index in range(count):
        pos, = struct.unpack_from("<I", dex, offset + index * 4)
        while dex[pos] & 128:
            pos += 1
        pos += 1
        if dex[pos:pos + len(expected) + 1] == expected + b"\0":
            return True
    return False


def package(path, expected, key):
    data = path.read_bytes()
    require(data[:4] == b"OPL1", "Invalid package magic")
    pos = 4

    def ascii_field():
        nonlocal pos
        size = data[pos]
        pos += 1
        value = data[pos:pos + size].decode("ascii")
        pos += size
        return value

    identity = ascii_field()
    version, api = struct.unpack_from(">qi", data, pos)
    pos += 12
    abi = ascii_field()
    size, = struct.unpack_from(">q", data, pos)
    pos += 8
    digest = ascii_field()
    sig_size, = struct.unpack_from(">H", data, pos)
    pos += 2
    signature = data[pos:pos + sig_size]
    pos += sig_size
    payload = data[pos:]
    require(identity == expected and api == 1 and version > 0, "Wrong plugin identity/API/version")
    require(abi == ("arm64-v8a" if expected == "moonlight" else "any"), "Wrong ABI")
    require(path.with_name(path.name + ".manifest").read_bytes() == data[:pos], "Sidecar mismatch")
    require(size == len(payload) and digest == hashlib.sha256(payload).hexdigest(), "Digest mismatch")
    canonical = f"OpalDeskPlugin/1\n{identity}\n{version}\n{api}\n{abi}\n{size}\n{digest}\n".encode("ascii")
    with tempfile.TemporaryDirectory() as tmp:
        sig_path = Path(tmp) / "signature"
        sig_path.write_bytes(signature)
        subprocess.run(["openssl", "dgst", "-sha256", "-verify", str(key), "-signature", str(sig_path)],
                       input=canonical, check=True, capture_output=True)
    require(payload[:4] == b"OPC2", "Wrong code payload")
    dex_size, native_size = struct.unpack_from(">II", payload, 4)
    require(12 + dex_size + native_size == len(payload), "Bad code section sizes")
    dex = payload[12:12 + dex_size]
    native = payload[12 + dex_size:]
    names = classes(dex)
    entry = PREFIX + ("moonlight/MoonlightExtensionImpl;" if expected == "moonlight" else "ipv6/Ipv6ExtensionImpl;")
    require(entry in names, "Missing plugin entry")
    # D8 emits this synthetic annotation for desugared lambda metadata.
    unexpected = names - {"Lcom/android/tools/r8/annotations/LambdaMethod;"}
    codec_prefix = "Lio/github/jaredmdobson/concentus/"
    require(all(name.startswith(PREFIX + expected + "/") or
                (expected == "moonlight" and name.startswith(codec_prefix)) for name in unexpected),
            "Unexpected class in plugin: " + repr(sorted(unexpected)))
    if expected == "moonlight":
        require(codec_prefix + "OpusEncoder;" in names, "Moonlight Java codec missing")
        for cls in ("GameStreamControlServer", "GameStreamDesktopSession", "GameStreamVideoPacketizer",
                    "GameStreamAudioSender", "GameStreamInputDecoder", "LanDiscovery"):
            require(PREFIX + "moonlight/" + cls + ";" in names, "Moonlight implementation missing: " + cls)
        require(native[:6] == b"\x7fELF\x02\x01" and native[16:20] == b"\x03\x00\xb7\x00", "Bad native ELF")
    else:
        require(not native, "IPv6 must not contain native code")
        require(len(data) <= 256 * 1024, "IPv6 package exceeds Helper transfer bound")
        for cls in ("DdnsProviderImpl", "DdnsSignatures"):
            require(PREFIX + "ipv6/" + cls + ";" in names, "IPv6 Helper implementation missing: " + cls)
    print(f"{expected}: {len(names)} DEX classes, {len(dex)} DEX bytes, {len(native)} native bytes; signed manifest verified")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--core", required=True, type=Path)
    for name in ("moonlight", "ipv6", "key"):
        parser.add_argument("--" + name, type=Path)
    parser.add_argument("--helper", type=Path)
    parser.add_argument("--core-only", action="store_true", help="Verify the actual official APK and daemon without staged plugin packages")
    parser.add_argument("--verify-trust-key", action="store_true", help="Require the configured plugin public key in the actual DEX files")
    args = parser.parse_args()
    if args.core_only:
        if not args.helper or any((args.moonlight, args.ipv6, args.key)):
            parser.error("--core-only requires --helper and no plugin package arguments")
    elif not all((args.moonlight, args.ipv6, args.key)):
        parser.error("--moonlight, --ipv6 and --key are required unless --core-only is used")
    expected_key = None
    if args.verify_trust_key:
        expected_key = os.environ.get("ORG_GRADLE_PROJECT_officialPluginPublicKey", "").strip()
        require(expected_key and base64.b64decode(expected_key, validate=True), "Expected plugin public key is missing or invalid")
    with zipfile.ZipFile(args.core) as archive:
        names = set()
        require(not any(name.endswith("libopal_enet.so") for name in archive.namelist()), "Native plugin bundled in core")
        for name in archive.namelist():
            if name.endswith(".dex"):
                names.update(classes(archive.read(name)))
        require(names, "Missing core DEX")
        if expected_key:
            require(any(contains_dex_string(archive.read(n), expected_key) for n in archive.namelist() if n.endswith(".dex")),
                    "Daemon plugin trust key does not match expected key")
        require(not any(name.startswith(PREFIX) for name in names), "Plugin implementation bundled in core")
        require(not any(name.startswith("Lio/github/jaredmdobson/concentus/") for name in names), "Concentus bundled in core")
        for cls in ("GameStreamControlServer", "GameStreamControlApi", "GameStreamPairingCoordinator",
                    "GameStreamPairingExchange", "GameStreamTrustStore", "GameStreamDesktopSession",
                    "GameStreamVideoPacketizer", "GameStreamAudioSender", "GameStreamInputDecoder", "LanDiscovery"):
            require(not any(name.endswith("/" + cls + ";") for name in names), "Moonlight control code bundled in core")
        print("Official core: plugin classes, Java codec and Moonlight native library excluded")
    if args.helper:
        with zipfile.ZipFile(args.helper) as archive:
            require(archive.read("assets/opaldesk.jar") == args.core.read_bytes(),
                    "APK contains a stale or different daemon JAR")
            helper_names = set()
            for name in archive.namelist():
                if name.startswith("classes") and name.endswith(".dex"):
                    helper_names.update(classes(archive.read(name)))
            require(helper_names, "Missing Helper DEX")
            if expected_key:
                require(any(contains_dex_string(archive.read(n), expected_key) for n in archive.namelist() if n.startswith("classes") and n.endswith(".dex")),
                        "Helper plugin trust key does not match expected key")
            require(not any(name.startswith(PREFIX) or "/ddns/DdnsSignatures" in name for name in helper_names),
                    "Plugin provider implementation bundled in Helper")
            abi = "Lio/github/lengsukq/opaldesk/daemon/plugin/sdk/DdnsProviderExtension"
            for suffix in ("", "$Config", "$Request", "$Transport", "$Failure"):
                require(abi + suffix + ";" in helper_names, "Helper plugin ABI missing: " + suffix)
            print("Official Helper: provider implementation excluded; shared contract present")
    if not args.core_only:
        package(args.moonlight, "moonlight", args.key)
        package(args.ipv6, "ipv6", args.key)


if __name__ == "__main__":
    main()
