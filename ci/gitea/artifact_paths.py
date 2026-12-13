"""Keep the installation prefix when the pinned Actions clients resolve Twirp routes."""
from pathlib import Path


def adapt(source):
    for old, new in [
        ("return new URL(resultsUrl).origin;", 'return new URL(resultsUrl).href.replace(/\\/?$/, "/");'),
        ("new URL(`/twirp/", "new URL(`twirp/"),
    ]:
        if source.count(old) != 1:
            raise ValueError("Review updated artifact client before changing URL resolution")
        source = source.replace(old, new)
    return source


if __name__ == "__main__":
    for action in ("upload-artifact", "download-artifact"):
        path = Path("/opt/fleet/actions") / action / "dist/index.js"
        path.write_text(adapt(path.read_text()))
