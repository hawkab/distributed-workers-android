from pathlib import Path
import os
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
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
        for event, tag in (("pull_request", "v1.0.0"), ("push", ""), ("workflow_dispatch", ""),
                           ("push", "v1.0.0"), ("workflow_dispatch", "v1.0.0")):
            with patch.dict(os.environ, EVENT=event, FLEET_RELEASE_TAG=tag, REF="refs/heads/topic"), patch.object(qualify.ci, "forge") as forge:
                with self.assertRaises(qualify.ci.Failure):
                    qualify.deploy()
                forge.assert_not_called()


class StagedReleaseTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.directory = Path(tmp.name)
        (self.directory / "worker.apk").write_bytes(b"test")
        self.record = qualify.ci.finish_record(self.directory, "worker-android", "v1.0.0", "a" * 40)
        self.http = Mock()
        self.http.json.side_effect = self.api
        self.forge = qualify.ci.Forge("gitea", "org/worker", self.http)
        self.release = None
        self.assets = {}
        self.writes = []

    def api(self, method, path, value=None, **kwargs):
        if method == "POST":
            self.assertTrue(value["draft"])
            self.assertIsNone(self.release)
            self.release = dict(value, id=1)
            self.writes.append("draft")
        elif method == "PATCH":
            self.assertTrue(path.endswith("/releases/1"))
            self.assertEqual(value, {"draft": False})
            self.release.update(value)
            self.writes.append("published")
        else:
            self.assertEqual(method, "GET")
            self.assertTrue(path.endswith("/releases/tags/v1.0.0"))
        return self.release

    def publish(self, interrupt=False):
        mirror = qualify.StagedMirror(self.forge, self.record)

        def upload(release, path):
            self.assertTrue(release["draft"])
            self.assets[path.name] = path.read_bytes()
            self.writes.append(path.name)
            if interrupt:
                raise qualify.ci.Temporary("upload response lost")

        mirror.upload = upload
        mirror.assets = lambda release: [{"name": name} for name in self.assets]
        mirror.download = lambda release, asset: self.assets[asset["name"]]
        return mirror.publish(self.directory, self.record)

    def interrupted(self):
        with self.assertRaisesRegex(qualify.ci.Temporary, "response lost"):
            self.publish(interrupt=True)
        self.assertTrue(self.release["draft"])
        self.assertEqual(self.writes, ["draft", "worker.apk"])

    def test_interrupted_upload_resumes_before_publication_and_replay_is_read_only(self):
        self.interrupted()
        self.assertTrue(self.publish()["published"])
        self.assertTrue(self.publish()["published"])
        self.assertEqual(self.writes, ["draft", "worker.apk", "SHA256SUMS", "release-record.json", "published"])

    def test_conflicting_draft_is_never_promoted(self):
        self.interrupted()
        self.release["target_commitish"] = "b" * 40
        with self.assertRaisesRegex(qualify.ci.Failure, "identity"):
            self.publish()
        self.assertTrue(self.release["draft"])
        self.assertEqual(self.writes, ["draft", "worker.apk"])

    def test_unknown_or_corrupted_assets_block_promotion(self):
        self.interrupted()
        self.assets["unverified"] = b"unexpected"
        with self.assertRaisesRegex(qualify.ci.Failure, "Unexpected Gitea release assets"):
            self.publish()
        self.assertTrue(self.release["draft"])
        del self.assets["unverified"]
        self.assets["worker.apk"] = b"changed"
        with self.assertRaisesRegex(qualify.ci.Failure, "checksum_conflict"):
            self.publish()
        self.assertTrue(self.release["draft"])
