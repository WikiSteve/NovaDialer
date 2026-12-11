# 16 KiB page-size alignment (Android 15+ / 16 KiB devices)

## Defect

Two 64-bit native libraries in the pinned build are linked with a 4096-byte
page size and fail to load on 16 KiB-page-size devices. This is an ELF
`PT_LOAD p_align` defect (with, in the affected libraries, the `PT_GNU_RELRO`
tail rounded up to 16 KiB overlapping a writable LOAD), not a ZIP-placement
defect: the APKs use legacy packaging (`useLegacyPackaging = true`, deflated
jniLibs) and pass `zipalign -c -P 16 -v 4`.

| Library | Provenance | Failing binary (SHA-256) |
|---|---|---|
| `lib/arm64-v8a/libmsamr.so` | vendored in `app/src/main/jniLibs/`; mediastreamer2 AMR plugin | `885b66691f13620d8fde87fd91f60e7cc931c973e781b09fb3bdabcfac07a915` |
| `lib/*/libgojni.so` | gomobile `tailscale-bridge.aar` (`app/libs/`, gitignored build output) | differs per ABI/rebuild; every historical build graded `p_align=4096` until rebuilt with the flag in `scripts/build-tailscale-bridge.sh` |

The armeabi-v7a `libmsamr.so` is intentionally untouched: 16 KiB grading
applies to 64-bit ABIs, and ELF32 is not graded.

## Fix

No Gradle or packaging change. Each library is rebuilt from its pinned
source with an explicit 16384-byte linker page size; the regenerated
binaries are then committed (jniLibs) / regenerated (AAR) deliberately:

1. **Go bridge** — `scripts/build-tailscale-bridge.sh`
   - `CGO_LDFLAGS="-Wl,-z,max-page-size=16384"`, NDK r27+ enforced.
   - gomobile/gobind pinned to `golang.org/x/mobile v0.0.0-20261202152028-1141fba19917`
     (the version in `tailscale-bridge/go.mod`; Go `1.27.4`, `tailscale.com v1.106.3`).
   - Targets now include `android/amd64` (the script previously built only
     `arm64,arm`, so the x86_64 library came from an unrecorded invocation).
2. **AMR plugin** — `scripts/build-libmsamr-arm64.sh`
   - Rebuilds the msamr plugin (default-off install; `--install` copies the
     graded result into `app/src/main/jniLibs/arm64-v8a/`, to be committed).
   - Pinned inputs: Linphone SDK **5.4.129** (tag peeled to
     `8121d3ba2e0e00a3a900d2efc5f2d3e2e235d665`) gitlinks —
     msamr `129fc98c04a5cd412d5393427d43b0b445263ead`,
     mediastreamer2 `96a95d82c6d6ac34f922be3abef5fcd7ac7204c1`,
     ortp `298490d88d7e531631a69fde96b4856272feb378`,
     bctoolbox `0fbb4ad2dda2bd62ffbad9928272b52a6aeba41f`,
     opencore-amr `084d2a08e2bce13a27cb33f4b371030dab8c2460`,
     vo-amrwbenc `986a52ced2a02511a3c250f101df18e7f7d36dde`.
   - AMR narrowband **and** wideband stay enabled; static codec linkage and
     plugin registration are unchanged. A previously graded rebuild is
     SHA-256 `759c1e61e3351ba242702f611426a5244ba9d7cb747fb5d314c85dc434efdc78`
     (4× 16384-congruent LOADs, no RELRO overlap, same SONAME/NEEDED/exports);
     acceptance here is that grade parity, not byte-equality with that rebuild.

## Early gate (pre-compilation, Gradle)

`app/build.gradle.kts` registers, through the supported AGP 8.7.3 variant
API (`AndroidComponentsExtension.onVariants`; verified against the
`gradle-api` 8.7.3 jar: `Component.getRuntimeConfiguration()` and
`LifecycleTasks.registerPreBuild(...)` exist), one task per variant —
`verifyDebug16kNativeInputs`, `verifyRelease16kNativeInputs` — wired into
that variant's `preBuild`, so it runs **before** app compilation. The task
executes `scripts/check-16k-native-inputs.py` over:

- the variant's resolved `runtimeConfiguration` artifacts (local file deps
  such as `app/libs/tailscale-bridge.aar` **and** all transitive AARs, e.g.
  the Linphone SDK; `.aar` files are opened as zips and their
  `jni/<abi>/*.so` entries graded), and
- the variant's `jniLibs` source directories (`variant.sources.jniLibs`),
  which is where the vendored `libmsamr.so` lives.

