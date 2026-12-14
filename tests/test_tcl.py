"""Offline tests of the TCL update path. No real device commands."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools import tcl


class FrameTest(unittest.TestCase):
    def test_only_completed_home_frames(self):
        section = """---PROFILEDATA---
Flags,IntendedVsync,FrameCompleted,
0,1000000,17000000,
0,2000000,9223372036854775807,
1,3000000,18000000,
0,4000000,3000000,
---PROFILEDATA---"""
        home = "Window: io.freemytv/io.freemytv.HomeActivity\n"
        other = "Window: io.freemytv/io.freemytv.MusicActivity\n"
        self.assertEqual(tcl.frames(home + section + "\n" + other + section.replace("17000000", "19000000")),
                         {1000000: 16.0})

    def test_percentile_and_overlap(self):
        report = tcl.summarize({1: 99, 2: 88}, {i: i for i in range(1, 43)})
        self.assertEqual(report, {"amostras": 40, "mediana_ms": 22.5, "p95_ms": 40, "acima_33_ms": 9})
        with self.assertRaises(RuntimeError):
            tcl.summarize({}, {})


class UpdateTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        root = Path(work.name)
        self.apk = root / "test.apk"
        self.apk.write_bytes(b"candidate")
        patches = [patch.object(tcl, "ROOT", root), patch.object(tcl, "APK", self.apk),
                   patch.object(tcl, "apk_info", return_value=("4", "same-cert"))]
        for item in patches:
            item.start()
            self.addCleanup(item.stop)
        self.tv = tcl.TV("192.0.2.1:5555")
        self.installed = b"original"
        self.installs = 0
        self.tv.adb = self.fake_adb

    def fake_adb(self, *args, **kwargs):
        if args == ("get-state",):
            return "device"
        if args[:2] == ("shell", "getprop"):
            return "TCL"
        if args == ("shell", "pm", "path", tcl.PACKAGE):
            return "package:/data/app/launcher/base.apk"
        if args[0] == "pull":
            args[2].write_bytes(self.installed)
            return ""
        if args[:2] == ("install", "-r"):
            self.installs += 1
            self.installed = args[2].read_bytes()
            return "Success"
        self.fail("Unexpected device operation")

    def test_update_idempotence_and_restore(self):
        self.assertTrue(self.tv.replace())
        self.assertEqual(self.installed, b"candidate")
        self.assertFalse(self.tv.replace())
        self.assertEqual(self.installs, 1)
        self.tv.replace(restore=True)
        self.assertEqual(self.installed, b"original")
        self.assertEqual(self.installs, 2)

    def test_no_baseline_requires_explicit_choice(self):
        with patch.object(tcl, "TV", return_value=self.tv), \
                patch.object(self.tv, "measure", side_effect=RuntimeError("unavailable")), \
                patch.object(tcl.sys, "argv", ["tcl.py", "testar", "--tv", self.tv.serial]), \
                patch("builtins.input", return_value=""):
            tcl.main()
        self.assertEqual(self.installs, 0)
        self.assertEqual(self.installed, b"original")

    def test_firmware_with_package_only(self):
        samples = "Window: io.freemytv/.HomeActivity\n---PROFILEDATA---\nFlags,IntendedVsync,FrameCompleted,\n"
        before = samples + "0,1,10000001,\n---PROFILEDATA---"
        after = samples + "".join(f"0,{i},{i + 15000000},\n" for i in range(2, 25)) + "---PROFILEDATA---"
        with patch("builtins.input", return_value=""), patch.object(tcl.time, "sleep"), \
                patch.object(self.tv, "adb", side_effect=["", before, "", after]) as adb:
            self.assertEqual(self.tv.measure()["mediana_ms"], 15)
            self.assertEqual(adb.call_args[0], ("shell", "dumpsys", "gfxinfo", tcl.PACKAGE, "framestats"))

    def test_mismatch_never_installs(self):
        for bad in [("5", "cert"), ("4", "other")]:
            with patch.object(tcl, "apk_info", side_effect=[("4", "cert"), bad]):
                with self.assertRaises(RuntimeError):
                    self.tv.replace()
        self.assertEqual(self.installs, 0)

    def test_failed_install_preserves_original_copy(self):
        def no_install(*args, **kwargs):
            if args[0] == "install":
                return "Failure"
            return self.fake_adb(*args, **kwargs)
        with patch.object(self.tv, "adb", side_effect=no_install):
            with self.assertRaises(RuntimeError):
                self.tv.replace()
        self.assertEqual(self.installed, b"original")
        self.assertEqual((self.tv.folder / "anterior.apk").read_bytes(), b"original")

    def test_rejects_wrong_bytes_after_success(self):
        def bad_readback(*args, **kwargs):
            answer = self.fake_adb(*args, **kwargs)
            if args[0] == "pull" and self.installs:
                args[2].write_bytes(b"unexpected")
            return answer
        with patch.object(self.tv, "adb", side_effect=bad_readback):
            with self.assertRaises(RuntimeError):
                self.tv.replace()
        self.assertEqual((self.tv.folder / "anterior.apk").read_bytes(), b"original")

    def test_unauthorized_device(self):
        with patch.object(self.tv, "adb", return_value="unauthorized"):
            with self.assertRaises(RuntimeError):
                self.tv.replace()
        self.assertEqual(self.installs, 0)

    def test_backup_is_never_overwritten(self):
        backup = self.tv.folder / "anterior.apk"
        backup.write_bytes(b"older")
        with self.assertRaises(RuntimeError):
            self.tv.replace()
        self.assertEqual(self.installs, 0)
        self.assertEqual(backup.read_bytes(), b"older")

    def test_wrong_device_or_split_apk(self):
        with patch.object(self.tv, "adb", side_effect=["device", "phone", "abc", "def"]):
            with self.assertRaises(RuntimeError):
                self.tv.check()
        with patch.object(self.tv, "adb", side_effect=["device", "TCL", "abc", "def", "14",
                                                     "package:/base.apk\npackage:/config.apk"]):
            with self.assertRaises(RuntimeError):
                self.tv.check()
        self.assertEqual(self.installs, 0)


if __name__ == "__main__":
    unittest.main()
