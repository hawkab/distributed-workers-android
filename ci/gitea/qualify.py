"""Build, qualify and mirror Fleet Worker. Run from an exact, public Git checkout."""
from hashlib import sha256
from pathlib import Path
import json
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path.cwd()
sys.path.insert(0, str(ROOT / "ci"))
import fleetci as ci

OUT = ROOT / "dist/qualified"
UNSIGNED = OUT / "worker-unsigned.apk"
PACKAGE = "local.hwak.fleetworker"


def require(condition, reason):
    if not condition:
        raise ci.Failure(reason)


def identity():
    version = json.loads((ROOT / "ci/version.json").read_bytes())
    require(type(version["code"]) is int and version["code"] > 0, "Invalid versionCode")
    tag = "v" + version["name"]
    require(ci.TAG.fullmatch(tag), "Invalid version name")
    revision = ci.run(["git", "rev-parse", "HEAD"]).decode().strip()
    selected = os.getenv("FLEET_RELEASE_TAG")
    if selected:
        require(tag == selected, "Tag does not match ci/version.json")
        require(ci.run(["git", "rev-parse", selected + "^{commit}"]).decode().strip() == revision,
                "Tag does not identify this checkout")
    return {"version": version, "tag": tag, "commit": revision}


def receipt():
    raw = UNSIGNED.read_bytes()
    return dict(identity(), sha256=sha256(raw).hexdigest(), size=len(raw))


def build():
    meta = identity()
    clean = {k: v for k, v in os.environ.items()
             if not re.search("token|secret|password|credential|signing|release_sources|private_key", k, re.I)}
    subprocess.run(["./gradlew", "--no-daemon", "--offline", ":app:assembleRelease",
                    ":app:testReleaseUnitTest", ":app:lintRelease", ":app:verifyPublicApk"],
                   env=clean, check=True)
    suites = [ET.parse(p).getroot() for p in Path("app/build/test-results/testReleaseUnitTest").glob("TEST-*.xml")]
    counts = {key: sum(int(s.get(key, 0)) for s in suites) for key in ("tests", "skipped", "errors", "failures")}
    require(counts["tests"] > counts["skipped"] and not counts["errors"] and not counts["failures"],
            "No passing Android tests")
    OUT.mkdir(parents=True, exist_ok=True)
    shutil.copyfile("app/build/outputs/apk/release/app-release-unsigned.apk", UNSIGNED)
    ci.verify_public_apk(ROOT, UNSIGNED)
    ci.save(OUT / "build.json", ci.json_bytes(receipt()))
    ci.save(OUT / "tests.json", ci.json_bytes(counts))
    print("Release", meta["tag"], meta["commit"], counts)


def contents(apk):
    # Signing adds JAR metadata. AGP may record a different Git checkout path.
    # Never filter arbitrary META-INF entries, executable code or resources.
    excluded = {"META-INF/MANIFEST.MF", "META-INF/FLEET-WO.SF", "META-INF/FLEET-WO.RSA",
                "META-INF/version-control-info.textproto"}
    with zipfile.ZipFile(apk) as bundle:
        names = bundle.namelist()
        require(len(names) == len(set(names)), "Duplicate entry in APK")
        require(not any(n.startswith("lib/") for n in names), "Review ABI compatibility before adding native libraries")
        return {name: sha256(bundle.read(name)).hexdigest() for name in names if name not in excluded}


def check_manifest(text):
    # aapt xmltree prints attributes one indentation level below each XML element.
    require(not re.search(r"^\s*E: activity(?:-alias)?\b", text, re.M), "Worker must stay headless")
    nodes = re.split(r"^\s*E: ", text, flags=re.M)
    for name in ("WorkerService", "ControlReceiver"):
        found = [n for n in nodes if re.search(r'android:name[^=]*="(?:local\.hwak\.fleetworker)?\.' + name + '"', n)]
        require(len(found) == 1 and re.search(r'android:permission[^=]*="android.permission.DUMP"', found[0]),
                f"Missing DUMP protection on {name}")
    for action in ("BOOT_COMPLETED", "MY_PACKAGE_REPLACED"):
        require(f'"android.intent.action.{action}"' in text, "Missing " + action)


