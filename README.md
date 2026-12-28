# 合拍（superWork）

团队协作、业务管理与 AI 夜间接续平台。团队白天在合拍推进项目、需求、任务、会议、邮件、文件与事实沉淀，夜间由 AI 持续接续可执行工作，次日团队审核成果、决策并继续推进。

## 目录结构

```
superWork/
├── backend/         # Spring Boot 3.2 + Java 17 + MyBatis Plus + MySQL 8.0 + MinIO + Flyway（默认端口 8081）
├── frontend-pro/    # React 19 + TypeScript + Ant Design 6 + ProComponents + UmiJS Max 4 + Vitest
├── ai-sidecar/      # Node 22+ TypeScript AI 助手与企微智能机器人侧车服务（端口 8787）
├── asr-worker/      # Python FunASR 会议语音转写服务（端口 8790）
├── agent-loop/      # 夜间自主循环触发与执行脚本、规则配置
├── macapp/          # macOS 菜单栏投递客户端（HepaiDelivery）
├── bin/             # 命令行工具（如 huji-put 项目事实投递 CLI）
├── shared/          # 跨模块共享规则与配置（如隐私策略规则）
├── tools/           # 评测、离线构建与辅助工具脚本
├── docker/          # 本地与 241 生产 Docker Compose 编排与中间件配置
└── docs/            # 架构设计、AI 能力、夜间接管与部署运维文档
```

## 核心能力

- **业务与项目协作**：业务线、项目、需求全生命周期、任务、工时、事项、利润与结算、审批工作台
- **沟通与资料沉淀**：会议纪要与语音转写（FunASR）、企业邮箱集成、文件与项目事实投递
- **AI 助手与夜间接续**：多模型配置与路由、企微智能机器人、Jev 决策与权限门禁、夜间自主循环与次日晨报审核
- **外部连接器**：云效、致远 OA、工时系统与企业微信同步

## 本地开发

### 环境要求

- JDK 17+ / Maven 3.8+
- Node.js 22+ / npm
- MySQL 8.0+ / MinIO（或通过 `docker/docker-compose.yml` 启动）
- Python 3.10+（如需本地运行 `asr-worker`）

### 常用启动命令

```bash
# 1. 启动本地基础服务（MySQL / MinIO / AI Sidecar / ASR Worker）
cd docker && docker compose up -d mysql minio

# 2. 启动后端（默认端口 8081，API 文档见 /doc.html）
cd backend && mvn spring-boot:run

# 3. 启动前端（开发模式）
cd frontend-pro && npm install && npm run dev

# 4. 前端检查与测试
cd frontend-pro && npx tsc --noEmit && npx vitest run && npm run build
```

## 核心文档

- [部署与运维文档](docs/deployment.md) — 241 生产与本地 Docker 拓扑、发布步骤与故障排查
- [AI 夜间接管设计](docs/ai-night-cycle/README.md) — 架构、夜间闭环流程、功能契约与验收清单
- [AI 能力说明](docs/ai-capabilities.md) — AI 助手、模型管理、用量统计、Jev 门禁与企微机器人现状
- [Docker 编排说明](docker/README.md) — 本地开发、241 生产与预览栈服务说明
- [历史归档文档](docs/archive/) — 早期阶段方案与历史计划记录
