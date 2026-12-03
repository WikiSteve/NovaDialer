# Linphone SDK uses JNI and reflection
-keep class org.linphone.** { *; }
-dontwarn org.linphone.**
-keep class org.novadialer.phone.telecom.** { *; }

# Embedded userspace Tailscale (gomobile / tsnet) JNI bindings
-keep class org.novadialer.tsbridge.** { *; }
-keep class go.** { *; }
-dontwarn org.novadialer.tsbridge.**
-dontwarn go.**
