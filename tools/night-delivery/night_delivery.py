#!/usr/bin/env python3
"""夜间交付测试回执与发布回执校验（仅标准库）。

test：从指定 Git commit 用 git archive 导出 backend 到全新临时目录，离线运行现有
合成权限测试，读取该临时目录的新 Surefire 报告，生成最小 JSON 回执后释放临时目录。
verify：只读校验发布回执、测试回执和本地产物 SHA256，不创建审查结论或触发发布。
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

SCHEMA_TEST = "night-delivery-test/v1"
SCHEMA_RELEASE = "night-delivery-release/v1"
MAVEN_TIMEOUT = 900

TEST_CLASSES = (
    "com.bu.management.mapper.AiRunReadScopeIntegrationTest",
    "com.bu.management.controller.AiRunControllerAccessTest",
    "com.bu.management.service.AiRunAccessServiceTest",
)
EXPECTED_TESTS = {
    "com.bu.management.mapper.AiRunReadScopeIntegrationTest": (
        "ordinaryMemberSeesOnlyOwnRuns",
        "revokedProjectAccessHidesOwnAndReviewerRuns",
        "runWithoutProjectIsAdminOnly",
        "projectManagerSeesManagedProjects",
        "reviewerSeesOnlyPendingAssignmentsWithProjectAccess",
        "expiredPendingAssignmentNoLongerAuthorizesListOrDetail",
        "unexpiredAndNoDuePendingAssignmentsStillAuthorize",
        "resolvedAssignmentNoLongerVisible",
        "adminSeesEverything",
        "explicitFiltersOnlyNarrow",
        "projectManageOnlyAppliesToOwnOrAssignedRuns",
        "scopeIsAppliedBeforeLimit",
        "detailUsesSameScope",
    ),
    "com.bu.management.controller.AiRunControllerAccessTest": (
        "listUsesScopedService",
        "detailOutsideScopeDoesNotQueryChildren",
        "detailInsideScopeKeepsResponseShape",
    ),
    "com.bu.management.service.AiRunAccessServiceTest": (
        "ordinaryMemberUsesScopedQuery",
        "globalAdminUsesAdminBypass",
        "projectManagePermissionDoesNotBecomeGlobalAdmin",
        "detailReturnsNullWhenOutsideScope",
    ),
}
EXPECTED_IDS = {
    f"{classname}#{method}"
    for classname, methods in EXPECTED_TESTS.items()
    for method in methods
}
REVIEW_STAGES = ("initial_review", "final_review", "main_acceptance")
SHA_RE = re.compile(r"^[0-9a-f]{40}(?:[0-9a-f]{24})?$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")

# 这些环境变量可能把 Spring 测试指到外部数据源/配置；当前套件不依赖外部连接。
SCRUB_ENV_PREFIXES = ("SPRING_DATASOURCE_", "SPRING_PROFILES_", "SPRING_CONFIG_")
SCRUB_ENV_KEYS = {"SPRING_APPLICATION_JSON"}


class DeliveryError(RuntimeError):
    pass


def _run(command, *, cwd=None, env=None, text=True, timeout=MAVEN_TIMEOUT):
    try:
        return subprocess.run(
            command, cwd=cwd, env=env, text=text, capture_output=True, timeout=timeout
        )
    except FileNotFoundError as exc:
        raise DeliveryError(f"找不到命令：{command[0]}") from exc
    except subprocess.TimeoutExpired as exc:
        raise DeliveryError(f"命令执行超时：{command[0]}") from exc


def _git(repo, *args, check=True):
    proc = _run(["git", "-C", str(repo), *args])
    if check and proc.returncode != 0:
        raise DeliveryError(f"git 校验失败：{args[0]}")
    return proc


def repo_root(path):
    candidate = Path(path).expanduser()
    if not candidate.exists():
        raise DeliveryError("仓库路径不存在")
    return Path(_git(candidate, "rev-parse", "--show-toplevel").stdout.strip()).resolve()


def require_clean(repo, phase):
    dirty = _git(repo, "status", "--porcelain=v1", "--untracked-files=all").stdout.strip()
    if dirty:
        raise DeliveryError(f"{phase} Git 工作树不干净")


def _object(repo, ref, suffix):
    proc = _git(repo, "rev-parse", "--verify", "--quiet", f"{ref}^{{{suffix}}}", check=False)
    if proc.returncode != 0:
        raise DeliveryError(f"Git 引用不存在：{ref}")
    value = proc.stdout.strip().lower()
    if not SHA_RE.fullmatch(value):
        raise DeliveryError("Git 对象 ID 不合法")
    return value


def resolve_commit(repo, ref):
    return _object(repo, ref, "commit")


def resolve_tree(repo, commit):
    return _object(repo, commit, "tree")


def merge_parents(repo, commit):
    fields = _git(repo, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    if not fields:
        raise DeliveryError("无法读取合并提交父节点")
    return fields[1:]


def resolve_java_home(explicit):
    if explicit:
        home = Path(explicit).expanduser()
    else:
        helper = Path("/usr/libexec/java_home")
        if not helper.is_file():
            raise DeliveryError("请通过 --java-home 指定 Java 17")
        proc = _run([str(helper), "-v", "17"])
        if proc.returncode != 0:
            raise DeliveryError("本机找不到 Java 17")
        home = Path(proc.stdout.strip())
    home = home.resolve()
    java = home / "bin" / "java"
    if not java.is_file():
        raise DeliveryError("JAVA_HOME 缺少 bin/java")
    proc = _run([str(java), "-version"])
    text = (proc.stderr or "") + (proc.stdout or "")
    if not re.search(r'version\s+"17(?:[.\"]|$)', text):
        raise DeliveryError("必须使用 Java 17")
    return home


def test_env(java_home):
    env = {}
    for key, value in os.environ.items():
        upper = key.upper()
        if upper in SCRUB_ENV_KEYS or upper.startswith(SCRUB_ENV_PREFIXES):
            continue
        env[key] = value
    env["JAVA_HOME"] = str(java_home)
    env["PATH"] = str(Path(java_home) / "bin") + os.pathsep + env.get("PATH", "")
    return env


def archive_backend(repo, commit, destination):
    proc = _run(
        ["git", "-C", str(repo), "archive", "--format=tar", commit, "backend"],
        text=False,
    )
    if proc.returncode != 0:
        raise DeliveryError("git archive 失败")
    with tarfile.open(fileobj=io.BytesIO(proc.stdout), mode="r:") as archive:
        try:
            archive.extractall(destination, filter="data")
        except TypeError:  # Python 3.11 及更早没有 filter 参数
            archive.extractall(destination)
    backend = Path(destination) / "backend"
    if not (backend / "pom.xml").is_file():
        raise DeliveryError("导出的 backend/pom.xml 不存在")
    return backend


def parse_surefire(backend):
    reports = sorted((backend / "target" / "surefire-reports").glob("TEST-*.xml"))
    if not reports:
        raise DeliveryError("本次 Surefire 报告缺失")
    tests = []
    seen = set()
    for report in reports:
        try:
            root = ET.parse(report).getroot()
        except (ET.ParseError, OSError) as exc:
            raise DeliveryError("Surefire XML 无法读取") from exc
        if root.tag != "testsuite":
            raise DeliveryError("Surefire XML 结构不合法")
        for case in root.findall("testcase"):
            classname = (case.get("classname") or "").strip()
            name = (case.get("name") or "").strip()
            if not classname or not name:
                raise DeliveryError("Surefire 用例缺少类名或方法名")
            test_id = f"{classname}#{name}"
            if test_id in seen:
                raise DeliveryError("Surefire 出现重复用例")
            seen.add(test_id)
            if case.find("failure") is not None:
                status = "FAILURE"
            elif case.find("error") is not None:
                status = "ERROR"
            elif case.find("skipped") is not None:
                status = "SKIPPED"
            else:
                status = "PASSED"
            tests.append({"class": classname, "name": name, "status": status})
    return sorted(tests, key=lambda item: (item["class"], item["name"]))


def validate_tests(tests):
    actual = {f"{item['class']}#{item['name']}" for item in tests}
    missing = sorted(EXPECTED_IDS - actual)
    extra = sorted(actual - EXPECTED_IDS)
    bad = sorted(
        f"{item['class']}#{item['name']}={item['status']}"
        for item in tests
        if item["status"] != "PASSED"
    )
    if missing:
        raise DeliveryError("缺少用例：" + ", ".join(missing))
    if extra:
        raise DeliveryError("出现清单外用例：" + ", ".join(extra))
    if bad:
        raise DeliveryError("未通过/跳过用例：" + ", ".join(bad))


def build_test_receipt(commit, tree, tests, attempt_id):
    return {
        "schema": SCHEMA_TEST,
        "attempt_id": attempt_id,
        "commit": commit,
        "tree": tree,
        "clean": True,
        "java_major": 17,
        "maven_exit": 0,
        "tests": tests,
    }


def _write_json(path, payload):
    target = Path(path).expanduser()
    target.parent.mkdir(parents=True, exist_ok=True)
    try:
        with target.open("x", encoding="utf-8") as stream:
            stream.write(
                json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
            )
    except FileExistsError as exc:
        raise DeliveryError("回执输出文件已存在") from exc


def command_test(args):
    attempt_id = _attempt_id(args.attempt_id, "attempt_id")
    repo = repo_root(args.repo)
    require_clean(repo, "运行前")
    commit = resolve_commit(repo, "HEAD")
    tree = resolve_tree(repo, commit)
    if args.out and Path(args.out).expanduser().exists():
        raise DeliveryError("回执输出文件已存在")
    java_home = resolve_java_home(args.java_home)
    temp_dir = tempfile.mkdtemp(prefix="night-delivery-")
    try:
        backend = archive_backend(repo, commit, temp_dir)
        proc = _run(
            [
                "mvn",
                "-o",
                "-Dtest=" + ",".join(TEST_CLASSES),
                "-DfailIfNoTests=true",
                "test",
            ],
            cwd=backend,
            env=test_env(java_home),
        )
        if proc.returncode != 0:
            raise DeliveryError(f"Maven 失败（exit {proc.returncode}），不生成回执")
        tests = parse_surefire(backend)
        validate_tests(tests)
        require_clean(repo, "运行后")
        if resolve_commit(repo, "HEAD") != commit or resolve_tree(repo, commit) != tree:
            raise DeliveryError("运行期间 HEAD 发生变化")
        receipt = build_test_receipt(commit, tree, tests, attempt_id)
        if args.out:
            _write_json(args.out, receipt)
        else:
            print(json.dumps(receipt, ensure_ascii=False, indent=2, sort_keys=True))
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


def _mapping(value, label):
    if not isinstance(value, dict):
        raise DeliveryError(f"{label} 必须是 JSON 对象")
    return value


def _string(obj, key, label):
    value = obj.get(key)
    if not isinstance(value, str) or not value:
        raise DeliveryError(f"{label}.{key} 必须是非空字符串")
    return value


def _sha(value, label, pattern=SHA_RE):
    if not isinstance(value, str) or not pattern.fullmatch(value):
        raise DeliveryError(f"{label} 不合法")
    return value


def _int_is(value, expected, label):
    if type(value) is not int or value != expected:
        raise DeliveryError(f"{label} 必须是整数 {expected}")


def _attempt_id(value, label):
    if not isinstance(value, str):
        raise DeliveryError(f"{label} 必须是规范 UUID")
    try:
        parsed = uuid.UUID(value)
    except (ValueError, AttributeError) as exc:
        raise DeliveryError(f"{label} 必须是规范 UUID") from exc
    if str(parsed) != value:
        raise DeliveryError(f"{label} 必须是规范 UUID")
    return value


def _identity(value, label):
    obj = _mapping(value, label)
    return _sha(_string(obj, "commit", label), f"{label}.commit"), _sha(
        _string(obj, "tree", label), f"{label}.tree"
    )


def _load_json(raw, label):
    def no_duplicates(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise DeliveryError(f"{label} 含重复键")
            result[key] = value
        return result

    try:
        return json.loads(raw.decode("utf-8"), object_pairs_hook=no_duplicates)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise DeliveryError(f"{label} 不是合法 JSON") from exc


def validate_test_receipt(receipt, expected_attempt_id):
    receipt = _mapping(receipt, "test_receipt")
    if receipt.get("schema") != SCHEMA_TEST:
        raise DeliveryError("测试回执 schema 不匹配")
    attempt_id = _attempt_id(
        _string(receipt, "attempt_id", "test_receipt"), "test_receipt.attempt_id"
    )
    if attempt_id != expected_attempt_id:
        raise DeliveryError("测试回执 attempt_id 与本次作业不一致")
    commit = _sha(_string(receipt, "commit", "test_receipt"), "test_receipt.commit")
    tree = _sha(_string(receipt, "tree", "test_receipt"), "test_receipt.tree")
    if receipt.get("clean") is not True:
        raise DeliveryError("测试回执未声明干净工作树")
    _int_is(receipt.get("java_major"), 17, "test_receipt.java_major")
    _int_is(receipt.get("maven_exit"), 0, "test_receipt.maven_exit")
    tests = receipt.get("tests")
    if not isinstance(tests, list):
        raise DeliveryError("测试回执缺少 tests")
    seen = set()
    for index, item in enumerate(tests):
        item = _mapping(item, f"test_receipt.tests[{index}]")
        classname = _string(item, "class", f"test_receipt.tests[{index}]")
        name = _string(item, "name", f"test_receipt.tests[{index}]")
        status = _string(item, "status", f"test_receipt.tests[{index}]")
        test_id = f"{classname}#{name}"
        if test_id in seen:
            raise DeliveryError("测试回执含重复用例")
        seen.add(test_id)
        if status != "PASSED":
            raise DeliveryError("测试回执含非 PASSED 用例")
    if seen != EXPECTED_IDS:
        raise DeliveryError("测试回执用例清单与合成权限套件不一致")
    return commit, tree


def _actual_identity(repo, identity, label):
    commit, tree = identity
    actual_commit = resolve_commit(repo, commit)
    if actual_commit != commit:
        raise DeliveryError(f"{label} commit 与实际 Git 不一致")
    if resolve_tree(repo, actual_commit) != tree:
        raise DeliveryError(f"{label} tree 与实际 Git 不一致")


def _artifact_sha256(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_release(repo, release, test_raw, artifact_digest, expected_attempt_id):
    release = _mapping(release, "release_receipt")
    if release.get("schema") != SCHEMA_RELEASE:
        raise DeliveryError("发布回执 schema 不匹配")
    release_attempt_id = _attempt_id(
        _string(release, "test_attempt_id", "release_receipt"),
        "release_receipt.test_attempt_id",
    )
    if release_attempt_id != expected_attempt_id:
        raise DeliveryError("发布回执 test_attempt_id 与本次作业不一致")
    baseline = _identity(release.get("baseline"), "baseline")
    candidate = _identity(release.get("candidate"), "candidate")
    merge = _identity(release.get("merge"), "merge")

    bound_hash = _sha(
        _string(release, "test_receipt_sha256", "release_receipt"),
        "release_receipt.test_receipt_sha256",
        SHA256_RE,
    )
    if bound_hash != hashlib.sha256(test_raw).hexdigest():
        raise DeliveryError("测试回执字节 SHA256 不匹配")
    test_commit, test_tree = validate_test_receipt(
        _load_json(test_raw, "test_receipt"), expected_attempt_id
    )
    if (test_commit, test_tree) != candidate:
        raise DeliveryError("测试回执未绑定候选 commit/tree")

    _actual_identity(repo, baseline, "baseline")
    _actual_identity(repo, candidate, "candidate")
    _actual_identity(repo, merge, "merge")
    if candidate[1] != merge[1]:
        raise DeliveryError("合并提交 tree 与候选不一致")
    if merge_parents(repo, merge[0]) != [baseline[0], candidate[0]]:
        raise DeliveryError("合并提交父节点必须为 baseline 第一父、candidate 第二父")

    reviews = _mapping(release.get("reviews"), "reviews")
    if set(reviews) != set(REVIEW_STAGES):
        raise DeliveryError("reviews 必须且只能包含三个阶段")
    for stage in REVIEW_STAGES:
        item = _mapping(reviews[stage], f"reviews.{stage}")
        if _string(item, "status", f"reviews.{stage}") != "PASS":
            raise DeliveryError(f"审查阶段 {stage} 未通过")
        if _identity(item, f"reviews.{stage}") != candidate:
            raise DeliveryError(f"审查阶段 {stage} 未绑定同一候选")

    deployment = _mapping(release.get("deployment"), "deployment")
    if _sha(_string(deployment, "commit", "deployment"), "deployment.commit") != merge[0]:
        raise DeliveryError("部署 commit 与合并提交不一致")
    artifact_sha = _sha(
        _string(deployment, "artifact_sha256", "deployment"),
        "deployment.artifact_sha256",
        SHA256_RE,
    )
    if deployment.get("application_verified") is not True:
        raise DeliveryError("应用发布未验证")
    if deployment.get("tool_verified") is not True:
        raise DeliveryError("工具发布未验证")
    if artifact_sha != artifact_digest:
        raise DeliveryError("部署产物 SHA256 不一致")
    return baseline, candidate, merge, deployment, bound_hash


def command_verify(args):
    attempt_id = _attempt_id(args.attempt_id, "attempt_id")
    repo = repo_root(args.repo)
    try:
        release_raw = Path(args.receipt).expanduser().read_bytes()
        test_raw = Path(args.test_receipt).expanduser().read_bytes()
    except OSError as exc:
        raise DeliveryError("回执文件无法读取") from exc
    try:
        artifact_digest = _artifact_sha256(args.artifact)
    except OSError as exc:
        raise DeliveryError("部署产物无法读取") from exc
    release = _load_json(release_raw, "release_receipt")
    baseline, candidate, merge, deployment, bound_hash = validate_release(
        repo, release, test_raw, artifact_digest, attempt_id
    )
    print(
        json.dumps(
            {
                "ok": True,
                "attempt_id": attempt_id,
                "baseline": {"commit": baseline[0], "tree": baseline[1]},
                "candidate": {"commit": candidate[0], "tree": candidate[1]},
                "test_receipt_sha256": bound_hash,
                "merge": {"commit": merge[0], "tree": merge[1]},
                "deployment": {
                    "commit": deployment["commit"],
                    "artifact_sha256": artifact_digest,
                    "application_verified": True,
                    "tool_verified": True,
                },
            },
            ensure_ascii=False,
            indent=2,
            sort_keys=True,
        )
    )


def build_parser():
    parser = argparse.ArgumentParser(description="夜间交付测试与发布回执校验")
    sub = parser.add_subparsers(dest="command", required=True)

    test = sub.add_parser("test", help="从 Git commit 导出 backend 后离线跑合成权限测试")
    test.add_argument("--repo", default=".", help="Git 工作树路径")
    test.add_argument("--java-home", help="Java 17 的 JAVA_HOME")
    test.add_argument("--attempt-id", required=True, help="本次作业新生成并保存的规范 UUID")
    test.add_argument("--out", help="测试回执输出文件；必须不存在")
    test.set_defaults(func=command_test)

    verify = sub.add_parser("verify", help="只读校验发布回执与产物")
    verify.add_argument("--repo", default=".", help="Git 工作树路径")
    verify.add_argument("--attempt-id", required=True, help="主控为本次作业保存的规范 UUID")
    verify.add_argument("--receipt", required=True, help="发布回执 JSON")
    verify.add_argument("--test-receipt", required=True, help="测试回执 JSON")
    verify.add_argument("--artifact", required=True, help="部署产物文件，用于重算 SHA256")
    verify.set_defaults(func=command_verify)
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    try:
        args.func(args)
        return 0
    except (DeliveryError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
