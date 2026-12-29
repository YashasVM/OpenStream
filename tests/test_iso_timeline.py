"""ISO timeline wiring and end-to-end XML contracts."""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
from fractions import Fraction

PLUGIN = Path(__file__).resolve().parents[1] / "obs-plugin"
SRC = PLUGIN / "src"


class TimelineTests(unittest.TestCase):
    def test_session_wiring(self):
        dock = (SRC / "openstream-dock.cpp").read_text(encoding="utf-8")
        recorder = (SRC / "iso-recorder.cpp").read_text(encoding="utf-8")
        for token in (
            "OBS_FRONTEND_EVENT_SCENE_CHANGED",
            "obs_frontend_get_current_scene()",
            "obs_sceneitem_visible(item)",
            "openstream_is_camera_source(source)",
            'settings.value("iso/exportFcpxml", true)',
            "cfg.timeline = timeline_",
            "QUrl::fromLocalFile",
            "iso_export_status_->setText(export_status_)",
        ):
            self.assertIn(token, dock)
        status = dock[dock.index("void refreshIsoStatus()"):]
        self.assertLess(status.index("export_status_ = export_result_.get()"),
                        status.index("if (!dockVisible()) return;"))
        self.assertIn("config_.timeline->elapsed(SessionClock::now())", recorder)
        finish = recorder.index("active_timeline_->finish_clip")
        self.assertLess(recorder.index("trailer_result = av_write_trailer"), finish)
        self.assertLess(recorder.index("close_result = avio_closep"), finish)
        self.assertIn("failed_finalizations", dock)

    def test_generated_document(self):
        binary = os.environ.get("OPENSTREAM_TIMELINE_TEST")
        with tempfile.TemporaryDirectory() as tmp:
            if not binary:
                compiler = shutil.which("c++") or shutil.which("g++")
                if not compiler:
                    self.skipTest("Set OPENSTREAM_TIMELINE_TEST to the CMake test executable")
                binary = str(Path(tmp) / ("timeline.exe" if os.name == "nt" else "timeline"))
                subprocess.run([
                    compiler, "-std=c++20", f"-I{SRC}",
                    str(PLUGIN / "tests/test_iso_timeline.cpp"), "-o", binary,
                ], check=True)
            root = ET.fromstring(subprocess.check_output([binary]))

        self.assertEqual(root.attrib["version"], "1.10")
        assets = {a.get("id"): a for a in root.findall("resources/asset")}
        gap = root.find("library/event/project/sequence/spine/gap")
        clips = gap.findall("asset-clip")
        self.assertEqual([c.get("lane") for c in clips], ["1", "2", "2"])
        self.assertEqual({c.get("ref") for c in clips}, set(assets))
        for clip in clips:
            media = assets[clip.get("ref")]
            end = Fraction(clip.get("start")[:-1]) + Fraction(clip.get("duration")[:-1])
            self.assertLessEqual(end, Fraction(media.get("duration")[:-1]))
        self.assertEqual(assets["a1"].find("media-rep").get("src"), "file:///D:/a%20&%20b.mp4")
        self.assertEqual(Fraction(clips[1].get("offset")[:-1]), Fraction(1001, 2000))
        self.assertEqual(Fraction(gap.get("duration")[:-1]), Fraction(1001, 500))
        intro, cut = gap.findall("marker")
        self.assertEqual(intro.get("value"), "Intro")
        self.assertEqual(cut.get("value"), "Cut <\"1\"> & '2'")
        self.assertEqual(cut.get("note"), "A&B, Wide")
        self.assertEqual(Fraction(cut.get("start")[:-1]), Fraction(1001, 1000))
