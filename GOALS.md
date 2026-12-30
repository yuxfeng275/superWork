# 合拍（superWork）可测量项目目标（GOALS）

> 基线实测日期：2026-12-30 · 基线提交：`bd2fb9c` · 生产环境：`241`（`superwork-bu-*`）
> 与 [PRINCIPLES.md](PRINCIPLES.md) 配套使用：每条目标都包含**今日实测基线**、**可自动判定的目标值**、**复现命令**与**防作弊护栏**，拒绝口号式指标。

---

## 总览表

| # | 所属范围 / 子系统 | 指标 | 当前实测基线（2026-12-30） | 目标值 | 核心防作弊护栏 |
|---|---|---|---|---|---|
| **G1** | 统一上下文空间与闭环（L0 / L4） | 7 日活跃项目事实覆盖率 / 制品 7 日评审闭环率 | 覆盖率 `45.5%`（10/22 项目）；`ai_file` `1` 份；制品采纳 `2.4%`（1/42，`41` 积压待审） | 覆盖率 `>= 75%`；有效文件 `>= 30` 份；新增制品 7 日评审闭环 `>= 70%`、采纳回写 `>= 30%` | 禁灌水心跳事实、禁自动放行审批、禁泄露私有文件 |
| **G2** | 工作事项与云端编码编排（L2 / L3） | 运行完成率 / 首仓真实闭环数 / 未知调用可见率 | 历史运行 `7/7`（近 7 天 `0` 次）；启用代码仓 `0`；真实编码闭环 `0` 单；未知漏报 `0` | 连续 5 个工作日运行完成率 `>= 90%`；`superWork` 跑通 `>= 5` 单真实 Draft PR 闭环；未知漏报严格 `= 0` | 禁跳 Gate 刷完成率、禁把超时伪装成功、禁自动合并主干 |
| **G3** | 前端核心工作面与构建（`frontend-pro`） | 首屏主包 gzip / 类型检查耗时 / 超大单页数 | `umi.js` `474.5 KB gzip`（`1,519.4 KB raw`）；`workbench` `20.4 KB`；`tsc` `4s`；超 1,500 行页 `8` 个 | `umi.js <= 420 KB gzip`；新工作面异步分包 `<= 35 KB gzip`；`tsc <= 10s` 且 0 错；新文件 `<= 800` 行、超大页只减不增 | 禁删财务核心列、禁引入外部 CDN 绕过打包、禁破坏 Umi 导出守卫 |
| **G4** | 全仓自动化回归与安全防线（全仓） | 自动化测试通过率 / 安全专项用例 / 线上安全探针 | 后端 `1,375/1,375`（179 文件，3 跳过）；前端 `54` 测试文件；`agent-loop` `1/1`；安全用例 `47` 条；线上探针 `4/4` | 合并与上线前通过率 `100%`（0 失败）；安全用例 `>= 47` 只增不减；线上 4 项安全探针 `100%` 命中 | 禁删/跳过失败用例、跳过数 `<= 3` 只减不增、禁弱化断言 |
| **G5** | 241 单机稳态与资源水位（基础设施） | 磁盘可用水位 / 容器健康率 / 常驻服务增量 | 可用盘 `87 GiB`（已用 `81%`）；可用内存 `16.0 GiB`；容器 `9/9 healthy`；健康接口 `2.3 ms`；`worktime-sync` 成功 | 可用盘长期 `>= 80 GiB`（永不触发 `30 GiB` 硬熔断）；容器 `9/9` 健康且响应 `<= 200 ms`；新增重型常驻容器 `= 0` | 禁删生产业务/持久化数据或最近 5 份发版备份凑空间 |

---

## G1 · 统一上下文空间覆盖与评审采纳闭环（产品主轴 · L0 / L4）

