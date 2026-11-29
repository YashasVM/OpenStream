# Android SRT

The four checked-in static archive sets (`libsrt.a` and `libmbedcrypto.a`) and
public headers are SRT 1.5.7 built from upstream commit
`899348d8318eb9a3c5a5b6ec43c4a1114288773a` with MbedTLS 3.6.3
(`-DENABLE_ENCRYPTION=ON -DUSE_ENCLIB=mbedtls`) and NDK 27.1.12297006. Run
`tools/build_android_srt.sh` from any directory to rebuild all supported ABIs.
The script verifies both source archive SHA-256 digests and builds position
independent static code. Final shared-library 16 KB page alignment remains set
in the app's CMakeLists.txt.

SRT encryption (AES-128 / AES-192 / AES-256 via `SRTO_PASSPHRASE` and
`SRTO_PBKEYLEN`) is enabled for both OBS-negotiated per-session keys and IRL
Live custom SRT URLs.

Sources:
- https://github.com/Haivision/srt/releases/tag/v1.5.7
- https://github.com/Mbed-TLS/mbedtls/releases/tag/mbedtls-3.6.3
- https://github.com/Haivision/srt/blob/v1.5.7/docs/API/statistics.md
- https://developer.android.com/reference/android/media/MediaCodec#PARAMETER_KEY_VIDEO_BITRATE
