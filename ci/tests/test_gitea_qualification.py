from pathlib import Path
import os
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "gitea"))
import qualify


class QualificationTests(unittest.TestCase):
    def apk(self, entries):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        package = Path(root.name) / "app.apk"
        with zipfile.ZipFile(package, "w") as archive:
            for name, value in entries.items():
                archive.writestr(name, value)
        return qualify.contents(package)

    def test_only_signatures_and_build_provenance_may_change(self):
        app = {"classes.dex": b"worker", "assets/release-public.der": b"trust", "META-INF/network": b"config"}
        signed = dict(app, **{"META-INF/MANIFEST.MF": b"header", "META-INF/FLEET-WO.RSA": b"signature",
                              "META-INF/FLEET-WO.SF": b"hash", "META-INF/version-control-info.textproto": b"sha"})
        self.assertEqual(self.apk(app), self.apk(signed))
        for name in app:
            with self.subTest(name=name):
                self.assertNotEqual(self.apk(app), self.apk(dict(signed, **{name: b"modified"})))

    def test_reject_native_library_until_device_abi_is_reviewed(self):
        with self.assertRaises(qualify.ci.Failure):
            self.apk({"lib/arm64-v8a/only.so": b"native"})

    def test_manifest_controls_stay_protected(self):
        manifest = """
          E: service
            A: android:name="local.hwak.fleetworker.WorkerService"
            A: android:permission="android.permission.DUMP"
          E: receiver
            A: android:name=".ControlReceiver"
            A: android:permission="android.permission.DUMP"
          E: action
            A: android:name="android.intent.action.BOOT_COMPLETED"
          E: action
            A: android:name="android.intent.action.MY_PACKAGE_REPLACED"
        """
        qualify.check_manifest(manifest)
        for broken in (manifest.replace("DUMP", "INTERNET", 1), manifest + "\n E: activity-alias",
                       manifest.replace("MY_PACKAGE_REPLACED", "SOMETHING_ELSE")):
            with self.assertRaises(qualify.ci.Failure):
                qualify.check_manifest(broken)

    def test_artifact_from_another_revision_fails_before_deploy(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "build.json").write_text('{"commit":"wrong"}')
            with patch.object(qualify, "OUT", path), patch.object(qualify, "receipt", return_value={"commit":"right"}):
                with self.assertRaisesRegex(qualify.ci.Failure, "checksum mismatch"):
                    qualify.smoke()

    def test_pr_or_untagged_run_never_contacts_publisher(self):
        for event, tag in (("pull_request", "v1.0.0"), ("push", ""), ("workflow_dispatch", "")):
            with patch.dict(os.environ, EVENT=event, FLEET_RELEASE_TAG=tag), patch.object(qualify.ci, "forge") as forge:
                with self.assertRaises(qualify.ci.Failure):
                    qualify.deploy()
                forge.assert_not_called()
