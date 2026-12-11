#!/usr/bin/env python3
"""Release-time 16 KiB page-size gate for Android APKs (stdlib only, read-only).

Checks, per ABI:
  * ELF PT_LOAD alignment: every LOAD segment of a 64-bit library must have
    p_align >= 16384 and (p_vaddr - p_offset) % 16384 == 0.
  * PT_GNU_RELRO tail: the RELRO segment end rounded up to 16 KiB must not
    overlap any writable LOAD segment.
  * ZIP placement for stored entries: data offset % 16384 == 0 (deflated
    entries, used with legacy packaging, are reported as not zip-graded).
  * Optionally the official zipalign check (--require-zipalign):
    `zipalign -c -P 16 -v 4 <apk>` must pass.

ELF32 libraries are reported but not graded (16 KiB applies to 64-bit ABIs).

Usage: verify-16k-apk.py [--abi arm64-v8a,x86_64] [--require-zipalign] [--json] APK
Exit: 0 pass, 1 gate failure, 2 usage / I/O / no graded libraries for an ABI.

Adapted from the offline audit verifier used for NOVA-ALIGN-SOURCE-01
(align16k_verify.py, SHA-256 06e1a853d8416a03ccf16ad60d30b1c8d8b6b504af62b0ba22cb296caf75df6e),
extended with the RELRO-tail check from the AMR independent grade.
"""

import argparse
import hashlib
import json
import shutil
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

PAGE16 = 16384
PT_LOAD = 1
PT_GNU_RELRO = 0x6474E552
PF_W = 0x2
MACHINE_64 = {183: "AArch64", 62: "x86-64"}


def parse_elf(head: bytes, sha: str, total_size: int) -> dict:
    out = {"sha256": sha, "size": total_size}
    if len(head) < 16 or head[:4] != b"\x7fELF":
        out["error"] = "not_elf"
        return out
    ei_class, ei_data = head[4], head[5]
    if ei_data != 1:
        out["error"] = "non_little_endian_unsupported"
        return out
    if ei_class == 1:  # ELF32: report only, 16K grading is for 64-bit ABIs
        if len(head) < 52:
            out["error"] = "truncated_header"
            return out
        e_machine, = struct.unpack_from("<H", head, 18)
        e_phoff, = struct.unpack_from("<I", head, 28)
        e_phentsize, e_phnum = struct.unpack_from("<HH", head, 42)
        out["machine"] = e_machine
        out["graded_16k"] = False
        out["pt_load"] = []
        for i in range(e_phnum):
            p_type, p_offset, _pv, _pp, p_filesz, p_memsz, p_flags, p_align = struct.unpack_from(
                "<IIIIIIII", head, e_phoff + i * e_phentsize)
            if p_type == PT_LOAD:
                out["pt_load"].append({"index": i, "flags": p_flags, "p_offset": p_offset,
                                        "p_filesz": p_filesz, "p_memsz": p_memsz, "p_align": p_align})
        out["elf_16k_ok"] = None
        return out
    if ei_class != 2:
        out["error"] = f"elf_class_{ei_class}_unsupported"
        return out
    if len(head) < 64:
        out["error"] = "truncated_header"
        return out
    e_machine, = struct.unpack_from("<H", head, 18)
    e_phoff, = struct.unpack_from("<Q", head, 32)
    e_phentsize, e_phnum = struct.unpack_from("<HH", head, 54)
    out["machine"] = e_machine
    out["machine_name"] = MACHINE_64.get(e_machine, str(e_machine))
    out["graded_16k"] = e_machine in MACHINE_64
    if e_phoff + e_phentsize * e_phnum > len(head):
        if e_phoff >= len(head):
            out["error"] = "program_headers_outside_head"
            return out
        e_phnum = (len(head) - e_phoff) // e_phentsize if e_phentsize else 0
    loads, relro_ends = [], []
    for i in range(e_phnum):
        p_type, p_flags, p_offset, p_vaddr, _paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", head, e_phoff + i * e_phentsize)
        if p_type == PT_LOAD:
            loads.append({
                "index": i, "flags": p_flags, "p_offset": p_offset, "p_vaddr": p_vaddr,
                "p_filesz": p_filesz, "p_memsz": p_memsz, "p_align": p_align,
                "align_ok_16k": p_align >= PAGE16,
                "congruent_16k": (p_vaddr - p_offset) % PAGE16 == 0,
            })
        elif p_type == PT_GNU_RELRO:
            relro_ends.append(p_vaddr + p_memsz)
    relro_ok = True
    for end in relro_ends:
        rounded = (end + PAGE16 - 1) // PAGE16 * PAGE16
        if rounded == end:
            continue
        for seg in loads:
            if not (seg["flags"] & PF_W):
                continue
            lo = max(end, seg["p_vaddr"])
            hi = min(rounded, seg["p_vaddr"] + seg["p_memsz"])
            if lo < hi:
                relro_ok = False
    out["pt_load"] = loads
    out["relro_ends"] = relro_ends
    out["relro_16k_tail_ok"] = relro_ok
    out["elf_16k_ok"] = bool(loads) and relro_ok and all(
        s["align_ok_16k"] and s["congruent_16k"] for s in loads)
    out["max_pt_load_align"] = max((s["p_align"] for s in loads), default=0)
    return out


