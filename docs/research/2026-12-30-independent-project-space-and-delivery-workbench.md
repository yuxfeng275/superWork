# Research: 将「项目空间（团队统一上下文）」与「需求交付工作台（单需求完整生命周期详情页）」开发为两个独立功能

- **Date:** 2026-12-30
- **Verdict:** adapt
- **Ask from:** S1ow（要求用 `/empirical-research` 评估并推进「项目空间」与「需求交付工作台」两个独立功能的开发）

## Claim

将「项目空间（团队统一上下文）」与「需求交付工作台（单个工作事项的完整生命周期详情页）」拆成两个独立的一级工作面（脱离 `/projects` 520px 二级抽屉、脱离旧云效 `/requirements` 表、脱离 `/ai-runs` 运维日志表），能在不破坏 `G3`（`umi.js` 零增涨、新异步分包 `<= 35 KB gzip`、单 `.tsx <= 800` 行）、`G4`（全量测试与 241 安全探针 `100%`）和 `G5`（241 新增常驻容器 `= 0`、盘水位 `>= 80 GiB`）的前提下，直接推动 `G1`（7 日项目事实覆盖率 `45.5% -> >= 75%`、`ai_file` `1 -> >= 30`、7 日制品评审闭环率 `2.4% -> >= 70%`）与 `G2`（`superWork` 跑通 `>= 5` 单完整 Draft PR 闭环、未知调用漏报 `= 0`），并完全符合 `P1`–`P8`。

## Principles check

- **P1（产品主轴：工作事项全生命周期 + 统一上下文，不绑死云效需求表）**：**高度一致，但命名与底层实体必须纠偏**。虽然提法是“需求交付工作台”，但 241 真实数据证实旧 `requirement` 表仅 2 条停滞记录（最后更新 `2026-08-05`），团队真实在跑的是日常工作事项（如 `bu_key_matter` 121 条、近 30 天新增 17 条 + 周更 69 条）。因此独立工作台绝不能挂在旧 `requirement` 表上，而应采用独立的轻量交付单实体（`ai_delivery_item`），同时覆盖代码交付与非代码方案交付。
- **P2（外部工具边界：全员只进合拍，LoopForge 仅作无头执行插槽）**：**一致**。参考 LoopForge 的“单事项全生命周期详情页”体验，但团队全员只在合拍内完成澄清、审批与验收，LoopForge 仅在执行阶段无头接入。
- **P3（自动化边界：宁可停下等人拍板，绝不自动合码或越界）**：**一致，但暴露出 1 处现网权限割裂需同步修补**。当前 `CodeTaskRunService.java:272` 将 `plan_gate` 指派给创建者本人（允许自审），而终验收 `AiArtifactService.java:166-168` 严禁自审，且 `plan_gate` 通过后 `PLAN` 制品永久停留在 `IN_REVIEW`。新工作台需统一闸门拍板与制品采纳的状态联动（同时继续锁死 `ai/*` 分支与 Draft PR，禁止自动合码与超时放行）。
- **P4（证据与未知态哲学：无证据不派活、未知态诚实暴露、隐私宁漏不泄）**：**发现 3 处缺口需补齐**。① `ProjectGitRepoController.list` 仅校验 `project:view`，尚未对齐 `ProjectFactAccessGuard.canRead`；② 缺少面向用户的「AI 可见上下文预览」接口，团队看不到 `ProjectContextPackager` 实际送进模型的共享事实与被拦截的 `OWNER`/`PRIVATE_COMPANY` 项；③ 现有 `CodeTaskRunService` 强要求建单瞬间具备 `repoId` 和已有事实，阻断了“先建草稿 → 补充事实与对话澄清 → 再生成带证据方案”的自然流程。
- **P5（界面与视觉分工：核心工作面坚持 Apple 极简，财务保留高密度）**：**强适用**。两个新独立功能都属于高频日常核心工作面，必须严格按 Apple 极简规范设计（大留白、清晰阶段时间线、单一行动点、消灭彩色标签墙与冗余空盒）。
- **P6（基础设施演进：单机克制与零新增重型组件）**：**完全通过**。经代码盘点，独立「项目空间」需要 `0` 张新表；独立「需求交付工作台」仅需 `1` 张轻量主表（`ai_delivery_item`）+ `ai_run`/`ai_artifact` 可选外键，零新增容器、零新增中间件、零新增前后端重型依赖。
- **P7（存量模块治理：低活跃业务模块暂不动）**：**严守**。不改动、不删除旧 `requirement`、`task`、`bu_key_matter` 表与存量页面，新能力作为独立功能增量上线。
- **P8（新流程交付顺序：先出可点交互原型对齐体验，再做重型工程加固）**：**构成直接前置门禁！** 不能跳过原型直接进入全栈编码；必须先以最低成本产出可交互的 Apple 极简双页原型，经 S1ow 确认后再分两阶段工程落地。

