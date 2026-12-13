"""Keep public Gitea paths and bind pull requests and releases to their exact refs."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "gitea"))
import checkout


class GiteaCheckoutTests(unittest.TestCase):
    def env(self, **overrides):
        return dict({"GITEA_WEB_URL": "https://gitea.example.invalid/git/", "GITEA_REPOSITORY": "team/component",
                     "FLEET_RELEASE_TAG": "v0.2.1", "REVISION": "a" * 40, "EVENT": "push",
                     "REF": "refs/tags/v0.2.1"}, **overrides)

    def test_subpath_and_exact_tag(self):
        self.assertEqual(checkout.source(self.env()),
                         ("https://gitea.example.invalid/git/team/component.git", "refs/tags/v0.2.1"))

    def test_pr_checks_head_and_cannot_trigger_release(self):
        self.assertEqual(checkout.source(self.env(EVENT="pull_request", FLEET_RELEASE_TAG=""))[1], "a" * 40)
        with self.assertRaises(ValueError):
            checkout.source(self.env(EVENT="pull_request"))

    def test_malformed_refs_and_credentials_rejected(self):
        for change in ({"FLEET_RELEASE_TAG": "v0.2.1; touch unexpected"}, {"REF": "refs/tags/v0.2.2"},
                       {"GITEA_WEB_URL": "https://user:secret@gitea.example.invalid/git"},
                       {"GITEA_REPOSITORY": "team/../other"}, {"REVISION": "--upload-pack"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                checkout.source(self.env(**change))
