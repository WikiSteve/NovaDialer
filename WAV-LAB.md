# NovaDialer debug WAV lab

The debug fixture plays and records native WAV audio for repeatable SIP media
tests. The fixture is under `app/src/debug`. One shared call applies it
immediately before Linphone Core startup. The release path leaves it inert.

The validated lab used NovaDialer base `81248d483598264e709837068ba99b49382c8212`,
Linphone SDK 5.4.129 at `8121d3ba2e0e00a3a900d2efc5f2d3e2e235d665`,
and recorder backport [c8e8675d](https://github.com/WikiSteve/mediastreamer2/blob/c8e8675d2f8a298945cacf51539aaa5d766b1ac7/WAV-RECORDER-5.4.129.md).
The subsequent recorder fork commit
[`0e3fdb97`](https://github.com/WikiSteve/mediastreamer2/commit/0e3fdb979a95988c0600e7c310693636eb35d537)
expands the build instructions without changing the recorder source.

## Build in a disposable checkout

Use JDK 21, Gradle 8.13, Android API 35 and Build Tools 34.0.0.
Build the recorder using the pinned recipe and prepare the matching Tailscale
bridge from this checkout. Place the two AARs in `app/libs/` as
`linphone-5.4.129-finalized-wave.aar` and `tailscale-bridge.aar`.

In the disposable checkout, set the ABI filter to the target ABI, add
`applicationIdSuffix = ".audiofixture"` to the debug build type, and replace
the `implementation(libs.linphone.sdk) { ... }` block with
`implementation(files("libs/linphone-5.4.129-finalized-wave.aar"))`.
Then run:

```sh
gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

Reference AAR SHA-256 values from the tested builds follow. These identify the
actual lab inputs. Rebuilt AARs can differ with the toolchain and packaging.

| ABI | Recorder AAR | Bridge AAR |
|---|---|---|
| arm64-v8a | `c68bcac66b433633ae130fbf23fdc17f6be967218efa15673f33852fb1742438` | `9c2122858cf08540680cd55e1c496ebc41b4821d329ffc268ab804eeab8c3600` |
| x86_64 | `31f80db86673101848a6b8ad9e409f69499a01e31f69a581a977a57fbb476cbf` | `f184f2f5051f8bf8416c3ebb46d9b730d565e5d713502d2c2e0d6e4b5db40abe` |

The S20 FE, S25 Ultra and x86 emulator passed incoming and outgoing calls
over TLS with mandatory SRTP, valid native recordings and fresh audio appended
on a second call on the same Core. Reproduce with an isolated SIP peer and
distinct synthetic audio in each direction. Check SIP hangup, decode both
original WAVs, verify both markers and confirm that the second call contributes
new samples. Run a malformed-fixture control and check that the release APK
excludes the debug fixture.

The upstream hook discussion is in [NovaDialer issue 14](https://github.com/noizemind/NovaDialer/issues/14).
The fork build uses the pinned lab SDK. The upstream implementation remains a
separate decision.

A clean x86_64 replay with the pinned AARs executed 88 Gradle tasks and
passed all 126 JVM tests. Its signed debug APK was byte-identical to the
APK used for the x86 runtime pass, SHA-256
`af41324a331f15e1c1e6ef704a1aa52e3d24368289af3e6cc7a22606ae72dbe6`.
The release APK excluded the debug fixture markers.

The clean ARM64 replay also executed 88 Gradle tasks and reproduced the
signed debug APK used for both handset tests, SHA-256
`92c0ac41434e2e803055eecd28f7d8af32c6a08c0b7dff885b803a6441518662`.
Its release APK also passed the fixture marker scan.
