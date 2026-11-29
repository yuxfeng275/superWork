#!/usr/bin/env python3
"""night_delivery.py 的本地契约测试。使用临时 Git 仓库和假 Maven，不访问网络。"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "night_delivery.py"
ATTEMPT_A = "11111111-1111-4111-8111-111111111111"
ATTEMPT_B = "22222222-2222-4222-8222-222222222222"
ATTEMPT_C = "33333333-3333-4333-8333-333333333333"
sys.path.insert(0, str(HERE))
import night_delivery as nd  # noqa: E402


def git(repo, *args):
    return subprocess.run(
        ["git", "-C", str(repo), *args], text=True, capture_output=True, check=True
    ).stdout.strip()


def init_repo(root):
    root = Path(root)
    root.mkdir(parents=True, exist_ok=True)
    subprocess.run(["git", "init", "-q", str(root)], check=True)
    git(root, "symbolic-ref", "HEAD", "refs/heads/main")
    git(root, "config", "user.email", "night-delivery@example.invalid")
    git(root, "config", "user.name", "Night Delivery Test")
    (root / ".gitignore").write_text("backend/target/\n", encoding="utf-8")
    (root / "backend").mkdir()
    (root / "backend" / "pom.xml").write_text("<project/>\n", encoding="utf-8")
    commit(root, "initial")
    return root


def commit(repo, message, *, allow_empty=False):
    git(repo, "add", "-A")
    args = ["commit", "-q", "-m", message]
    if allow_empty:
        args.insert(1, "--allow-empty")
    git(repo, *args)
    return git(repo, "rev-parse", "HEAD")


def tree(repo, commit_id):
    return git(repo, "rev-parse", f"{commit_id}^{{tree}}")


def fake_java(root, major=17):
    home = Path(root) / f"java-{major}"
    (home / "bin").mkdir(parents=True, exist_ok=True)
    java = home / "bin" / "java"
    java.write_text(f'#!/bin/sh\necho \'openjdk version "{major}.0.7"\' >&2\n', encoding="utf-8")
    java.chmod(0o755)
    return home


FAKE_MVN = r'''#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

CASES = json.loads(__CASES__)
MODE = __MODE__
MARKER = Path(__MARKER__)
args = sys.argv[1:]
if "-o" not in args or "-DfailIfNoTests=true" not in args:
    sys.exit(8)
if "-Dtest=" + ",".join(CASES) not in args:
    sys.exit(9)
for key in os.environ:
    upper = key.upper()
    if upper.startswith("SPRING_DATASOURCE_") or upper in {
        "SPRING_APPLICATION_JSON", "SPRING_CONFIG_LOCATION"
    }:
        sys.exit(10)
late = os.environ.get("LATE_OUT")
if late:
    Path(late).write_text("other process\n", encoding="utf-8")
MARKER.write_text(str(Path.cwd()), encoding="utf-8")
if MODE == "maven_fail":
    sys.exit(7)
if MODE == "missing_report":
    sys.exit(0)
reports = Path.cwd() / "target" / "surefire-reports"
reports.mkdir(parents=True, exist_ok=True)
first = next(iter(CASES))
for classname, methods in CASES.items():
    methods = list(methods)
    if MODE == "missing_case" and classname == first:
        methods = methods[:-1]
    failures = errors = skipped = 0
    cases = []
    for index, method in enumerate(methods):
        tag = ""
        if index == 0 and MODE == "failure":
            tag, failures = '<failure message="synthetic"/>', 1
        elif index == 0 and MODE == "skipped":
            tag, skipped = '<skipped message="synthetic"/>', 1
        cases.append(f'<testcase classname="{classname}" name="{method}">{tag}</testcase>')
    xml = (
        '<?xml version="1.0" encoding="UTF-8"?>'
        f'<testsuite name="{classname}" tests="{len(methods)}" failures="{failures}" '
        f'errors="{errors}" skipped="{skipped}">' + "".join(cases) + "</testsuite>"
    )
    (reports / f"TEST-{classname}.xml").write_text(xml, encoding="utf-8")
'''


def fake_mvn(root, mode="pass"):
    bin_dir = Path(root) / f"bin-{mode}"
    bin_dir.mkdir(parents=True)
    marker = bin_dir / f"mvn-{mode}.marker"
    script = bin_dir / "mvn"
    script.write_text(
        FAKE_MVN.replace("__CASES__", repr(json.dumps(nd.EXPECTED_TESTS)))
        .replace("__MODE__", repr(mode))
        .replace("__MARKER__", repr(str(marker))),
        encoding="utf-8",
    )
    script.chmod(0o755)
    return bin_dir, marker


def run_cli(*args, env=None):
    merged = os.environ.copy()
    if env:
        merged.update(env)
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args], env=merged, text=True, capture_output=True
    )


def passing_test_receipt(
    repo, candidate, *, attempt_id=ATTEMPT_A, maven_exit=0, java_major=17, remove_one=False
):
    tests = [
        {"class": classname, "name": method, "status": "PASSED"}
        for classname, methods in nd.EXPECTED_TESTS.items()
        for method in methods
    ]
    if remove_one:
        tests.pop()
    return {
        "schema": nd.SCHEMA_TEST,
        "attempt_id": attempt_id,
        "commit": candidate,
        "tree": tree(repo, candidate),
        "clean": True,
        "java_major": java_major,
        "maven_exit": maven_exit,
        "tests": tests,
    }


def write_json(path, payload):
    target = Path(path)
    target.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    return target.read_bytes()


def release_repo(root, *, fake_merge=False):
    repo = init_repo(root)
    (repo / "base.txt").write_text("base\n", encoding="utf-8")
    baseline = commit(repo, "baseline")
    if fake_merge:
        (repo / "candidate.txt").write_text("candidate\n", encoding="utf-8")
        candidate = commit(repo, "candidate")
        merge_id = commit(repo, "fake merge", allow_empty=True)
    else:
        git(repo, "checkout", "-q", "-b", "feature")
        (repo / "candidate.txt").write_text("candidate\n", encoding="utf-8")
        candidate = commit(repo, "candidate")
        git(repo, "checkout", "-q", "main")
        git(repo, "merge", "-q", "--no-ff", "feature", "-m", "merge candidate")
        merge_id = git(repo, "rev-parse", "HEAD")
    return repo, baseline, candidate, merge_id


def release_payload(
    repo, baseline, candidate, merge_id, test_bytes, artifact_sha, attempt_id=ATTEMPT_A
):
    candidate_tree = tree(repo, candidate)
    reviews = {
        stage: {"status": "PASS", "commit": candidate, "tree": candidate_tree}
        for stage in nd.REVIEW_STAGES
    }
    return {
        "schema": nd.SCHEMA_RELEASE,
        "test_attempt_id": attempt_id,
        "baseline": {"commit": baseline, "tree": tree(repo, baseline)},
        "candidate": {"commit": candidate, "tree": candidate_tree},
        "test_receipt_sha256": hashlib.sha256(test_bytes).hexdigest(),
        "reviews": reviews,
        "merge": {"commit": merge_id, "tree": tree(repo, merge_id)},
        "deployment": {
            "commit": merge_id,
            "artifact_sha256": artifact_sha,
            "application_verified": True,
            "tool_verified": True,
        },
    }


class TestCommand(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def fixture(self, mode="pass", major=17):
        repo = init_repo(self.root / f"repo-{mode}-{major}")
        java_home = fake_java(self.root, major)
        bin_dir, marker = fake_mvn(self.root, mode)
        stale = repo / "backend" / "target" / "surefire-reports" / "TEST-stale.xml"
        stale.parent.mkdir(parents=True)
        stale.write_text("<testsuite><testcase classname=\"old\" name=\"old\"/></testsuite>")
        return repo, java_home, marker, stale

    def test_archives_commit_runs_in_temp_and_writes_receipt(self):
        repo, java_home, marker, stale = self.fixture()
        out = self.root / "test.json"
        env = {
            "PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", ""),
            "SPRING_DATASOURCE_URL": "jdbc:mysql://prod.invalid/db",
            "SPRING_CONFIG_LOCATION": "/tmp/ignored.yml",
        }

        proc = run_cli(
            "test", "--repo", str(repo), "--java-home", str(java_home), "--attempt-id", ATTEMPT_A, "--out", str(out), env=env
        )

        self.assertEqual(proc.returncode, 0, proc.stderr)
        receipt = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(receipt["commit"], git(repo, "rev-parse", "HEAD"))
        self.assertEqual(receipt["tree"], tree(repo, receipt["commit"]))
        self.assertTrue(receipt["clean"])
        self.assertEqual(receipt["java_major"], 17)
        self.assertEqual(receipt["attempt_id"], ATTEMPT_A)
        self.assertEqual(receipt["maven_exit"], 0)
        self.assertEqual(len(receipt["tests"]), 20)
        self.assertTrue(all(item["status"] == "PASSED" for item in receipt["tests"]))
        self.assertNotIn(str(repo), json.dumps(receipt))
        self.assertTrue(stale.exists(), "调用者 target 不应被改动")
        self.assertNotEqual(Path(marker.read_text()).resolve(), (repo / "backend").resolve())

    def test_existing_output_is_refused_before_maven(self):
        repo, java_home, marker, _ = self.fixture()
        out = self.root / "existing.json"
        out.write_text("keep\n", encoding="utf-8")
        env = {"PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", "")}

        proc = run_cli(
            "test", "--repo", str(repo), "--java-home", str(java_home), "--attempt-id", ATTEMPT_A, "--out", str(out), env=env
        )

        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(out.read_text(encoding="utf-8"), "keep\n")
        self.assertFalse(marker.exists())

    def test_concurrent_output_creation_is_not_overwritten(self):
        repo, java_home, marker, _ = self.fixture()
        out = self.root / "race.json"
        env = {
            "PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", ""),
            "LATE_OUT": str(out),
        }

        proc = run_cli(
            "test", "--repo", str(repo), "--java-home", str(java_home), "--attempt-id", ATTEMPT_A, "--out", str(out), env=env
        )

        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(out.read_text(encoding="utf-8"), "other process\n")

    def test_maven_failure_writes_no_receipt(self):
        repo, java_home, marker, _ = self.fixture("maven_fail")
        out = self.root / "failed.json"
        env = {"PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", "")}

        proc = run_cli(
            "test", "--repo", str(repo), "--java-home", str(java_home), "--attempt-id", ATTEMPT_A, "--out", str(out), env=env
        )

        self.assertNotEqual(proc.returncode, 0)
        self.assertFalse(out.exists())
        self.assertIn("Maven 失败", proc.stderr)

    def test_missing_nonpassing_or_short_reports_write_no_receipt(self):
        for mode in ("missing_report", "missing_case", "failure", "skipped"):
            with self.subTest(mode=mode):
                repo, java_home, marker, _ = self.fixture(mode)
                out = self.root / f"{mode}.json"
                env = {"PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", "")}
                proc = run_cli(
                    "test",
                    "--repo",
                    str(repo),
                    "--java-home",
                    str(java_home),
                    "--attempt-id",
                    ATTEMPT_A,
                    "--out",
                    str(out),
                    env=env,
                )
                self.assertNotEqual(proc.returncode, 0)
                self.assertFalse(out.exists(), mode)

    def test_requires_java_17(self):
        repo, java_home, marker, _ = self.fixture(major=11)
        env = {"PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", "")}
        proc = run_cli(
            "test",
            "--repo",
            str(repo),
            "--java-home",
            str(java_home),
            "--attempt-id",
            ATTEMPT_A,
            env=env,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertFalse(marker.exists())

    def test_attempt_id_must_be_canonical_uuid(self):
        repo, java_home, marker, _ = self.fixture()
        out = self.root / "bad-attempt.json"
        env = {"PATH": str(marker.parent) + os.pathsep + os.environ.get("PATH", "")}
        proc = run_cli(
            "test",
            "--repo",
            str(repo),
            "--java-home",
            str(java_home),
            "--attempt-id",
            "NOT-A-UUID",
            "--out",
            str(out),
            env=env,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertFalse(out.exists())
        self.assertFalse(marker.exists())


class TestVerify(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def fixture(self):
        repo, baseline, candidate, merge_id = release_repo(self.root / "repo")
        artifact = self.root / "artifact.bin"
        artifact.write_bytes(b"release artifact\n")
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        test_bytes = write_json(
            self.root / "test.json", passing_test_receipt(repo, candidate)
        )
        release = release_payload(repo, baseline, candidate, merge_id, test_bytes, digest)
        return repo, baseline, candidate, merge_id, artifact, test_bytes, release

    def verify(self, repo, release, test_path, artifact, attempt_id=ATTEMPT_A):
        release_path = self.root / "release.json"
        write_json(release_path, release)
        return run_cli(
            "verify",
            "--repo",
            str(repo),
            "--attempt-id",
            attempt_id,
            "--receipt",
            str(release_path),
            "--test-receipt",
            str(test_path),
            "--artifact",
            str(artifact),
        )

    def test_valid_release_passes_and_is_read_only(self):
        repo, _, _, _, artifact, _, release = self.fixture()
        before = git(repo, "status", "--porcelain=v1", "--untracked-files=all")
        proc = self.verify(repo, release, self.root / "test.json", artifact)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(json.loads(proc.stdout)["ok"])
        self.assertEqual(before, git(repo, "status", "--porcelain=v1", "--untracked-files=all"))

    def test_rejects_artifact_mismatch(self):
        repo, _, _, _, artifact, _, release = self.fixture()
        release["deployment"]["artifact_sha256"] = "a" * 64
        proc = self.verify(repo, release, self.root / "test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("产物 SHA256 不一致", proc.stderr)

    def test_rejects_bad_test_receipts(self):
        cases = {
            "maven_nonzero": {"maven_exit": 1},
            "missing_case": {"remove_one": True},
            "maven_bool": {"maven_exit": False},
            "java_float": {"java_major": 17.0},
        }
        for label, overrides in cases.items():
            with self.subTest(label=label):
                repo, baseline, candidate, merge_id = release_repo(self.root / f"repo-{label}")
                test_data = passing_test_receipt(repo, candidate, **overrides)
                test_bytes = write_json(self.root / f"test-{label}.json", test_data)
                digest = hashlib.sha256(b"artifact\n").hexdigest()
                artifact = self.root / f"artifact-{label}.bin"
                artifact.write_bytes(b"artifact\n")
                release = release_payload(
                    repo, baseline, candidate, merge_id, test_bytes, digest
                )
                proc = self.verify(repo, release, self.root / f"test-{label}.json", artifact)
                self.assertNotEqual(proc.returncode, 0)
                if label in {"maven_bool", "java_float"}:
                    self.assertIn("整数", proc.stderr)

    def test_failed_attempt_cannot_reuse_previous_success_receipt(self):
        repo, baseline, candidate, merge_id = release_repo(self.root / "retry")
        git(repo, "checkout", "-q", "--detach", candidate)
        java_home = fake_java(self.root, 17)
        bin_a, marker_a = fake_mvn(self.root / "mvn-a", "pass")
        bin_b, marker_b = fake_mvn(self.root / "mvn-b", "maven_fail")
        out_a = self.root / "attempt-a.json"
        out_b = self.root / "attempt-b.json"

        proc_a = run_cli(
            "test",
            "--repo",
            str(repo),
            "--java-home",
            str(java_home),
            "--attempt-id",
            ATTEMPT_A,
            "--out",
            str(out_a),
            env={"PATH": str(bin_a) + os.pathsep + os.environ.get("PATH", "")},
        )
        self.assertEqual(proc_a.returncode, 0, proc_a.stderr)
        self.assertEqual(json.loads(out_a.read_text())["attempt_id"], ATTEMPT_A)

        proc_b = run_cli(
            "test",
            "--repo",
            str(repo),
            "--java-home",
            str(java_home),
            "--attempt-id",
            ATTEMPT_B,
            "--out",
            str(out_b),
            env={"PATH": str(bin_b) + os.pathsep + os.environ.get("PATH", "")},
        )
        self.assertNotEqual(proc_b.returncode, 0)
        self.assertFalse(out_b.exists(), "失败作业不得输出测试回执")
        self.assertTrue(marker_a.exists())
        self.assertTrue(marker_b.exists())

        artifact = self.root / "retry-artifact.bin"
        artifact.write_bytes(b"artifact\n")
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        release = release_payload(
            repo,
            baseline,
            candidate,
            merge_id,
            out_a.read_bytes(),
            digest,
            attempt_id=ATTEMPT_B,
        )
        proc = self.verify(repo, release, out_a, artifact, attempt_id=ATTEMPT_B)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("测试回执 attempt_id", proc.stderr)

    def test_release_attempt_id_must_match_expected(self):
        repo, baseline, candidate, merge_id = release_repo(self.root / "release-id")
        test_bytes = write_json(
            self.root / "release-id-test.json",
            passing_test_receipt(repo, candidate, attempt_id=ATTEMPT_B),
        )
        artifact = self.root / "release-id-artifact.bin"
        artifact.write_bytes(b"artifact\n")
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        release = release_payload(
            repo,
            baseline,
            candidate,
            merge_id,
            test_bytes,
            digest,
            attempt_id=ATTEMPT_A,
        )
        proc = self.verify(
            repo, release, self.root / "release-id-test.json", artifact, attempt_id=ATTEMPT_B
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("发布回执 test_attempt_id", proc.stderr)

    def test_rejects_test_receipt_hash_mismatch(self):
        repo, _, _, _, artifact, _, release = self.fixture()
        test_path = self.root / "test.json"
        test_path.write_text(test_path.read_text(encoding="utf-8") + "\n", encoding="utf-8")
        proc = self.verify(repo, release, test_path, artifact)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("SHA256 不匹配", proc.stderr)

    def test_rejects_old_test_receipt(self):
        repo, baseline, candidate, merge_id, artifact, _, release = self.fixture()
        git(repo, "checkout", "-q", "-b", "later", candidate)
        (repo / "later.txt").write_text("later\n", encoding="utf-8")
        later = commit(repo, "later")
        git(repo, "checkout", "-q", "main")
        release["candidate"] = {"commit": later, "tree": tree(repo, later)}
        release["reviews"] = {
            stage: {"status": "PASS", "commit": later, "tree": tree(repo, later)}
            for stage in nd.REVIEW_STAGES
        }
        release["merge"] = {"commit": merge_id, "tree": tree(repo, merge_id)}
        proc = self.verify(repo, release, self.root / "test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("未绑定候选", proc.stderr)

    def test_rejects_noncanonical_reviews(self):
        repo, _, _, _, artifact, _, release = self.fixture()
        release["reviews"]["final_review"]["status"] = "PASSED"
        proc = self.verify(repo, release, self.root / "test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)

        release["reviews"] = [{"stage": "initial_review", "status": "PASS"}]
        proc = self.verify(repo, release, self.root / "test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)

    def test_rejects_older_baseline_that_is_not_first_parent(self):
        repo = init_repo(self.root / "older-baseline")
        (repo / "base.txt").write_text("base\n", encoding="utf-8")
        older = commit(repo, "older baseline")
        (repo / "main.txt").write_text("main\n", encoding="utf-8")
        first_parent = commit(repo, "current main")
        git(repo, "checkout", "-q", "-b", "feature")
        (repo / "candidate.txt").write_text("candidate\n", encoding="utf-8")
        candidate = commit(repo, "candidate")
        git(repo, "checkout", "-q", "main")
        git(repo, "merge", "-q", "--no-ff", "feature", "-m", "merge candidate")
        merge_id = git(repo, "rev-parse", "HEAD")
        self.assertNotEqual(older, first_parent)
        test_bytes = write_json(
            self.root / "older-test.json", passing_test_receipt(repo, candidate)
        )
        artifact = self.root / "older.bin"
        artifact.write_bytes(b"artifact\n")
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        release = release_payload(repo, older, candidate, merge_id, test_bytes, digest)
        proc = self.verify(repo, release, self.root / "older-test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("父节点必须", proc.stderr)

    def test_rejects_fake_merge(self):
        repo, baseline, candidate, fake_merge = release_repo(
            self.root / "fake", fake_merge=True
        )
        test_bytes = write_json(self.root / "fake-test.json", passing_test_receipt(repo, candidate))
        artifact = self.root / "fake.bin"
        artifact.write_bytes(b"artifact\n")
        digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
        release = release_payload(repo, baseline, candidate, fake_merge, test_bytes, digest)
        proc = self.verify(repo, release, self.root / "fake-test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("父节点必须", proc.stderr)

    def test_rejects_deployment_version_mismatch(self):
        repo, _, candidate, _, artifact, _, release = self.fixture()
        release["deployment"]["commit"] = candidate
        proc = self.verify(repo, release, self.root / "test.json", artifact)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("部署 commit", proc.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
