#!/usr/bin/env python3
"""Verify the pinned gomobile Java contract and real ELF architectures in a native AAR."""
from __future__ import annotations

import argparse
import hashlib
import io
from pathlib import Path
import struct
from zipfile import ZipFile


def class_methods(blob: bytes) -> set[tuple[str, str]]:
    data = io.BytesIO(blob)

    def read(fmt: str):
        raw = data.read(struct.calcsize(fmt))
        if len(raw) != struct.calcsize(fmt):
            raise ValueError("Truncated Java class")
        return struct.unpack(fmt, raw)[0]

    if read(">I") != 0xCAFEBABE:
        raise ValueError("Invalid Java class magic")
    data.read(4)  # minor and major version
    pool = [None] * read(">H")
    index = 1
    while index < len(pool):
        tag = read(">B")
        if tag == 1:
            pool[index] = data.read(read(">H")).decode("utf-8", errors="replace")
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            data.read(4)
        elif tag in (5, 6):
            data.read(8)
            index += 1
        elif tag in (7, 8, 16, 19, 20):
            data.read(2)
        elif tag == 15:
            data.read(3)
        else:
            raise ValueError(f"Unknown Java constant-pool tag {tag}")
        index += 1
    data.read(6)  # access flags, this class, superclass
    data.read(read(">H") * 2)  # interfaces

    def skip_attributes():
        for _ in range(read(">H")):
            data.read(2)
            data.read(read(">I"))

    for _ in range(read(">H")):  # fields
        data.read(6)
        skip_attributes()
    methods = set()
    for _ in range(read(">H")):
        read(">H")  # access flags
        name, descriptor = pool[read(">H")], pool[read(">H")]
        methods.add((str(name), str(descriptor)))
        skip_attributes()
    return methods


def verify(path: Path) -> list[str]:
    checks = []
    with ZipFile(path) as archive:
        bad = archive.testzip()
        if bad:
            raise ValueError(f"Corrupt AAR entry: {bad}")
        for abi, machine in (("arm64-v8a", 183), ("x86_64", 62)):
            name = f"jni/{abi}/libbox.so"
            with archive.open(name) as stream:
                header = stream.read(4096)
            if header[:6] != b"\x7fELF\x02\x01":
                raise ValueError(f"{name}: expected ELF64 little-endian")
            actual = struct.unpack_from("<H", header, 18)[0]
            if actual != machine:
                raise ValueError(f"{name}: ELF architecture {actual}, expected {machine}")
            phoff = struct.unpack_from("<Q", header, 32)[0]
            phentsize, phnum = struct.unpack_from("<HH", header, 54)
            if phoff + phentsize * phnum > len(header):
                raise ValueError(f"{name}: program headers exceed validation window")
            loads = []
            for index in range(phnum):
                offset = phoff + index * phentsize
                if struct.unpack_from("<I", header, offset)[0] == 1:  # PT_LOAD
                    loads.append(struct.unpack_from("<Q", header, offset + 48)[0])
            if not loads:
                raise ValueError(f"{name}: no loadable ELF segments")
            if any(align < 16384 for align in loads):
                raise ValueError(f"{name}: load segments lack Android 16 KB page alignment: {loads}")
            checks.append(f"{abi}: ELF64 machine={actual}, 16 KB load alignment verified")
        with ZipFile(io.BytesIO(archive.read("classes.jar"))) as classes:
            prefix = "io/nekohasekai/libbox/"
            required = {
                "Libbox": {
                    ("version", "()Ljava/lang/String;"),
                    ("checkConfig", "(Ljava/lang/String;)V"),
                    ("setup", "(Lio/nekohasekai/libbox/SetupOptions;)V"),
                    ("newStandaloneCommandClient", "()Lio/nekohasekai/libbox/CommandClient;"),
                },
                "CommandServer": {
                    ("<init>", "(Lio/nekohasekai/libbox/CommandServerHandler;Lio/nekohasekai/libbox/PlatformInterface;)V"),
                    ("bridgeRoutingMode", "()Ljava/lang/String;"),
                    ("bridgeCloseWithTrafficTotals", "()Lio/nekohasekai/libbox/StatusMessage;"),
                    ("newBridgeProber", "()Lio/nekohasekai/libbox/BridgeProber;"),
                    ("bridgeURLTest", "(Ljava/lang/String;Ljava/lang/String;J)J"),
                    ("start", "()V"),
                    ("startOrReloadService", "(Ljava/lang/String;Lio/nekohasekai/libbox/OverrideOptions;)V"),
                    ("closeService", "()V"),
                    ("close", "()V"),
                },
                "BridgeProber": {
                    ("urlTest", "(Ljava/lang/String;Ljava/lang/String;J)J"),
                    ("cancel", "()V"),
                },
                "Connection": {("getRuleOrdinal", "()I")},
                "CommandClient": {
                    ("selectOutbound", "(Ljava/lang/String;Ljava/lang/String;)V"),
                    ("closeConnections", "()V"),
                },
            }
            for name, expected in required.items():
                actual = class_methods(classes.read(prefix + name + ".class"))
                missing = expected - actual
                if missing:
                    raise ValueError(f"{name}: missing JNI binding methods {sorted(missing)}")
                checks.append(f"{name}: required gomobile methods verified")
            if "go/Seq.class" not in classes.namelist():
                raise ValueError("Missing gomobile runtime go.Seq")
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest() if hasattr(hashlib, "file_digest") else hashlib.sha256(stream.read()).hexdigest()
    checks.append(f"SHA-256 {digest}")
    return checks


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aar", nargs="?", type=Path, default=Path("app/libs/libbox.aar"))
    args = parser.parse_args()
    try:
        print("\n".join(verify(args.aar)))
    except (ValueError, OSError, KeyError) as error:
        parser.exit(1, f"Native AAR validation failed: {error}\n")