## Goals check

- **G1（统一上下文空间覆盖与评审采纳闭环）**：
  - 当前基线（2026-12-30 241 实测）：7 日事实覆盖率 `45.5%`（10/22 项目）；`project_fact` 共 `465` 条，其中自动同步 `EMAIL(314) + KEY_MATTER(79) + WORKITEM(66)` 占 `98.7%`，人工投递仅 `6` 条且全集中在 1 个项目；`ai_file` 仅 `1` 份；`ai_artifact` 共 `42` 份，**`41` 份积压在 `IN_REVIEW`，采纳率仅 `2.4%`**。
  - 目标：7 日覆盖率 `>= 75%`、`ai_file >= 30` 份、新增制品 7 日评审闭环 `>= 70%`、采纳回写 `>= 30%`。
- **G2（工作事项与云端编码交付闭环可用率）**：
  - 当前基线（2026-12-30 241 实测）：`ai_run` 仅 `7` 条（近 30 天 `0` 次），`ai_gate = 0`，`project_git_repo = 0`，真实 `CODE_TASK = 0`，未知调用漏报 `0`。
  - 目标：连续 5 个工作日运行完成率 `>= 90%`、`superWork` 跑通 `>= 5` 单完整 Draft PR 闭环、未知调用显式可见率 `100%`。
- **Guardrails at risk**：
  - **G3（包体与单文件膨胀风险）**：实证核查发现 `frontend-pro/src/services/superwork/api.ts` 被 `src/app.tsx:62` 静态导入，若将新接口写入 `api.ts` 会直接撑大 `umi.js` 主包（当前 `474.5 KB gzip`，目标 `<= 420 KB`）；且旧 `ProjectIntakeSection.tsx` 已达 `1,123` 行（超出 `<= 800` 行红线），严禁整块复用。
  - **G4（权限与回归门禁）**：新入口暴露跨项目事实/文件/代码仓/闸门，必须新增对应的成员读写越权测试、私有文件脱敏测试与 Umi 运行时导出守卫校验。
  - **G5（241 资源水位）**：根分区 `81%`（可用 `87 GiB`），必须保证零新增常驻容器，编码并发继续锁 `1` 与 `30 GiB` 磁盘熔断。

## Cheapest falsifying check

采用 **Rung 1（全仓代码架构核查）+ Rung 2（241 生产库真实使用数据实测）** 作为第一阶段最低成本检查，并以 **Rung 3（独立可交互 Apple 极简双页原型，零代码库污染）** 作为工程开发前的最终证伪闸门：

- **复现方法**：
  - 基准提交：`4459433`（`master`），测量日期：`2026-12-30`；
  - 241 生产库只读统计：`ssh openclaw@192.168.1.241` 查询 `bu_management` 中 `project`、`project_fact`、`ai_file`、`ai_artifact`、`ai_run`、`ai_gate`、`ai_agent_session`、`ai_task`、`bu_key_matter`、`requirement`、`task`、`project_git_repo` 及 `sys_menu`；
  - 代码架构审计：只读核对 `ProjectFactIntakeController`、`AiFileController`、`ProjectGitRepoController`、`ProjectContextPackager`、`CodeTaskRunService`、`AiGateService`、`AiArtifactService`、`AiAgentController` 及 `frontend-pro` 路由/菜单/入口组件。
