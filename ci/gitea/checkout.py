"""Installed in the isolated runner image. Anonymous HTTPS checkout, including subpath installations."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import urllib.parse


def source(env):
    base = env["GITEA_WEB_URL"].rstrip("/")
    repo, tag, sha = env["GITEA_REPOSITORY"], env.get("FLEET_RELEASE_TAG", ""), env["REVISION"]
    url = urllib.parse.urlsplit(base)
    if (url.scheme != "https" or not url.hostname or url.username is not None or url.query or url.fragment
            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*/[A-Za-z0-9][A-Za-z0-9_.-]*", repo)):
        raise ValueError("Invalid public Gitea repository")
    if not re.fullmatch("[a-f0-9]{40}", sha):
        raise ValueError("Invalid revision")
    if tag and not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+(?:[-+][A-Za-z0-9.-]+)?", tag):
        raise ValueError("Invalid version tag")
    if env["EVENT"] == "pull_request" and tag:
        raise ValueError("A PR must check its own head")
    if env["EVENT"] == "push" and tag and env["REF"] != "refs/tags/" + tag:
        raise ValueError("Tag event mismatch")
    return base + "/" + repo + ".git", ("refs/tags/" + tag if tag else sha)


def checkout(env):
    remote, ref = source(env)
    tag = env.get("FLEET_RELEASE_TAG", "")
    directory = Path("source")
    directory.mkdir()

    def git(*args):
        return subprocess.check_output(["git", "-c", "credential.helper=", *args], cwd=directory).decode().strip()

    git("init", "-q")
    git("remote", "add", "origin", remote)
    git("fetch", "--quiet", "--no-recurse-submodules", "--no-tags", "--depth=1", "origin",
        f"{ref}:{ref}" if tag else ref)
    commit = git("rev-parse", "FETCH_HEAD^{commit}")
    if not tag or env["EVENT"] != "workflow_dispatch":
        if commit != env["REVISION"]:
            raise ValueError("Remote ref moved away from the requested revision")
    if tag:
        # Restrict trust to the release operator's public key provisioned by the runner admin.
        with tempfile.TemporaryDirectory() as home:
            gpg_env = dict(os.environ, GNUPGHOME=home)
            subprocess.run(["gpg", "--batch", "--quiet", "--import", "/opt/fleet/operator.gpg"],
                           env=gpg_env, check=True, stderr=subprocess.PIPE)
            subprocess.run(["git", "verify-tag", ref], cwd=directory, env=gpg_env,
                           check=True, stderr=subprocess.PIPE)
        if git("for-each-ref", "--format=%(tag)", ref) != tag:
            raise ValueError("Signed tag name mismatch")
    git("checkout", "--quiet", "--detach", commit)
    print("Verified checkout", commit, tag)


if __name__ == "__main__":
    checkout(os.environ)
