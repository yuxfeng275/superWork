# night-delivery

两个本地命令：生成夜间合成权限测试回执，以及只读校验发布回执。

- 只用 Python 标准库和现有 Maven/Java 17；无新增依赖。
- 不访问网络，不连接外部数据库，不提交、推送、合并或发布。
- 不调用 `agent-loop/smoke.sh` 或任何线上写入脚本。

## 文件

- `night_delivery.py`：CLI。
- `test_night_delivery.py`：临时 Git 仓库 + 假 Maven 的契约测试。
- `README.md`：本说明。

## 一次作业流程

每次测试作业（包括变更后重跑）由主控先新生成并保存一个规范 UUID：

```bash
ATTEMPT_ID=$(python3 -c 'import uuid; print(uuid.uuid4())')
```

该 ID 只用于本次作业，`verify` 只接受主控本次保存的同一 ID。变更或重跑必须重新生成新 ID，旧成功回执不能用于新作业。

## test

```bash
python3 tools/night-delivery/night_delivery.py test \
  --repo . \
  --java-home "$(/usr/libexec/java_home -v 17)" \
  --attempt-id "$ATTEMPT_ID" \
  --out /tmp/night-delivery-test.json
```

流程：

1. 要求 `--repo` 是干净 Git 工作树；运行前后校验 HEAD/tree 不变。
2. 用 `git archive <HEAD> backend` 把精确 commit 的 backend 导出到全新临时目录。
3. 在该临时目录离线执行现有命令：
   `mvn -o -Dtest=<三组> -DfailIfNoTests=true test`
4. 只读取临时目录新生成的 Surefire 报告；不读取真实工作树的 `target` 或旧报告。
5. 临时目录在读取后立即释放，不提供 raw 报告出口。
6. 去除可能覆盖 Spring 数据源/配置的环境变量：
   `SPRING_DATASOURCE_*`、`SPRING_PROFILES_*`、`SPRING_CONFIG_*`、`SPRING_APPLICATION_JSON`。
7. 测试回执只在 Maven 零退出、20 个指定用例全部 `PASSED` 时写出，并带上本次 `attempt_id`；任何失败都不写回执。
8. `--out` 使用独占创建；已存在或运行期间被其他进程先写均拒绝，不改原文件。

测试回执 schema：`night-delivery-test/v1`。

```json
{
  "schema": "night-delivery-test/v1",
  "attempt_id": "11111111-1111-4111-8111-111111111111",
  "commit": "2222222222222222222222222222222222222222",
  "tree": "3333333333333333333333333333333333333333",
  "clean": true,
  "java_major": 17,
  "maven_exit": 0,
  "tests": [
    {
      "class": "com.bu.management.service.AiRunAccessServiceTest",
      "name": "ordinaryMemberUsesScopedQuery",
      "status": "PASSED"
    }
  ]
}
```

示例仅说明字段；实际 `tests` 必须完整包含当前清单的 20 个用例。清单在 `night_delivery.py` 的 `EXPECTED_TESTS`，测试增删后需同步更新。

## verify

```bash
python3 tools/night-delivery/night_delivery.py verify \
  --repo . \
  --attempt-id "$ATTEMPT_ID" \
  --receipt /tmp/release-receipt.json \
  --test-receipt /tmp/night-delivery-test.json \
  --artifact /path/to/released-artifact
```

发布回执 schema：`night-delivery-release/v1`。`reviews` 只有一种结构、三个阶段，状态只接受 `PASS`。

```json
{
  "schema": "night-delivery-release/v1",
  "test_attempt_id": "11111111-1111-4111-8111-111111111111",
  "baseline": {
    "commit": "1111111111111111111111111111111111111111",
    "tree": "2222222222222222222222222222222222222222"
  },
  "candidate": {
    "commit": "3333333333333333333333333333333333333333",
    "tree": "4444444444444444444444444444444444444444"
  },
  "test_receipt_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "reviews": {
    "initial_review": {
      "status": "PASS",
      "commit": "3333333333333333333333333333333333333333",
      "tree": "4444444444444444444444444444444444444444"
    },
    "final_review": {
      "status": "PASS",
      "commit": "3333333333333333333333333333333333333333",
      "tree": "4444444444444444444444444444444444444444"
    },
    "main_acceptance": {
      "status": "PASS",
      "commit": "3333333333333333333333333333333333333333",
      "tree": "4444444444444444444444444444444444444444"
    }
  },
  "merge": {
    "commit": "5555555555555555555555555555555555555555",
    "tree": "4444444444444444444444444444444444444444"
  },
  "deployment": {
    "commit": "5555555555555555555555555555555555555555",
    "artifact_sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "application_verified": true,
    "tool_verified": true
  }
}
```

校验项：

- 外部 `--attempt-id`、发布回执 `test_attempt_id`、测试回执 `attempt_id` 三者必须完全一致，且都是规范 UUID。
- baseline/candidate/merge/deployment commit 必须存在于实际 Git，commit/tree 一致。
- 测试回执绑定同一候选 commit/tree。
- 测试回执字节 SHA256 匹配；`maven_exit` 必须是整数 `0`、`java_major` 必须是整数 `17`；20 个指定用例完整且全部 `PASSED`。
- `reviews` 必须且只能是 `initial_review`、`final_review`、`main_acceptance`，均 `PASS` 且绑定同一候选。
- 合并提交第一父必须等于 baseline、第二父必须等于 candidate，且 tree 与候选相同。
- 部署 commit 等于合并提交；`--artifact` 必填，实际重算字节 SHA256 并与回执一致。
- 应用/工具验证状态必须为 `true`。
- `verify` 只读，不创建审查 PASS、不写 Git、不触发提交/推送/发布。

## 边界

- 不提供签名、新服务或审批流；SHA256 只绑定主控实际读到的测试 JSON 字节和本地产物字节。
- 独立审查真实性仍由主控用真实审查回执核对；本工具只校验 canonical 结构、状态、候选绑定和 Git 关系。
- 本地示例中的 commit/tree/SHA 都是虚拟值，不代表任何已上线版本。

## 自测

```bash
python3 tools/night-delivery/test_night_delivery.py
```

自测使用临时仓库和假 Maven；真实合成权限套件用上面的 `test` 命令单独运行。