def zip_data_offset(raw, header_offset: int) -> int:
    raw.seek(header_offset)
    lh = raw.read(30)
    if len(lh) < 30 or lh[:4] != b"PK\x03\x04":
        return -1
    nlen, elen = struct.unpack_from("<HH", lh, 26)
    return header_offset + 30 + nlen + elen


def analyze_apk(path: Path, abis: set) -> dict:
    result = {"apk": str(path), "apk_sha256": None, "abis_requested": sorted(abis), "libs": []}
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    result["apk_sha256"] = h.hexdigest()
    present = set()
    with zipfile.ZipFile(path) as zf, path.open("rb") as raw:
        for info in zf.infolist():
            if not info.filename.endswith(".so") or not info.filename.startswith("lib/"):
                continue
            parts = info.filename.split("/")
            if len(parts) != 3:
                continue
            abi = parts[1]
            present.add(abi)
            if abis and abi not in abis:
                continue
            sha = hashlib.sha256()
            head = bytearray()
            total = 0
            with zf.open(info, "r") as fh:
                while True:
                    chunk = fh.read(1 << 16)
                    if not chunk:
                        break
                    sha.update(chunk)
                    total += len(chunk)
                    if len(head) < 262144:
                        head += chunk[:262144 - len(head)]
            elf = parse_elf(bytes(head), sha.hexdigest(), total)
            stored = info.compress_type == zipfile.ZIP_STORED
            data_off = zip_data_offset(raw, info.header_offset)
            zip16k = (data_off % PAGE16 == 0) if (stored and data_off >= 0) else None
            graded = bool(elf.get("graded_16k"))
            lib_ok = (bool(elf.get("elf_16k_ok")) if graded else True) and (zip16k is not False)
            result["libs"].append({
                "name": info.filename, "abi": abi,
                "compress_type": "stored" if stored else "deflated",
                "zip_data_offset": data_off, "zip_align_16k": zip16k,
                "graded_16k": graded, "lib_ok": lib_ok, "elf": elf,
            })
    result["abis_present"] = sorted(present)
    missing = sorted(set(abis) - present) if abis else []
    ungraded = sorted({l["abi"] for l in result["libs"]
                       if l["abi"] in ("arm64-v8a", "x86_64") and not l["graded_16k"]})
    graded_abis = {l["abi"] for l in result["libs"] if l["graded_16k"]}
    result["failing_libs"] = [l["name"] for l in result["libs"] if not l["lib_ok"]]
    result["all_ok"] = bool(result["libs"]) and not result["failing_libs"] and not missing
    result["errors"] = []
    if missing:
        result["errors"].append(f"requested ABI(s) absent from APK: {missing}")
    if ungraded:
        result["errors"].append(f"no graded 64-bit ELF in ABI(s): {ungraded}")
    if not abis and not graded_abis:
        result["errors"].append("no graded 64-bit libraries found")
    return result