- **关注问题**：合拍统一上下文与制品评审底座已上线，但线上 42 份制品中有 41 份积压在 `IN_REVIEW`，`ai_file` 仅 1 份，说明团队日常工作事项与上下文回流尚未真正转起来。
- **当前实测基线（2026-12-30）**：
  - 近 7 天有 `project_fact` 沉淀的项目：`10 / 22`（`45.5%`，近 7 天新增 `55` 条事实；近 30 天 `13 / 22` = `59.1%`）；
  - 统一文件空间 `ai_file` 总数：`1` 份；
  - `ai_artifact` 分布：`PLAN IN_REVIEW = 24`、`FIX_NOTE IN_REVIEW = 17`、`PLAN APPLIED = 1`（总采纳率 `2.4%`）。
- **目标值（30 天里程碑）**：
  - 近 7 天活跃项目事实覆盖率 `>= 75%`；
  - 统一文件空间真实有效项目文件 `>= 30` 份；
  - 新增工作事项/制品的 7 日评审闭环率（`(APPROVED + REJECTED + APPLIED) / 新增`）`>= 70%`，采纳回写事实率（`APPLIED / 新增`）`>= 30%`。
- **自动测量命令**：
  ```bash
  ssh openclaw@192.168.1.241 'set -a && source ~/superwork-claude-sp/docker/.env && set +a && \
    docker exec superwork-bu-mysql mysql -u bu_admin -p"$MYSQL_PASSWORD" -t bu_management -e "
      SELECT COUNT(*) AS total_projects,
             (SELECT COUNT(DISTINCT project_id) FROM project_fact WHERE created_at >= NOW() - INTERVAL 7 DAY) AS projects_7d,
             (SELECT COUNT(*) FROM ai_file) AS total_files;
      SELECT status, COUNT(*) AS cnt FROM ai_artifact WHERE created_at >= NOW() - INTERVAL 7 DAY GROUP BY status;
    "'
  ```
- **护栏（严禁刷指标）**：
  1. 禁止往 `project_fact` 写入无信息量的定时心跳或测试占位记录充数；
  2. 禁止放松 `ai_artifact.evidence` 必填约束或超时自动放行审批；
  3. 共享上下文与制品中 `OWNER` / `PRIVATE_COMPANY` 私有文件或事实泄露数必须严格为 `0`。

---

## G2 · 工作事项与云端编码交付闭环可用率（编排与 L3 插槽 · L2 / L3）

- **关注问题**：P0 已上线两段式「先出方案 → 人工拍板 → LoopForge 沙箱编码提 Draft PR」引擎，但线上尚无真实绑定的代码仓与端到端闭环运行记录。
- **当前实测基线（2026-12-30）**：
  - 历史 `ai_run`：`5 SUCCEEDED` + `2 PARTIAL` = `7 / 7 (100%)`（均为 11 月演练记录，近 7 天 `0` 次常规运行）；
  - 启用中的 `project_git_repo`：`0` 个；真实 `CODE_TASK` 闭环：`0` 单；
  - `ai_invocation`：`24 SUCCEEDED`、`2 FAILED`、`0 UNKNOWN`（未知结果隐藏漏报 `0` 次）。
- **目标值**：
  - 连续 5 个工作日运行完成率（`SUCCEEDED + PARTIAL`）`>= 90%`（以 `agent-loop/ai-night-metrics.sh` 输出为唯一口径）；
  - 在首仓试点 `superWork` 上稳定跑通 `>= 5` 单完整工作事项闭环（澄清 → 方案 → 人工 Gate 通过 → `ai/*` 分支 + 单测报告 + 有效 `https://` Draft PR → 人工验收）；
  - 未知调用在运行面显式可见率 `100%`（隐藏漏报严格 `= 0`）。
- **自动测量命令**：
  ```bash
  ./agent-loop/ai-night-metrics.sh 7
  ssh openclaw@192.168.1.241 'set -a && source ~/superwork-claude-sp/docker/.env && set +a && \
    docker exec superwork-bu-mysql mysql -u bu_admin -p"$MYSQL_PASSWORD" -t bu_management -e "
      SELECT status, COUNT(*) AS cnt FROM ai_run WHERE kind = '\''CODE_TASK'\'' GROUP BY status;
      SELECT COUNT(*) AS valid_pr_artifacts FROM ai_artifact WHERE kind = '\''PATCH'\'' AND mr_url LIKE '\''https://%'\'';
    "'
  ```
