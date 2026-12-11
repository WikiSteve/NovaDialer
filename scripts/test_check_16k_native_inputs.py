#!/usr/bin/env python3
"""Offline tests for check-16k-native-inputs.py and verify-pin-manifest.py.

Run from repo root:  python3 -m unittest discover -s scripts -p 'test_*.py' -v
Stdlib only; synthetic ELF/AAR/APK fixtures built in temp dirs.
"""

import hashlib
import importlib.util
import json
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, HERE / filename)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


checker = load("check16k", "check-16k-native-inputs.py")
pinmod = load("pinmanifest", "verify-pin-manifest.py")
verifyapk = load("verify16k", "verify-16k-apk.py")

PT_LOAD, PF_R, PF_W = 1, 4, 2
EM_AARCH64, EM_X86_64 = 183, 62
PAGE16 = 16384


def elf64(machine, align=16384, vaddr=0, offset=0, memsz=0x4000):
    buf = bytearray(64 + 56)
    buf[:4] = b"\x7fELF"
    buf[4], buf[5], buf[6] = 2, 1, 1
    struct.pack_into("<HHIQQQIHHHHHH", buf, 16, 3, machine, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    struct.pack_into("<IIQQQQQQ", buf, 64, PT_LOAD, PF_R, offset, vaddr, vaddr, memsz, memsz, align)
    return bytes(buf)


GOOD_ARM = elf64(EM_AARCH64)
BAD_ARM_4K = elf64(EM_AARCH64, align=4096)
GOOD_X86 = elf64(EM_X86_64)


class TmpDirCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()


class TestNativeInputChecker(TmpDirCase):
    def _aar(self, name, entries):
        p = self.root / name
        with zipfile.ZipFile(p, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            for entry, data in entries.items():
                zf.writestr(entry, data)
        return p

    def test_required_nova_members(self):
        for abi, machine in [("arm64-v8a", 183), ("x86_64", 62)]:
            names = ["gojni", "linphone", "mediastreamer2", "srtp2"]
            if machine == 183:
                names.append("msamr")
            apk = self._aar("sim.apk", {f"lib/{abi}/lib{n}.so": elf64(machine) for n in names})
            for report in [checker.analyze([apk], {abi}), verifyapk.analyze_apk(apk, {abi})]:
                libs = report["libs"]
                self.assertEqual(verifyapk.nova_errors(libs, {abi}), [])
                missing = [l for l in libs if not l["name"].endswith("libgojni.so")]
                self.assertIn("libgojni.so", verifyapk.nova_errors(missing, {abi})[0])
                self.assertTrue(verifyapk.nova_errors(libs + libs, {abi}))
                libs[0].get("elf", libs[0])["machine"] = 40
                self.assertTrue(verifyapk.nova_errors(libs, {abi}))

    def test_aar_positive(self):
        aar = self._aar("good.aar", {"jni/arm64-v8a/libgojni.so": GOOD_ARM,
                                     "jni/armeabi-v7a/libgojni.so": GOOD_ARM})
        r = checker.analyze([aar], {"arm64-v8a"})
        self.assertTrue(r["all_ok"], r)

    def test_aar_negative_4k_gojni(self):
        aar = self._aar("bad.aar", {"jni/arm64-v8a/libgojni.so": BAD_ARM_4K})
        r = checker.analyze([aar], {"arm64-v8a"})
        self.assertFalse(r["all_ok"])
        self.assertEqual(r["failing_libs"], [f"{aar}!jni/arm64-v8a/libgojni.so"])

    def test_jnilibs_dir_negative_and_positive(self):
        d = self.root / "jniLibs" / "arm64-v8a"
        d.mkdir(parents=True)
        (d / "libmsamr.so").write_bytes(BAD_ARM_4K)
        r = checker.analyze([self.root / "jniLibs"], set())
        self.assertFalse(r["all_ok"])
        (d / "libmsamr.so").write_bytes(GOOD_ARM)
        r = checker.analyze([self.root / "jniLibs"], set())
        self.assertTrue(r["all_ok"], r)

    def test_abi_filter_scopes_grading(self):
        aar = self._aar("mixed.aar", {"jni/arm64-v8a/libgood.so": GOOD_ARM,
                                      "jni/x86_64/libgojni.so": elf64(EM_X86_64, align=4096)})
        scoped = checker.analyze([aar], {"arm64-v8a"})
        self.assertTrue(scoped["all_ok"], scoped)
        unscoped = checker.analyze([aar], set())
        self.assertFalse(unscoped["all_ok"])

    def test_absent_requested_abi_fails_closed(self):
        aar = self._aar("arm.aar", {"jni/arm64-v8a/libx.so": GOOD_ARM})
        r = checker.analyze([aar], {"x86_64"})
        self.assertFalse(r["all_ok"])
        self.assertTrue(any("no graded" in e for e in r["errors"]))

    def test_no_64bit_inputs_refuses_vacuous_pass(self):
        jar = self.root / "nothing.jar"
        with zipfile.ZipFile(jar, "w") as zf:
            zf.writestr("classes.txt", "x")
        r = checker.analyze([jar], set())
        self.assertFalse(r["all_ok"])

    def test_corrupt_aar_fails(self):
        p = self.root / "corrupt.aar"
        p.write_bytes(b"not a zip")
        r = checker.analyze([p], {"arm64-v8a"})
        self.assertFalse(r["all_ok"])
        self.assertTrue(r["errors"])


class TestZipAlignedApkWith4kElf(TmpDirCase):
    def _aligned_apk(self, name, entries):
        p = self.root / name
        offset = 0
        with zipfile.ZipFile(p, "w") as zf:
            for entry, data in entries.items():
                info = zipfile.ZipInfo(entry)
                info.compress_type = zipfile.ZIP_STORED
                # Pad the local extra field so the data offset lands on 16 KiB.
                pad = (-(offset + 30 + len(entry))) % PAGE16
                info.extra = b"\x00" * pad
                zf.writestr(info, data)
                offset += 30 + len(entry) + pad + len(data)
        return p

    def test_zip_aligned_but_elf_4k_fails_final_gate(self):
        apk = self._aligned_apk("aligned-bad.apk", {"lib/arm64-v8a/libbad.so": BAD_ARM_4K})
        r = verifyapk.analyze_apk(apk, {"arm64-v8a"})
        lib = r["libs"][0]
        self.assertTrue(lib["zip_align_16k"], lib)          # ZIP placement is fine...
        self.assertFalse(lib["elf"]["elf_16k_ok"])          # ...but the ELF is 4 KiB
        self.assertFalse(r["all_ok"])
        self.assertEqual(r["failing_libs"], ["lib/arm64-v8a/libbad.so"])
        # The pre-compilation checker must reject the same bytes as an input too.
        c = checker.analyze([apk], {"arm64-v8a"})
        self.assertFalse(c["all_ok"])

    def test_zip_aligned_and_elf_16k_passes(self):
        apk = self._aligned_apk("aligned-good.apk", {"lib/arm64-v8a/libgood.so": GOOD_ARM})
        r = verifyapk.analyze_apk(apk, {"arm64-v8a"})
        self.assertTrue(r["libs"][0]["zip_align_16k"])
        self.assertTrue(r["all_ok"], r)


class TestPinManifest(TmpDirCase):
    def _tree_and_manifest(self):
        tree = self.root / "tree"
        (tree / "src").mkdir(parents=True)
        (tree / "CMakeLists.txt").write_text("cmake\n")
        (tree / "src" / "a.c").write_text("int a;\n")
        files = {}
        for rel in ("CMakeLists.txt", "src/a.c"):
            files[rel] = hashlib.sha256((tree / rel).read_bytes()).hexdigest()
        manifest = self.root / "pins.json"
        manifest.write_text(json.dumps({"pin": "deadbeef", "files": files}))
        return tree, manifest

    def test_exact_tree_passes(self):
        tree, manifest = self._tree_and_manifest()
        self.assertEqual(pinmod.verify_manifest(manifest, tree), [])

    def test_tampered_file_fails(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "a.c").write_text("int pwned;\n")
        errors = pinmod.verify_manifest(manifest, tree)
        self.assertTrue(any("mismatch" in e for e in errors), errors)

    def test_unknown_extra_file_fails_closed(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "evil.c").write_text("int x;\n")
        errors = pinmod.verify_manifest(manifest, tree)
        self.assertTrue(any("unexpected" in e for e in errors), errors)

    def test_missing_file_fails(self):
        tree, manifest = self._tree_and_manifest()
        (tree / "src" / "a.c").unlink()
        errors = pinmod.verify_manifest(manifest, tree)
        self.assertTrue(any("missing" in e for e in errors), errors)

    def test_uncovered_root_entries_ignored(self):
        # Scope boundary: build dirs / VCS metadata outside covered prefixes
        # (e.g. a build/ dir in an extracted archive) do not affect the proof.
        tree, manifest = self._tree_and_manifest()
        (tree / "build").mkdir()
        (tree / "build" / "out.o").write_text("obj")
        self.assertEqual(pinmod.verify_manifest(manifest, tree), [])


class TestGomobileVersionPin(TmpDirCase):
    PIN = "v0.0.0-20261202152028-1141fba19917"

    def test_pinned_output_passes(self):
        self.assertEqual(pinmod.check_gomobile_version(self.PIN, f"gomobile version {self.PIN}\n"), [])

    def test_other_version_fails(self):
        errors = pinmod.check_gomobile_version(self.PIN, "gomobile version v0.0.0-20240101000000-aaaaaaaaaaaa")
        self.assertTrue(errors)

    def test_garbage_fails_closed(self):
        self.assertTrue(pinmod.check_gomobile_version(self.PIN, "gomobile: command not found"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
