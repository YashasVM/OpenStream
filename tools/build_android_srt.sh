#!/usr/bin/env bash
set -euo pipefail
# Pinned upstream sources and NDK make the checked-in ABI archives rebuildable.
repo_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ndk_dir="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.1.12297006}"
work_dir="${OPENSTREAM_SRT_BUILD_DIR:-$(mktemp -d)}"
srt_commit=899348d8318eb9a3c5a5b6ec43c4a1114288773a
mbedtls_version=3.6.3
mkdir -p "$work_dir/source" "$work_dir/mbedtls-source"
curl -fLsS "https://codeload.github.com/Haivision/srt/tar.gz/$srt_commit" -o "$work_dir/srt.tar.gz"
curl -fLsS "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-${mbedtls_version}/mbedtls-${mbedtls_version}.tar.bz2" -o "$work_dir/mbedtls.tar.bz2"
(cd "$work_dir" && echo '82050d96a1a55d54b423fed4ad80ddb6f30b31bf33e317ffd6726c91ee9a6170  srt.tar.gz' | sha256sum -c -)
(cd "$work_dir" && echo '64cd73842cdc05e101172f7b437c65e7312e476206e1dbfd644433d11bc56327  mbedtls.tar.bz2' | sha256sum -c -)
tar -xzf "$work_dir/srt.tar.gz" -C "$work_dir/source" --strip-components=1
tar -xjf "$work_dir/mbedtls.tar.bz2" -C "$work_dir/mbedtls-source" --strip-components=1
destination="$repo_dir/android/app/src/main/cpp/third_party/srt"
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
  cmake -S "$work_dir/mbedtls-source" -B "$work_dir/mbedtls-$abi" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk_dir/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-29 \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DENABLE_TESTING=OFF -DENABLE_PROGRAMS=OFF \
    -DUSE_SHARED_MBEDTLS_LIBRARY=OFF -DUSE_STATIC_MBEDTLS_LIBRARY=ON \
    -DCMAKE_INSTALL_PREFIX="$work_dir/mbedtls-install-$abi"
  cmake --build "$work_dir/mbedtls-$abi" --parallel "${OPENSTREAM_BUILD_JOBS:-4}"
  cmake --install "$work_dir/mbedtls-$abi"

  cmake -S "$work_dir/source" -B "$work_dir/$abi" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk_dir/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-29 \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DENABLE_APPS=OFF \
    -DENABLE_TESTING=OFF -DENABLE_ENCRYPTION=ON -DUSE_ENCLIB=mbedtls \
    -DMBEDTLS_PREFIX="$work_dir/mbedtls-install-$abi" \
    -DCMAKE_FIND_ROOT_PATH="$work_dir/mbedtls-install-$abi" \
    -DCMAKE_INSTALL_PREFIX="$work_dir/install-$abi"
  cmake --build "$work_dir/$abi" --parallel "${OPENSTREAM_BUILD_JOBS:-4}"
  cmake --install "$work_dir/$abi"
  mkdir -p "$destination/lib/$abi"
  cp "$work_dir/install-$abi/lib/libsrt.a" "$destination/lib/$abi/libsrt.a"
  cp "$work_dir/mbedtls-install-$abi/lib/libmbedcrypto.a" "$destination/lib/$abi/libmbedcrypto.a"
done
rm -rf "$destination/include/srt"
cp -R "$work_dir/install-arm64-v8a/include/srt" "$destination/include/srt"
cp "$work_dir/source/LICENSE" "$destination/LICENSE"
cp "$work_dir/mbedtls-source/LICENSE" "$destination/MBEDTLS_LICENSE"
echo "Rebuilt SRT 1.5.7 + MbedTLS ${mbedtls_version} (encryption enabled) for all four Android ABIs in $destination"
