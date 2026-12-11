#!/usr/bin/env python3
"""Pre-compilation 16 KiB gate for resolved prebuilt native inputs.

Inspects every native library reachable *before* app compilation:
  * directories (e.g. jniLibs source dirs) -- scanned recursively for *.so
  * .aar / .apk / .zip artifacts -- entries lib/<abi>/*.so and jni/<abi>/*.so
  * bare .so files
ABI is taken from the lib/<abi>/ or jni/<abi>/ path element, else inferred
from the ELF machine. Only shipped 64-bit ABIs are graded (--abi list; with
no --abi, every 64-bit ABI present is graded -- strictly fail-closed).
ELF32 libraries are reported, not graded. Unreadable archives, unparseable
ELFs, or a requested ABI with no graded library are failures (exit 1/2),
never silent skips.

This covers inputs AGP resolves before compilation (runtime classpath AARs
incl. transitive deps, local file deps, jniLibs sources). It cannot inspect
libraries *generated during* the build (e.g. externalNativeBuild outputs --
none in this repo); those remain covered by the final APK gate
(scripts/verify-16k-apk.py). See ALIGN16K.md "Early gate boundary".

Usage: check-16k-native-inputs.py [--abi arm64-v8a,x86_64] [--json] PATH...
Exit: 0 all graded inputs pass, 1 misaligned/unproven input, 2 usage/IO.
Reuses parse_elf from verify-16k-apk.py (same directory).
"""

import argparse
import hashlib
import importlib.util
import json
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("verify16k", HERE / "verify-16k-apk.py")
verify16k = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify16k)

MACHINE_ABI = {183: "arm64-v8a", 62: "x86_64", 40: "armeabi-v7a"}
GRADED_64 = {"arm64-v8a", "x86_64"}


def elf_sha_and_grade(data: bytes, want_head: int = 262144):
    return verify16k.parse_elf(data[:want_head], hashlib.sha256(data).hexdigest(), len(data))


def abi_from_zip_entry(name: str):
    parts = name.split("/")
    if len(parts) == 3 and parts[0] in ("lib", "jni"):
        return parts[1]
    return None


def abi_from_dir_path(path: Path):
    for part in reversed(path.parts):
        if part in GRADED_64 or part == "armeabi-v7a":
            return part
    return None


def collect(path: Path):
    """Yield (display_name, abi_or_None, data_bytes) for every .so under path."""
    if path.is_dir():
        for so in sorted(path.rglob("*.so")):
            yield (str(so), abi_from_dir_path(so.parent), so.read_bytes())
    elif path.is_file() and path.suffix == ".so":
        yield (str(path), abi_from_dir_path(path.parent), path.read_bytes())
    elif path.is_file() and path.suffix in (".aar", ".apk", ".zip"):
        with zipfile.ZipFile(path) as zf:
            for info in zf.infolist():
                if info.filename.endswith(".so"):
                    yield (f"{path}!{info.filename}", abi_from_zip_entry(info.filename),
                           zf.read(info.filename))
    elif path.is_file():
        return  # jars/classes etc: not native inputs, ignored by design
    else:
        raise FileNotFoundError(f"input path does not exist: {path}")


def analyze(paths, abis):
    result = {"abis_requested": sorted(abis), "libs": [], "errors": []}
    graded_abis_found = set()
    for path in paths:
        try:
            entries = list(collect(path))
        except (OSError, zipfile.BadZipFile) as e:
            result["errors"].append(f"{path}: unreadable input: {e}")
            continue
        for display, abi, data in entries:
            elf = elf_sha_and_grade(data)
            abi = abi or MACHINE_ABI.get(elf.get("machine") or -1)
            graded = abi in GRADED_64 and bool(elf.get("graded_16k"))
            in_scope = graded and (not abis or abi in abis)
            if in_scope:
                graded_abis_found.add(abi)
            lib_ok = True
            if in_scope:
                lib_ok = bool(elf.get("elf_16k_ok")) and "error" not in elf
            result["libs"].append({
                "name": display, "abi": abi, "machine": elf.get("machine"),
                "sha256": elf.get("sha256"), "graded": in_scope,
                "lib_ok": lib_ok,
                "elf_16k_ok": elf.get("elf_16k_ok"),
                "relro_16k_tail_ok": elf.get("relro_16k_tail_ok"),
                "max_pt_load_align": elf.get("max_pt_load_align"),
                "error": elf.get("error"),
            })
    if abis:
        missing = sorted(set(abis) - graded_abis_found)
        if missing:
            result["errors"].append(f"no graded 64-bit library found for requested ABI(s): {missing}")
    elif not graded_abis_found:
        result["errors"].append("no graded 64-bit libraries found in inputs (refusing vacuous pass)")
    result["failing_libs"] = [l["name"] for l in result["libs"] if l["graded"] and not l["lib_ok"]]
    result["all_ok"] = not result["errors"] and not result["failing_libs"]
    return result


def main(argv):
    ap = argparse.ArgumentParser(description="16 KiB pre-compilation gate for native inputs")
    ap.add_argument("paths", nargs="+", type=Path)
    ap.add_argument("--abi", default=None, help="comma-separated shipped 64-bit ABIs to grade")
    ap.add_argument("--require-nova-libs", action="store_true")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args(argv[1:])
    abis = {a.strip() for a in args.abi.split(",") if a.strip()} if args.abi else set()
    if abis - GRADED_64:
        print(f"error: --abi only accepts 64-bit ABIs {sorted(GRADED_64)}, got {sorted(abis - GRADED_64)}", file=sys.stderr)
        return 2
    try:
        result = analyze(args.paths, abis)
        if args.require_nova_libs:
            result["errors"].extend(verify16k.nova_errors(result["libs"], abis))
            result["all_ok"] = result["all_ok"] and not result["errors"]
    except (OSError, zipfile.BadZipFile) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        for l in result["libs"]:
            tag = "OK" if l["lib_ok"] else "FAIL"
            scope = "graded" if l["graded"] else "not-graded"
            print(f"  {l['name']} abi={l['abi']} elf16k={l['elf_16k_ok']} "
                  f"relro16k={l['relro_16k_tail_ok']} max_pt_align={l['max_pt_load_align']} "
                  f"sha={str(l['sha256'])[:16]} [{scope}] {tag}")
        for e in result["errors"]:
            print(f"  ERROR: {e}")
        print(f"VERDICT: {'PASS_16K_INPUTS' if result['all_ok'] else 'FAIL_16K_INPUTS'} "
              f"failing={result['failing_libs']}")
    if result["errors"] and not result["failing_libs"]:
        return 2
    return 0 if result["all_ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