def nova_errors(libs, abis):
    """Check completeness separately from alignment of the files present."""
    machines = {"arm64-v8a": 183, "x86_64": 62}
    if not abis or not set(abis) <= machines.keys():
        return ["Nova checks require explicit arm64-v8a or x86_64 ABI selection"]
    errors = []
    for abi in sorted(abis):
        required = {"libgojni.so", "liblinphone.so", "libmediastreamer2.so", "libsrtp2.so"}
        if abi == "arm64-v8a":
            required.add("libmsamr.so")
        entries = [item for item in libs if item["abi"] == abi]
        for name in sorted(required):
            count = sum(Path(item["name"]).name == name for item in entries)
            if count != 1:
                errors.append(f"{abi}/{name}: expected exactly one copy, found {count}")
        for item in entries:
            if item.get("elf", item).get("machine") != machines[abi]:
                errors.append(f"{item['name']}: invalid ELF or wrong architecture for {abi}")
    return errors


def run_zipalign(apk: Path, zipalign: str) -> subprocess.CompletedProcess:
    return subprocess.run([zipalign, "-c", "-P", "16", "-v", "4", str(apk)],
                          capture_output=True, text=True, timeout=120)


def main(argv) -> int:
    ap = argparse.ArgumentParser(description="16 KiB APK release gate (PT_LOAD/RELRO/ZIP)")
    ap.add_argument("apk", type=Path)
    ap.add_argument("--abi", default=None,
                    help="comma-separated ABI filter, e.g. arm64-v8a,x86_64 (default: all present)")
    ap.add_argument("--require-zipalign", action="store_true",
                    help="also require `zipalign -c -P 16 -v 4` to pass")
    ap.add_argument("--zipalign", default=None, help="path to zipalign (default: $ZIPALIGN or PATH)")
    ap.add_argument("--require-nova-libs", action="store_true")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args(argv[1:])
    abis = {a.strip() for a in args.abi.split(",") if a.strip()} if args.abi else set()
    zipalign_bin = args.zipalign or __import__("os").environ.get("ZIPALIGN") or shutil.which("zipalign")
    if args.require_zipalign and not zipalign_bin:
        print("error: --require-zipalign given but no zipalign binary found "
              "(set --zipalign or $ZIPALIGN)", file=sys.stderr)
        return 2
    try:
        result = analyze_apk(args.apk, abis)
        if args.require_nova_libs:
            result["errors"].extend(nova_errors(result["libs"], abis))
    except (OSError, zipfile.BadZipFile) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    zipalign_ok = None
    if args.require_zipalign:
        proc = run_zipalign(args.apk, zipalign_bin)
        zipalign_ok = proc.returncode == 0
        result["zipalign_ok"] = zipalign_ok
        if not zipalign_ok:
            result["errors"].append("zipalign -c -P 16 -v 4 failed")
    result["verdict_ok"] = result["all_ok"] and not result["errors"]
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        print(f"APK {result['apk']} sha256={result['apk_sha256']} abis={result['abis_present']}")
        for l in result["libs"]:
            elf = l["elf"]
            print(f"  {l['name']} [{l['compress_type']}] zip16k={l['zip_align_16k']} "
                  f"elf16k={elf.get('elf_16k_ok')} relro16k={elf.get('relro_16k_tail_ok')} "
                  f"max_pt_align={elf.get('max_pt_load_align')} sha={elf.get('sha256', '')[:16]} "
                  f"{'OK' if l['lib_ok'] else 'FAIL'}")
            for s in elf.get("pt_load", []):
                if s.get("align_ok_16k") is False or s.get("congruent_16k") is False:
                    print(f"    PT_LOAD#{s['index']} flags={s['flags']} p_align={s['p_align']} "
                          f"p_offset=0x{s['p_offset']:x} p_vaddr=0x{s['p_vaddr']:x} "
                          f"congruent16k={s.get('congruent_16k')}")
        if zipalign_ok is not None:
            print(f"  zipalign -c -P 16 -v 4: {'OK' if zipalign_ok else 'FAIL'}")
        for e in result["errors"]:
            print(f"  ERROR: {e}")
        print(f"VERDICT: {'PASS_16K' if result['verdict_ok'] else 'FAIL_16K'} "
              f"failing={result['failing_libs']}")
    if result["errors"] and not result["failing_libs"] and result["all_ok"] is False:
        return 2
    return 0 if result["verdict_ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
