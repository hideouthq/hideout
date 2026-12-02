import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import plan


class PlanTests(unittest.TestCase):
    def test_suites_cover_cross_module_inputs(self):
        cases = {
            "README.md": (),
            "docs/readme/hero.webp": (),
            "release-notes/art/new.webp": ("release",),
            "tools/release/test_release.py": ("release",),
            "tools/link/ingame/dist/panorama/layout/readme.md": ("link", "ingame"),
            "tools/link/testdata/bridge/index.html": ("link",),
            "ingame/src/layout/hideout/root.xml": ("ingame",),
            "ingame/fixtures/game-ready.json": ("ingame", "shared"),
            "core/test@jvm/X.kt": ("core",),
            "app/shared/test/X.kt": ("shared",),
            "app/desktopApp/src/test/kotlin/X.kt": ("desktopApp",),
            "app/desktopTools/src/gg/hideouthq/tools/CustomGamesRender.kt": ("desktopTools",),
            "app/desktopApp/src/main/kotlin/X.kt": ("shared", "desktopApp", "desktopTools"),
            "app/desktopApp/src/main/kotlin/gg/hideouthq/customgames/GamesFolder.kt":
                ("shared", "desktopApp", "desktopTools", "link"),
            "app/shared/src/gg/hideouthq/feature/ingame/InGameWire.kt": ("--all",),
            "app/shared/testResources/crash/dump.json": ("--all",),
            "core/testResources/preview/signing.json": ("--all",),
            "app/desktopApp/module.yaml": ("--all",),
            "app/shared/composeResources/files/licenses/README.md": ("--all",),
            "ci/test.sh": ("--all",),
            "some-new-tool/README.md": ("--all",),
        }
        for path, suites in cases.items():
            with self.subTest(path=path):
                self.assertEqual(suites, plan.suites_for(path))

    def test_shared_ui_and_crash_changes_run_consumers_while_wire_contracts_keep_the_full_gate(self):
        modules = ("shared", "desktopApp", "desktopTools")
        for path in (
            "src/gg/hideouthq/feature/settings/SettingsCopy.kt",
            "src/gg/hideouthq/feature/customgames/Present.kt",
            "src/gg/hideouthq/core/crash/CrashWatch.kt",
            "src/gg/hideouthq/core/designsystem/component/HideoutButton.kt",
            "src/gg/hideouthq/core/ui/PatientClipboard.kt",
            "composeResources/values/strings.xml",
        ):
            with self.subTest(path=path):
                self.assertEqual(modules, plan.suites_for("app/shared/" + path))
        for path in (
            "src/gg/hideouthq/feature/ingame/InGame.kt",
            "src/gg/hideouthq/core/customgames/LinkEvents.kt",
            "src/gg/hideouthq/core/appupdate/ReleaseFeed.kt",
            "src/gg/hideouthq/feature/settings/new-format.json",
            "proto/deadlock_match_metadata.proto",
        ):
            with self.subTest(path=path):
                self.assertEqual(("--all",), plan.suites_for("app/shared/" + path))

    def test_combines_commit_range_index_worktree_and_untracked(self):
        # A scratch repository keeps this independent of checkout depth and project history.
        env = dict(PATH=os.environ["PATH"], GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        with tempfile.TemporaryDirectory() as repo, patch.dict(os.environ, env, clear=True):
            self.addCleanup(os.chdir, Path.cwd())
            os.chdir(repo)

            def git(*args):
                return plan.output("git", "-c", "user.name=Test", "-c", "user.email=test@example.com", *args)

            def write(path, content):
                target = Path(path)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(content)

            git("init", "-q")
            write("tools/link/old.go", "helper")
            write("core/test/Test.kt", "core")
            write("app/shared/test/S.kt", "shared")
            write("app/desktopApp/src/test/T.kt", "desktop")
            git("add", ".")
            git("commit", "-qm", "base")
            base = git("rev-parse", "HEAD").decode().strip()
            self.assertEqual(["none"], plan.select(base))
            git("mv", "tools/link/old.go", "README.md")
            git("commit", "-qm", "rename")
            write("ingame/src/menu.ts", "menu")
            git("add", ".")
            git("commit", "-qm", "add menu")
            git("rm", "-q", "core/test/Test.kt")
            write("app/shared/test/S.kt", "staged")
            git("add", ".")
            write("app/shared/test/S.kt", "shared")
            Path("app/desktopApp/src/test/T.kt").unlink()
            write("tools/release/new\nfile.py", "untracked")
            self.assertEqual(["core", "desktopApp", "ingame", "link", "release", "shared"], plan.select(base))
            self.assertEqual(["core", "desktopApp", "release", "shared"], plan.select("HEAD"))
            write("unknown", "new input")
            self.assertEqual(["--all"], plan.select(base))

    def test_runner_defaults_to_changed_and_rejects_overlapping_suites(self):
        with tempfile.TemporaryDirectory() as repo:
            ci = Path(repo) / "ci"
            ci.mkdir()
            runner = ci / "test.sh"
            shutil.copy2(Path(__file__).with_name("test.sh"), runner)
            # Exercise the argument parser without a toolchain or build image.
            (ci / "plan.py").write_text('import sys\nassert len(sys.argv) == 1\nprint("none")\n')
            for args in ([], ["--changed"]):
                result = subprocess.run([runner, *args], check=True, capture_output=True, text=True)
                self.assertEqual("Test suites: none", result.stdout.strip())
            for args in (["kotlin", "core"], ["core", "kotlin"], ["link", "link"], ["core", "core"],
                         ["--all", "release"], ["--changed", "main", "HEAD"]):
                with self.subTest(args=args):
                    result = subprocess.run([runner, *args], capture_output=True, text=True)
                    self.assertEqual(2, result.returncode, result.stderr)

    def test_only_caches_for_selected_suites_are_restored(self):
        for suites, cache in [
            (["none"], "none"),
            (["release"], "none"),
            (["ingame", "link"], "go"),
            (["desktopTools"], "kotlin"),
            (["ingame", "shared"], "kotlin go"),
            (["--all"], "kotlin go"),
        ]:
            with self.subTest(suites=suites):
                self.assertEqual(cache, plan.caches_for(suites))

    def test_only_a_successful_push_can_supply_the_base(self):
        with tempfile.TemporaryDirectory() as repo:
            event = Path(repo) / "event.json"
            event.write_text('{"before":"abcdef","created":false,"forced":false,"deleted":false}')
            env = dict(GITHUB_EVENT_PATH=str(event), GITHUB_REF_NAME="main", GITHUB_EVENT_NAME="push")
            with patch.dict(os.environ, env), patch.object(plan, "output") as gh, patch("subprocess.run") as fetch:
                for conclusion in (b"", b"failure", b"cancelled", b"null"):
                    gh.return_value = conclusion
                    self.assertIsNone(plan.push_base())
                fetch.assert_not_called()
                gh.return_value = b"success\n"
                self.assertEqual("abcdef", plan.push_base())
                self.assertIn("abcdef", gh.call_args.args)
                fetch.assert_called_once()
                gh.reset_mock()
                event.write_text('{"before":"abcdef","created":false,"forced":true,"deleted":false}')
                self.assertIsNone(plan.push_base())
                os.environ["GITHUB_EVENT_NAME"] = "workflow_dispatch"
                self.assertIsNone(plan.push_base())
                gh.assert_not_called()
