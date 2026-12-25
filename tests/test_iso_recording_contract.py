"""Contract tests for Zero-CPU Multi-Cam ISO Recording in the OpenStream OBS plugin."""

from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[1]
ISO_UTILS = (ROOT / "obs-plugin/src/iso-recorder-utils.hpp").read_text(encoding="utf-8")
ISO_HPP = (ROOT / "obs-plugin/src/iso-recorder.hpp").read_text(encoding="utf-8")
ISO_CPP = (ROOT / "obs-plugin/src/iso-recorder.cpp").read_text(encoding="utf-8")
API_HPP = (ROOT / "obs-plugin/src/openstream-control-api.hpp").read_text(encoding="utf-8")
SOURCE_CPP = (ROOT / "obs-plugin/src/openstream-source.cpp").read_text(encoding="utf-8")
DOCK_CPP = (ROOT / "obs-plugin/src/openstream-dock.cpp").read_text(encoding="utf-8")
CMAKE = (ROOT / "obs-plugin/CMakeLists.txt").read_text(encoding="utf-8")


class OpenStreamIsoRecordingContractTests(unittest.TestCase):
    def test_zero_cpu_stream_copy_and_bounded_async_writer(self) -> None:
        # Must remux compressed AVPackets directly via av_packet_ref + av_interleaved_write_frame
        # on a dedicated background writer thread with bounded memory/packet limits.
        self.assertIn("av_packet_ref", ISO_CPP)
        self.assertIn("av_interleaved_write_frame", ISO_CPP)
        self.assertIn("avcodec_parameters_copy", ISO_CPP)
        self.assertIn("kMaxQueuedPackets", ISO_HPP)
        self.assertIn("kMaxQueuedBytes", ISO_HPP)
        self.assertIn("writer_thread_", ISO_HPP)
        # Never re-encodes video or audio on the PC CPU.
        self.assertNotIn("avcodec_encode", ISO_CPP)
        self.assertNotIn("avcodec_open2", ISO_CPP)

    def test_crash_safe_compact_containers_and_storage_pruning(self) -> None:
        self.assertIn('"matroska"', ISO_CPP)
        self.assertIn("+frag_keyframe+empty_moov+default_base_moof", ISO_CPP)
        self.assertIn("aac_adtstoasc", ISO_CPP)
        self.assertIn("plan_storage_pruning", ISO_UTILS)
        self.assertIn("prune_storage_if_needed", ISO_CPP)
        self.assertIn("g_active_iso_paths", ISO_CPP)
        self.assertIn("segment_minutes", ISO_CPP)

    def test_source_records_off_scene_cams_and_skips_hidden_decode(self) -> None:
        self.assertIn("iso_recorder.on_stream_opened", SOURCE_CPP)
        self.assertIn("on_stream_closed()", SOURCE_CPP)
        self.assertIn("iso_recorder.push_packet(packet.get(), true)", SOURCE_CPP)
        self.assertIn("iso_recorder.push_packet(packet.get(), false)", SOURCE_CPP)
        self.assertIn("iso_recorder.should_skip_hidden_decode()", SOURCE_CPP)
        self.assertIn("!obs_source_showing(ctx->source)", SOURCE_CPP)
        self.assertIn('invalidate_video_chain("source became visible", true)', SOURCE_CPP)
        self.assertIn("ctx->iso_recorder.shutdown()", SOURCE_CPP)
        # Multi-cam batch APIs operate across all sources in g_source_contexts.
        for fn in (
            "openstream_start_iso_recording",
            "openstream_stop_iso_recording",
            "openstream_iso_recording_status",
            "openstream_start_all_iso_recordings",
            "openstream_stop_all_iso_recordings",
        ):
            self.assertIn(fn, API_HPP)
            self.assertIn(fn, SOURCE_CPP)

    def test_dock_exposes_multicam_iso_controls_and_obs_sync(self) -> None:
        for required in (
            '"openstreamDockTabs"',
            '"Recording"',
            '"openstreamIsoPreview"',
            '"openstreamIsoSourceList"',
            '"openstreamIsoPanel"',
            '"openstreamIsoRecordAll"',
            '"openstreamIsoRecordOne"',
            '"openstreamIsoSyncObs"',
            '"openstreamIsoStorageCap"',
            '"openstreamIsoSkipHiddenDecode"',
            "openstream_camera_preview_frame",
            "OBS_FRONTEND_EVENT_RECORDING_STARTED",
            "OBS_FRONTEND_EVENT_RECORDING_STOPPED",
            "obs_frontend_add_event_callback",
            "obs_frontend_remove_event_callback",
            "openstream_start_all_iso_recordings",
            "openstream_stop_all_iso_recordings",
        ):
            self.assertIn(required, DOCK_CPP)
        self.assertIn("openstream_camera_preview_frame", API_HPP)
        self.assertIn("openstream_camera_preview_frame", SOURCE_CPP)

    def test_cmake_compiles_iso_recorder_into_plugin(self) -> None:
        self.assertIn("src/iso-recorder.cpp", CMAKE)


if __name__ == "__main__":
    unittest.main()
