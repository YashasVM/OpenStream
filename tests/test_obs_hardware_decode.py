from pathlib import Path

SRC = Path(__file__).resolve().parents[1] / "obs-plugin" / "src"
SOURCE = (SRC / "openstream-source.cpp").read_text(encoding="utf-8")


def test_hw_setting_and_live_decode_mode():
    assert 'obs_data_set_default_string(settings, "hardware_decode", "auto")' in SOURCE
    assert "ctx->active_hardware_decode ? &video_hw_state : nullptr" in SOURCE
    assert "ctx->active_hardware_decode == hardware_decode" in SOURCE
    for device in ("D3D11VA", "VAAPI"):
        assert f"AV_HWDEVICE_TYPE_{device}" in SOURCE
    assert "live_decode_status(device)" in SOURCE
    assert "status.message" in (SRC / "openstream-dock.cpp").read_text(encoding="utf-8")


def test_hw_download_preserves_hdr_and_recovers_on_failure():
    download = SOURCE.index("av_hwframe_transfer_data(")
    props = SOURCE.index("av_frame_copy_props(", download)
    recovery = SOURCE.index('fallback_to_sw_decoder("hwframe transfer error", true)', props)
    assert recovery < SOURCE.index("frame_to_output = sw_frame.get()", props)
    assert 'maybe_request_keyframe(ctx, "hw-to-sw fallback", true)' in SOURCE
    assert "av_pix_fmt_desc_get(pool->sw_format)" in SOURCE
    assert "openstream::choose_transfer_format(" in SOURCE
    assert "VIDEO_FORMAT_P010" in SOURCE and "VIDEO_FORMAT_NV12" in SOURCE
    assert "hdr && ((!can_output_i010 && !can_output_p010)" in SOURCE