- **预先设定的裁决阈值**：
  - **Reject**：若现有页面 `<= 2` 次点击已覆盖完整上下文与 6 阶段生命周期、且低采纳与入口/断链无关，或独立开发必须引入重型中间件/新容器违背 `P6`/`G5`；
  - **Adopt（原样直接开发）**：若后端 6 阶段数据链已打通、零模型断点，且无需原型对齐即可直接编码；
  - **Adapt**：若实证支持做成两个独立功能，但暴露出明确的数据模型断点、权限缺陷、包体陷阱或必须先过 `P8` 原型门禁。

## Evidence

### 1. 观测事实（241 线上真数据，2026-12-30）

| 数据表 | 总量 | 近 30 天新增 | 最后更新 | 关键分布 |
|---|---:|---:|---|---|
| `project` | 22 | 0 | 2026-08-28 | 仅 10 个项目近 7 天有事实沉淀 |
| `project_fact` | 465 | 325 | 2026-12-28 | `EMAIL(314)`、`KEY_MATTER(79)`、`WORKITEM(66)` 占 98.7%；人工投递 `FILE_UPLOAD(2)+NOTE(2)+CHAT_EXPORT(1)+ARTIFACT(1)=6` |
| `ai_file` | 1 | 0 | 2026-11-21 | 全库仅 1 份文件（位于项目 1） |
| `ai_artifact` | 42 | 0 | 2026-11-26 | `IN_REVIEW=41`（`PLAN 24 + FIX_NOTE 17`），`APPLIED=1`（2.4%）；`has_run_id=0`（42/42） |
| `ai_run` | 7 | 0 | 2026-11-26 | 全部为 11 月 `NIGHT_BATCH` 演练；`CODE_TASK=0` |
| `ai_gate` | 0 | 0 | — | 线上尚无任何闸门审批记录 |
| `ai_agent_session` | 114 | 1 | 2026-12-18 | 无 `project_id` / `run_id` 字段 |
| `bu_key_matter` | 121 | 17 | 2026-12-25 | 42 推进中 / 58 已完成；`weekly_update` 共 275 条（近 30 天 69 条） |
| `requirement` | 2 | 0 | 2026-08-05 | 实际已停滞，团队未在此推进日常工作 |
| `project_git_repo` | 0 | 0 | — | 尚未绑定任何仓库 |

### 2. 观测事实（现有代码架构断点）

1. **项目上下文被埋在 3 个页面、5–6 次点击之外，且存在功能缺陷**：
   - `/projects` 位于 `系统 -> 基础 -> 项目管理` 下的 `520px` 抽屉（`projects/index.tsx:693-872`）；
   - `ProjectIntakeSection.tsx:50-55` 硬编码仅展示 `FILE_UPLOAD/NOTE/CHAT_EXPORT/ARTIFACT`，占总事实 98.7% 的 `EMAIL/KEY_MATTER/WORKITEM/MEETING` 在项目详情抽屉中**完全不可见**；
   - `projects/index.tsx:833` 按 `ROLE_CODES` 传 `canUpload={canManage}`，**错误屏蔽了普通 `project_member` 的文件上传权限**（尽管后端 `AiFileService.java:83` 允许任何 `canWrite` 成员上传）；
   - `/ai-runs` 工具栏无项目筛选且制品只读；`/workbench` 仅看他人待审 `my-reviews`，无项目维度视图。
2. **「单需求全生命周期」数据链在 5 处断裂**：
   - **建单断链**：无顶层交付单实体；`CodeTaskRunService.java:168,183,220-250` 强绑 `repoId != null`、强要求已有事实，且在 HTTP 请求内同步阻塞最多 60s 调大模型，不支持非代码交付与先草稿后补充；
   - **澄清断链**：`ai_agent_session`（`V46`）无 `project_id`/事项关联，`AiAgentController` 不注入 `ProjectContextPackager`；
   - **重试谱系断链**：拒绝 `plan_gate` 会永久 `CANCELLED` 整次 `ai_run`，重做只能靠随机 `sop_code` 后缀（`CodeTaskRunService.java:834-839`）绕过唯一索引，丢失同一事项的多轮迭代历史；
   - **审批/制品双轨割裂**：`plan_gate` 与 `ai_artifact` 状态不联动，且 `plan_gate` 允许本人审批而 `AiArtifactService.decide()` 禁止自审；
   - **验收回写断链**：`code_exec` 生成 `PATCH` 后立即把 `ai_run` 标为 `SUCCEEDED`，终验收与 `project_fact` 回写散落在 `/workbench`，无法在同一详情页闭环。