def smoke():
    meta = receipt()
    require(json.loads((OUT / "build.json").read_bytes()) == meta, "Build SHA, version or APK checksum mismatch")
    ci.verify_public_apk(ROOT, UNSIGNED)
    files = contents(UNSIGNED)
    require(files.get("assets/release-public.der") == sha256(Path("app/src/main/assets/release-public.der").read_bytes()).hexdigest(),
            "Wrong release verification key")
    _, aapt = ci.apk_tools()
    report = ci.run([aapt, "dump", "badging", UNSIGNED]).decode()
    version = meta["version"]
    expected = f"package: name='{PACKAGE}' versionCode='{version['code']}' versionName='{version['name']}'"
    require(report.startswith(expected) and "application-debuggable" not in report, "Wrong release package")
    require("sdkVersion:'26'" in report and "targetSdkVersion:'36'" in report, "Review supported device SDKs")
    check_manifest(ci.run([aapt, "dump", "xmltree", UNSIGNED, "AndroidManifest.xml"]).decode())
    print("Verified headless APK, boot, permissions, public assets and digest", meta["sha256"])
    return meta


class StagedMirror(ci.Forge):
    """Gitea returns drafts to the writer via GET /releases/tags/{tag}."""

    def __init__(self, remote, record):
        super().__init__("gitea", remote.repository, remote.http)
        self.tag = record["tag"]
        self.commit = record["commit"]
        self.marker = f'fleet-release:{record["component"]}:{self.tag}:{self.commit}'
        self.release_id = None

    def checked(self, release):
        require(release.get("tag_name") == self.tag and release.get("target_commitish") == self.commit
                and release.get("body") == self.marker and release.get("prerelease") is False
                and isinstance(release.get("draft"), bool), "Unexpected Gitea release identity")
        if self.release_id is None:
            self.release_id = release["id"]
        require(release["id"] == self.release_id, "Gitea release changed during publication")
        return release

    def release(self, tag):
        release = super().release(tag)
        if release is None:
            if self.release_id is not None:
                raise ci.Temporary("release_not_indexed_yet")
            return None
        return self.checked(release)

    def create(self, record):
        draft = self.http.json("POST", self.path + "/releases", {
            "tag_name": self.tag, "target_commitish": self.commit, "name": self.tag,
            "body": self.marker, "draft": True, "prerelease": False,
        })
        require(draft.get("draft") is True, "Gitea did not create a draft")
        return self.checked(draft)

    def publish(self, directory, record):
        # The shared uploader reconciles interrupted uploads and reads back
        # every asset to verify its digest before we make the release visible.
        result = ci.publish(self, directory, record)
        release = self.release(self.tag)
        expected = [file["name"] for file in record["files"]] + ["SHA256SUMS", "release-record.json"]
        require(sorted(a["name"] for a in self.assets(release)) == sorted(expected),
                "Unexpected Gitea release assets")
        if release["draft"]:
            self.http.json("PATCH", self.path + "/releases/" + str(self.release_id), {"draft": False})
            if self.release(self.tag)["draft"]:
                raise ci.Temporary("release_publication_pending")
        return result


def deploy():
    tag = os.getenv("FLEET_RELEASE_TAG")
    event, ref = os.getenv("EVENT"), os.getenv("REF")
    require(tag and ((event == "push" and ref == "refs/tags/" + tag)
                     or (event == "workflow_dispatch" and ref == "refs/heads/main")),
            "A release needs a signed version tag")
    meta = smoke()
    tag, commit = meta["tag"], meta["commit"]
    config = json.loads((ROOT / "ci/component.json").read_bytes())
    directory = ROOT / "dist" / tag
    directory.mkdir(parents=True, exist_ok=True)
    mirror = ci.forge("gitea", config)
    canonical = ci.forge("gitflic", config, canonical=True)

    def transfer():
        # Includes release-record hashes, source commit, RSA manifest, APK signer and package verification.
        record = ci.fetch_canonical(canonical, ROOT, directory, config, tag, commit)
        require(contents(UNSIGNED) == contents(directory / ci.ANDROID_APK),
                "Canonical signed APK differs from the Gitea build")
        return StagedMirror(mirror, record).publish(directory, record)

    print(json.dumps(ci.retry(transfer, directory / "release-state.json"), sort_keys=True))


if __name__ == "__main__":
    try:
        {"build": build, "smoke": smoke, "deploy": deploy}[sys.argv[1]]()
    except ci.Failure as error:
        raise SystemExit(str(error)) from None
