# NovaDialer community alpha

This fork integrates experimental changes while smaller fixes go through upstream review. Use a commit permalink when reporting a result. The rolling alpha branch can change.

## SIM messaging lab

The simLab build adds experimental SMS and MMS components under a separate application ID, org.novadialer.phone.simlab. Normal debug and release variants exclude the SIM components. This is a debug-signed test app. Use an emulator or a disposable test phone. Changing the default messaging app affects delivery on the device. Avoid using the alpha for personal messages. Different CI runs may have different signing keys.

## Reproduce

Use the toolchain and pinned bridge build in the Android CI workflow. After building the bridge, run the following from the repository root.

```sh
python3 -B -m unittest discover -s scripts
./gradlew testDebugUnitTest testSimLabUnitTest
./gradlew :app:assembleSimLab -PsimLabAbi=arm64-v8a
```

For an x86-64 emulator, replace arm64-v8a with x86_64. Each build writes app/build/outputs/apk/simLab/app-simLab.apk. Copy the first output before building another architecture. Android CI verifies both APKs before uploading the pair with SHA256SUMS.

## Acceptance

The early build gate checks required native inputs. The final gate checks APK contents, ELF architecture, load alignment, RELRO and ZIP alignment. ARM64 requires the AMR plugin. Both architectures require Go JNI, Linphone, mediastreamer2 and SRTP. See [alignment notes](ALIGN16K.md).

Passing these checks does not establish Android provider behavior, caller filtering, notification privacy, audio interoperability or runtime behavior on a 16 KB device. Report those separately with the exact APK hash, page size and tested path. Keep accounts, phone numbers, messages and private logs out of reports.