Shipped 64-bit ABIs come from the variant's outputs when ABI filters/splits
are declared; with none (this repo: universal APK, `abiFilters` in
`defaultConfig`), every 64-bit ABI present in the inputs is graded —
strictly fail-closed. ELF32 is reported, not graded. Task inputs are
snapshotted, so changed inputs/scripts re-run the gate; an unchanged set
may be UP-TO-DATE because the bytes are provably identical. Requires
`python3` (stdlib only) on the build host PATH.

**Verified boundary.** AGP exposes the resolved dependency configuration
before compilation, which covers every *prebuilt* native input this repo
consumes. It cannot inspect libraries *generated during* the build —
`externalNativeBuild`/CMake outputs or custom transforms synthesising
`.so` files — because those bytes do not exist at `preBuild` time. This
repo has neither (no `externalNativeBuild`, no prefab, no .so-generating
tasks), so within this repo the early gate sees all native inputs.
Anything generated later, and the packaged result as a whole, remains
covered by the final APK gate below. (AGP's packaging-time symbol
stripping does not alter PT_LOAD alignment.)

Inputs to the rebuild scripts are pinned fail-closed
(`scripts/verify-pin-manifest.py`):
- **msamr tree**: `scripts/pins/msamr-129fc98c….manifest.json` (SHA-256 of
  all 33 files) is verified against `MSAMR_SRC` whether it is a git
  checkout **or an extracted archive** — unknown/extra bytes under covered
  paths fail. With `.git` present the HEAD pin is additionally enforced.
- **gomobile**: `gomobile version` output must contain exactly the pinned
  `v0.0.0-20261202152028-1141fba19917` token, else the bridge build stops.
- The Linphone arm64 *prefix* remains a compiler-host input: cmake
  `find_package(... REQUIRED)` plus the output grade parity are its proof;
  record its archive hash in the release manifest when staging it.

## Release gate (run per ABI, before publishing)

```
python3 scripts/verify-16k-apk.py --abi arm64-v8a --require-zipalign app-arm64.apk
python3 scripts/verify-16k-apk.py --abi x86_64    --require-zipalign app-x86_64.apk
```

`verify-16k-apk.py` (stdlib only) requires, for every 64-bit library in the
ABI: all PT_LOAD `p_align >= 16384` and 16 KiB-congruent, no RELRO-tail
overlap into a writable LOAD, 16 KiB ZIP data offsets for stored entries,
and (with `--require-zipalign`) a passing official `zipalign -c -P 16 -v 4`.
Record the APK SHA-256, signer certificate SHA-256, and the
`libmsamr.so`/`libgojni.so` hashes from its output. Signing itself is
unchanged; the gate verifies against the release signer configured in CI —
never commit keys or keystores (already gitignored).

In CI this runs as the required `verify-release-16k` job in
`.github/workflows/android-ci.yml` (`needs: build-and-test`; downloads the
uploaded release APK and verifies it per shipped 64-bit ABI with
`--require-zipalign`). Mark that job a required status check in the repo's
branch-protection settings so it is required on `main`, not merely in the
workflow graph.

Unit tests remain a separate gate (`:app:testDebugUnitTest` with fresh XML);
this alignment gate neither replaces them nor proves runtime behaviour on
4096/16384 devices, which stays a separately authorised runtime check.

## Known blockers / provenance gaps

- **AMR cmake invocation not preserved.** The graded candidate above was
  built on the compiler guest; its exact CMake configure line/build log was
  not retained in the audit materials. `build-libmsamr-arm64.sh` is therefore
  reconstructed from msamr's own `CMakeLists.txt` plus the documented
  constraints (pinned gitlinks, NB+WB, static codecs, real linker flag,
  NEEDED/exports parity). First production run must be reconciled against
  the grade-parity checks in the script; if its configure differs, amend the
  script — do not weaken the checks. Exact *content* of the pinned msamr
  tree is now manifest-enforced for git and archive inputs alike (see
  "Early gate"); only the configure invocation is reconstructed.
- **Bridge AAR is a build output.** `app/libs/tailscale-bridge.aar` is
  gitignored and regenerated by the script above; a fresh rebuild will not
  be byte-identical to earlier AARs (gomobile embeds vary). Gate on the
  per-ABI APK verification, not on AAR hash equality.
- **Vendored ARM64 replacement.** The tracked ARM64 plugin is the verified
  compiler output with SHA-256
  `759c1e61e3351ba242702f611426a5244ba9d7cb747fb5d314c85dc434efdc78`.
  The signed ARM64 lab artifact contained the same bytes. The existing
  ARMv7 plugin retains its original bytes.