- **护栏（严禁刷指标）**：
  1. 禁止默认跳过 `plan_gate` 或由后台代审来拉高完成率；
  2. 禁止将超时、断网或远端状态不明的执行强行记为 `SUCCEEDED`；
  3. 严禁自动合并主干分支，工作分支必须严格匹配 `^ai/` 且同一任务重跑不得产生重复 PR。

---

## G3 · 前端核心工作面首屏包体与工程健康度（`frontend-pro` 子系统）

- **关注问题**：前端主包仍有优化空间（`474.5 KB gzip`），且 8 个老页面超过 1,500 行（最高 3,674 行），新增「团队上下文空间 / 工作事项全生命周期」时需防止包体与单文件继续膨胀。
- **当前实测基线（2026-12-30）**：
  - 主包 `dist/umi.*.js`：`1,519.4 KB raw` / **`474.5 KB gzip`**；`dist/umi.*.css`：`3.8 KB gzip`；`dist/` 总计 `8.0 MB`；
  - 关键异步页：`workbench` `20.4 KB gzip`、`ai-runs` `5.9 KB gzip`、`projects` `16.4 KB gzip`；
  - 全量 `npx tsc --noEmit`：**`4s`**（0 错误）；
  - 超过 1,500 行的前端页面文件：**`8` 个**（`key-matters` 3,674 / `revenue` 2,264 / `requirements` 2,203 / `opportunities` 2,197 / `workbench` 2,128 / `project-profit` 1,741 / `meetings` 1,703 / `statistics/dashboard` 1,525）。
- **目标值**：
  - `dist/umi.*.js` 控制在 **`<= 420 KB gzip`**（不回涨且稳步下降）；
  - 新增或重构的核心工作面异步分包单包 **`<= 35 KB gzip`**，单个 `.tsx` 文件 **`<= 800` 行**；
  - `npx tsc --noEmit` 维持 **`<= 10s`** 且 `0` 错误；存量超 1,500 行文件只减不增（逐步收敛至 `<= 5` 个）。
- **自动测量命令**：
  ```bash
  cd frontend-pro && time npx tsc --noEmit && npm run build && python3 - <<'PY'
  import gzip, glob, os
  for pat in ["dist/umi.*.js", "dist/p__workbench__index.*.js", "dist/p__ai-runs__index.*.js"]:
      for p in sorted(glob.glob(pat)):
          raw = os.path.getsize(p)
          gz = len(gzip.compress(open(p, "rb").read(), compresslevel=6))
          print(f"{os.path.basename(p)}: raw={raw/1024:.1f}KB gzip={gz/1024:.1f}KB")
  PY
  find frontend-pro/src/pages -name '*.tsx' ! -name '*.test.tsx' -exec wc -l {} + | awk '$1 > 1500 && $2 != "total"'
  ```
- **护栏（严禁刷指标）**：
  1. 禁止以删除财务报表必要口径列、关闭严格类型检查或改走外部 CDN 依赖的方式“压包体”；
  2. 必须通过 `frontend-pro/src/app.test.tsx` Umi 运行时导出白名单守卫测试，且 241 真浏览器访问无控制台报错；
  3. 拆文件必须按真实组件/领域边界内聚拆分，禁止无意义碎片化。

---

## G4 · 全仓自动化回归与安全红线守卫（质量与安全子系统）

- **关注问题**：仓库跨 Java 后端、React 前端与夜间规则脚本，曾多次通过独立审查拦截权限绕过、并发竞态、XSS 和运行时白屏问题，需要把每一类教训固化为自动化门禁。
- **当前实测基线（2026-12-30）**：
  - 后端 Maven 全量单测（241 容器）：**`1,375 / 1,375` 通过**（179 个测试文件，0 失败，3 跳过）；
  - 前端 Vitest 测试文件：**`54` 个**；`agent-loop` 规则单测：**`1 / 1` 通过**；
  - 安全/权限/鉴权专项测试：**`47` 条**；
  - 241 线上 4 项安全探针：**`4 / 4` 通过**（`/actuator/health` 200、`/actuator/env` 401、`/v3/api-docs` 404、`/internal/wecom/aibot-credentials` 401）。
