"""Check final Android artifacts, not CMake settings or intermediate libraries."""
import argparse
from collections import Counter
from pathlib import Path
import struct
import zipfile


PAGE = 16384
MACHINES = {"armeabi-v7a": (1, 40), "x86": (1, 3), "arm64-v8a": (2, 183), "x86_64": (2, 62)}


def check_elf(data, abi):
    elf_class, machine = MACHINES[abi]
    if data[:6] != b"\x7fELF" + bytes((elf_class, 1)) or struct.unpack_from("<H", data, 18)[0] != machine:
        raise ValueError("ELF class, encoding or machine does not match ABI")
    if elf_class == 2:
        offset, = struct.unpack_from("<Q", data, 32)
        size, count = struct.unpack_from("<HH", data, 54)
        expected_size, fmt = 56, "<IIQQQQQQ"
        normalize = lambda p: (p[0], p[1], p[2], p[3], p[5], p[6], p[7])
    else:
        offset, = struct.unpack_from("<I", data, 28)
        size, count = struct.unpack_from("<HH", data, 42)
        expected_size, fmt = 32, "<IIIIIIII"
        normalize = lambda p: (p[0], p[6], p[1], p[2], p[4], p[5], p[7])
    if size != expected_size or offset + size * count > len(data):
        raise ValueError("invalid ELF program header table")
    headers = [normalize(header) for header in struct.iter_unpack(fmt, data[offset:offset + size * count])]
    loads = [header for header in headers if header[0] == 1]
    if not loads or any(align < PAGE or align & (align - 1) or (addr - pos) % align or
                        filesz > memsz or pos + filesz > len(data)
                        for _, _, pos, addr, filesz, memsz, align in loads):
        raise ValueError("invalid or incompatible PT_LOAD layout")
    for kind, _, _, addr, _, memsz, _ in headers:
        if kind == 0x6474e552 and memsz:
            end = addr + memsz
            if end % PAGE and not any(load_addr <= addr and load_addr + load_memsz == end
                                      for _, _, _, load_addr, _, load_memsz, _ in loads):
                raise ValueError("RELRO neither ends on a 16 KiB boundary nor is a load segment suffix")


def check_archive(path, module_abi=None):
    with path.open("rb") as raw, zipfile.ZipFile(path) as archive:
        names = Counter(archive.namelist())
        if module_abi:
            entries = [(name, module_abi) for name in (f"zygisk/{module_abi}.so", "bin/srx_daemon")]
        else:
            entries = [(name, name.split("/")[1]) for name in names
                       if name.startswith("lib/") and name.endswith(".so") and len(name.split("/")) == 3]
            if not {"x86_64", "arm64-v8a"} <= {abi for _, abi in entries}:
                raise ValueError(f"{path}: missing 64-bit manager libraries")
        for name, abi in entries:
            if names[name] != 1 or abi not in MACHINES:
                raise ValueError(f"{path}: missing, duplicate or unsupported {name}")
            info = archive.getinfo(name)
            if not module_abi and info.compress_type == zipfile.ZIP_STORED:
                raw.seek(info.header_offset + 26)
                lengths = struct.unpack("<HH", raw.read(4))
                if (info.header_offset + 30 + sum(lengths)) % PAGE:
                    raise ValueError(f"{path}: unaligned stored library {name}")
            try:
                check_elf(archive.read(info), abi)
            except (ValueError, struct.error) as error:
                raise ValueError(f"{path}: {name}: {error}") from error


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--module-abi", choices=("arm64-v8a", "x86_64"))
    args = parser.parse_args()
    check_archive(args.archive, args.module_abi)
