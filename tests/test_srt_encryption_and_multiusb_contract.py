"""Contract tests for Feature 4: SRT encryption, multi-USB isolation, and 4K/HLG10 HDR hardening."""
from pathlib import Path

from _helpers import block_after, read_text


ROOT = Path(__file__).resolve().parents[1]


def test_android_srt_build_enables_mbedtls_encryption_for_all_abis():
    script = read_text("tools/build_android_srt.sh")
    assert "-DENABLE_ENCRYPTION=ON" in script
    assert "-DUSE_ENCLIB=mbedtls" in script
    assert "mbedtls" in script
    assert script.count("sha256sum -c -") == 2

    cmake = read_text("android/app/src/main/cpp/CMakeLists.txt")
    assert "libmbedcrypto.a" in cmake
    assert "OPENSTREAM_SRT_ENCRYPTION=1" in cmake

    for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
        srt_lib = ROOT / "android/app/src/main/cpp/third_party/srt/lib" / abi / "libsrt.a"
        crypto_lib = ROOT / "android/app/src/main/cpp/third_party/srt/lib" / abi / "libmbedcrypto.a"
        assert srt_lib.is_file() and srt_lib.stat().st_size > 0, f"missing libsrt.a for {abi}"
        assert crypto_lib.is_file() and crypto_lib.stat().st_size > 0, f"missing libmbedcrypto.a for {abi}"


def test_irl_srt_enables_passphrase_encryption_and_redacts_logs():
    irl_profile = read_text("android/app/src/main/java/dev/openstream/app/irl/IrlProfile.kt")
    assert "const val SRT_ENCRYPTION_SUPPORTED = true" in irl_profile

    native = read_text("android/app/src/main/cpp/openstream_srt.cpp")
    assert "std::string redactSrtUrl(" in native
    assert "configureSrtEncryption(" in native
    # Native connect and listen logs must redact credentials from SRT URLs.
    jni_connect = block_after(native, "Java_dev_openstream_app_stream_SrtNativeBridge_nativeConnect(")
    assert "redactSrtUrl(urlString)" in jni_connect
    assert "urlString.c_str()" not in jni_connect
    jni_listen = block_after(native, "Java_dev_openstream_app_stream_SrtNativeBridge_nativeListen(")
    assert "redactSrtUrl(urlString)" in jni_listen
    assert "urlString.c_str()" not in jni_listen


def test_obs_plugin_negotiates_srt_encryption_and_never_logs_passphrase():
    obs_source = read_text("obs-plugin/src/openstream-source.cpp")
    caps = block_after(obs_source, "std::string receiver_capabilities_json()")
    assert '"srtEncryption\\":true' in caps or 'srtEncryption' in caps
    assert "srtKeyLengths" in caps

    accept = block_after(obs_source, "bool accept_receiver_session(")
    assert "srtPassphrase" in accept
    assert "srtPbkeylen" in accept
    assert "is_valid_srt_passphrase" in accept
    assert "is_valid_srt_pbkeylen" in accept

    worker = block_after(obs_source, "void openstream_worker(")
    assert 'av_dict_set(&options, "passphrase", active_passphrase.c_str(), 0);' in worker
    assert 'av_dict_set_int(&options, "pbkeylen", active_pbkeylen, 0);' in worker
    assert "openstream::secure_wipe_string(active_passphrase);" in worker
    assert "openstream::redact_srt_url(srt_url)" in worker


def test_multi_usb_route_pinning_and_reuseaddr_hardening():
    native = read_text("android/app/src/main/cpp/openstream_srt.cpp")
    bind_route = block_after(native, "bool bindRouteSocket(")
    assert "SO_REUSEADDR" in bind_route
    assert "IP_UNICAST_IF" in bind_route
    assert bind_route.index("SO_REUSEADDR") < bind_route.index("::bind(udp,")

    verify_local = block_after(native, "bool verifySocketLocalAddress(")
    assert "if_nametoindex(requiredInterface.c_str())" in verify_local

    usb_route = read_text("android/app/src/main/java/dev/openstream/app/network/UsbStreamRoute.kt")
    assert "verify(route.targetAddress, targetPort, route.localAddress)" in usb_route

    obs_source = read_text("obs-plugin/src/openstream-source.cpp")
    control_req_def = obs_source[obs_source.rindex("bool send_control_request(") :]
    control_req = block_after(control_req_def, "bool send_control_request(")
    assert "openstream::select_local_adapter_for_peer(" in control_req
    assert "IP_UNICAST_IF" in control_req


def test_4k_hlg10_hdr_stride_and_thermal_bitrate_hardening():
    obs_source = read_text("obs-plugin/src/openstream-source.cpp")
    output_frame = block_after(obs_source, "bool output_decoded_frame(")
    assert "VIDEO_FORMAT_I010" in output_frame
    assert "VIDEO_FORMAT_P010" in output_frame
    assert "decoded_frame->linesize[0] > 0 && decoded_frame->linesize[1] > 0" in output_frame
    assert "AVCOL_PRI_BT2020" in output_frame
    assert "AVCOL_TRC_ARIB_STD_B67" in output_frame

    abr = read_text("android/app/src/main/java/dev/openstream/app/stream/AdaptiveBitrateController.kt")
    assert "THERMAL_THROTTLE_ENTER_C" in abr
    assert "THERMAL_THROTTLE_EXIT_C" in abr
    assert "THERMAL_CRITICAL_C" in abr
    assert "thermallyThrottled" in abr