3. **护栏观测（`G3` / `G4` / `G5`）**：
   - `src/services/superwork/api.ts` 被 `src/app.tsx:62` 静态引用，新增接口若放此处将直接增大 `umi.js`；
   - Umi 4 对独立路由自动代码分包（参照 `/ai-runs` 仅 `5.9 KB gzip`、`/projects` 仅 `16.4 KB gzip`），两个独立页面可稳控在 `<= 35 KB gzip` 内。

### 3. 观测与推论分离
- **观测**：98.7% 的已有项目事实在项目抽屉里看不见、普通成员上传入口被前端角色判断误藏、41/42 制品积压待审、单事项 6 阶段存在 5 处数据与状态机断点。
- **推论**：做成两个独立功能方向完全成立，但**若直接照旧后端套壳写页面，仍会卡死在 5 处断链与 `G3` 包体陷阱上**；必须按改良架构（先原型后两阶段落地 + 1 张轻量 `ai_delivery_item` 主表）实施。

## Verdict and next step

**Verdict: `adapt`**

实证结果**强力支持**将「项目空间（团队统一上下文）」与「需求交付工作台（单工作事项完整生命周期详情页）」建设为两个独立一级功能，但基于 241 真实数据与代码断链证据，必须做 4 项关键调整后再编码：

1. **先过 Rung 3 交互原型门禁（`P8`）**：立刻交付可点击的 Apple 极简双页交互原型（零代码库改动），覆盖「项目空间」与「交付工作台（列表 + 6 阶段全生命周期详情页）」，经 S1ow 确认对味后再进入工程开发。
2. **两阶段独立落地（`P1`、`P6`、`P7`）**：
   - **阶段 1 · 独立「项目空间」(`/project-space`)**：`0` 张新表，补齐成员真实权限标志（修掉普通成员上传被隐藏的 Bug）、全类型事实检索分页、AI 可见上下文脱敏预览、`ProjectGitRepoController` 读守卫对齐，以及独立前端 `projectSpaceApi.ts`，率先拉动 `G1`；
   - **阶段 2 · 独立「需求交付工作台」(`/delivery` & `/delivery/:id`)**：新增 `1` 张轻量 `ai_delivery_item` 表（不碰旧 `requirement` / `bu_key_matter` 表），串联建单草稿 → 上下文绑定 → `ai_agent_session` 对话澄清 → 方案生成 → Gate 审批与多轮重做谱系 → 执行（代码走 LoopForge `ai/*` + Draft PR，非代码出结构化文档）→ 终验收并自动回写 `project_fact`，同时理顺审批与采纳权限联动，拉动 `G1` 采纳闭环与 `G2` 真实编码闭环。
3. **前端包体与模块化硬约束（`G3`）**：独立 `projectSpaceApi.ts` / `deliveryApi.ts`（严禁往 `api.ts` 追加），不整块复用 1,123 行 `ProjectIntakeSection.tsx`，每个 `.tsx <= 800` 行，异步分包 `<= 35 KB gzip`。
4. **文档规范建议（不单方面改写已有原则/目标文件）**：`elemental.py check` 期望 `PRINCIPLES.md` 使用 `## P1 —` 与 `**Rule:**/**Because:**/**Example:**`、`GOALS.md` 使用 `### G1 —` 与 `**Metric:**/**Baseline:**/**Target:**/**Guardrail:**/**Method:**`。如需自动校验器返回 `OK`，经 S1ow 同意后可在不改变任何实质内容的前提下补齐标题与字段格式。