- **目标值**：
  - 每次合入 `master` 与发版 241 前，后端 / 前端 / 脚本测试通过率 **`100%`**（0 失败）；
  - 后端跳过数严格 **`<= 3`**（只减不增）；安全专项测试 **`>= 47`**（只增不减）；
  - 每次线上验收 4 项安全探针 **`100%`** 命中预期状态码；每修一类被审查退回或线上复现的缺陷，同次提交补至少 `1` 条自动化守卫测试。
- **自动测量命令**：
  ```bash
  # 后端全量单测（241 Maven 容器）
  mvn -B -o test
  # 前端全量单测 + 脚本单测
  (cd frontend-pro && npx vitest run) && node --test agent-loop/rules-night-batch.test.mjs
  # 241 线上安全探针
  ssh openclaw@192.168.1.241 'for p in "200 /actuator/health" "401 /actuator/env" "404 /v3/api-docs" "401 /internal/wecom/aibot-credentials"; do
    exp=${p%% *}; path=${p#* }; got=$(curl -s -o /dev/null -w "%{http_code}" "http://127.0.0.1:18081$path");
    echo "$path expect=$exp got=$got"; [ "$got" = "$exp" ];
  done'
  ```
- **护栏（严禁刷指标）**：
  1. 禁止通过 `@Disabled` / `.skip`、删除断言或写空壳 mock 让测试变绿；
  2. 测试总数不得无故下降（仅允许随已确认下线的无用代码同步删孤儿测试）；
  3. 审查结论必须对应最终准备交付的精确 commit，任何修复后须重跑并通过受影响测试。

---

## G5 · 241 单机生产稳态与资源安全水位（基础设施子系统）

- **关注问题**：241 单机承载合拍 9 个核心容器及同机 LoopForge 等服务，根分区已用 81%，引入云端编码沙箱后磁盘与内存是最容易引发线上故障的物理瓶颈。
- **当前实测基线（2026-12-30）**：
  - 根分区磁盘：**已用 `360 GiB` / 总 `466 GiB`（`81%`），可用 `87 GiB`**；
  - 内存：**已用 `5,851 MB` / 总 `23,889 MB`，可用 `16,380 MB`**；
  - 合拍核心容器健康状态：**`9 / 9 healthy`**，LoopForge `:8090/api/health` **`200 ok`**；
  - 本地入口响应：前端 `/` **`0.7 ms`**、后端 `/actuator/health` **`2.3 ms`**；定时主同步 `worktime-sync` 最近状态 **`success`**（2026-12-30 07:00）。
- **目标值**：
  - 241 根分区可用磁盘长期 **`>= 80 GiB`**（使用率 `<= 82%`），任何编码运行期间绝不触碰 `30 GiB` 熔断红线；
  - 合拍核心容器健康率 **`9 / 9 (100%)`**，`/actuator/health` 响应 `<= 200 ms`，每日 `worktime-sync` 自动同步成功率 `100%`；
  - 新增重型常驻容器数 **`= 0`**（未经 S1ow 明确批准扩容不增设新常驻服务）。
- **自动测量命令**：
  ```bash
  ssh openclaw@192.168.1.241 '
    df -BG / | tail -n 1
    free -m | awk "/Mem:/ {printf \"RAM avail=%dMB / %dMB\n\", \$7, \$2}"
    docker ps --filter "name=superwork-bu-" --format "{{.Names}}:{{.Status}}"
    curl -s -o /dev/null -w "health=%{http_code} %{time_total}s\n" http://127.0.0.1:18081/actuator/health
  '
  ```
- **护栏（严禁刷指标）**：
  1. 严禁删除生产业务数据、截断 MySQL/MinIO 持久化卷或清理最近 5 次发版回滚备份来凑可用空间；
  2. 任何发版前必须完成时间戳备份并在 `.omc/DEPLOY_PROTOCOL.md` 留痕；
  3. 禁止未经批准静默新建/轮换生产密钥或干扰同机 `bu-ai-backend` 等共用服务。
