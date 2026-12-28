# 部署文档 — 电商BU内部管理系统

> 更新时间：2026-09-17

---

## 目录

1. [环境要求](#环境要求)
2. [服务架构](#服务架构)
3. [快速部署](#快速部署)
4. [241 生产部署（superwork-bu）](#241-生产部署superwork-bu)
5. [访问地址](#访问地址)
6. [服务配置说明](#服务配置说明)
7. [会议转写 worker（asr-worker）](#会议转写-worker-asr-worker)
8. [常用运维命令](#常用运维命令)
9. [故障排查](#故障排查)
10. [测试账号](#测试账号)

---

## 环境要求

| 依赖 | 最低版本 | 备注 |
|------|---------|------|
| Docker | 24.x+ | `docker --version` |
| Docker Compose | v2.x+ | `docker compose version` |
| 可用内存 | 4GB+ | MySQL + JVM 开销较大 |
| 可用磁盘 | 10GB+ | 含 Docker 镜像 |

---

## 服务架构

241 生产（`docker/docker-compose.241.yml`）由 Nginx 统一入口托管 frontend-pro 前端，并反代后端：

```
浏览器
  │
  ▼
Nginx
  ├── :18080 /          → frontend-pro :80   （Ant Design Pro）
  ├── :18080 /api/      → backend :8081
  └── :18081            → backend :8081      （直连）

Backend :8081
  ├── MySQL  :3306
  ├── Redis  :6379
  ├── MinIO  :9000
  └── asr-worker :8790   ← 会议转写（docker compose 服务）
```

本地开发仍可用 `docker/docker-compose.yml`（Nginx :8000 / 前端 :8080 / 后端 :8081；frontend 服务即 frontend-pro，旧 Vue 已于 2026-09-25 下线）。

### 241 容器列表

| 容器名 | 镜像 | 端口映射 | 说明 |
|--------|------|---------|------|
| superwork-bu-nginx | nginx:alpine | 18080:80 | 统一入口：前端 :18080 |
| superwork-bu-backend | 本地构建 | 18081:8081 | Spring Boot API |
| superwork-bu-frontend-pro | 本地构建 | 内部 80 | Ant Design Pro 前端 |
| superwork-bu-mysql | mysql:8.0 | 127.0.0.1:13306:3306 | 数据库 |
| superwork-bu-redis | redis:7-alpine | 内部 6379 | 缓存 |
| superwork-bu-minio | minio/minio | 127.0.0.1:19000-19001 | 对象存储 |
| superwork-bu-asr-worker | 本地构建 | 不发布（bu-network 内网 :8790） | 会议转写 worker |

---

## 快速部署

### 第一次部署

```bash
# 1. 进入 docker 目录
cd docker

# 2. 构建并启动所有服务（首次构建约 5-10 分钟）
docker compose up -d --build

# 3. 查看启动日志
docker compose logs -f
```

### 更新部署（241）

先合入 `master`，再从 master 构建产物。frontend-pro 只发 dist，不要带上后端。

```bash
cd docker

# 仅更新前端（常用）
docker compose -f docker-compose.241.yml up -d --build frontend-pro
docker restart superwork-bu-nginx   # 必须：upstream IP 在 nginx 启动时解析一次

# 仅更新后端
docker compose -f docker-compose.241.yml up -d --build backend
```

### 停止服务

```bash
cd docker

# 停止所有容器（保留数据）
docker compose stop

# 停止并删除容器（保留数据卷）
docker compose down

# 完全清除（含数据，慎用！）
docker compose down -v
```

---

## 241 生产部署（superwork-bu）

生产环境为 `192.168.1.241`（部署目录 `/home/openclaw/superwork-claude-sp/`，非 git 检出——源码经 git archive + rsync 覆盖同步，镜像在 241 上用 compose 构建，jar 由 maven 容器预打包），使用 `docker/docker-compose.241.yml`：compose 项目名 `superwork-bu`，容器名统一 `superwork-bu-*`，与上文本地 dev 拓扑（`bu-management-*`）相互独立。

### 服务与端口

| 服务名 | 容器名 | 宿主端口 | 说明 |
|--------|--------|---------|------|
| nginx | superwork-bu-nginx | 18080（前端入口） | 统一入口，`/api/` 反代 backend |
| backend | superwork-bu-backend | 18081 | Spring Boot API，会议音频落 `/data/meetings` |
| frontend-pro | superwork-bu-frontend-pro | 经 nginx 18080 | Ant Design Pro 前端（会议模块 `/meetings`）；旧 Vue 前端 2026-09-25 已下线 |
| ai-sidecar | superwork-bu-ai-sidecar | 8787 | AI 助手旁路服务 |
| asr-worker | superwork-bu-asr-worker | 不发布（仅 bu-network 内网） | 会议录音转写，见下节 |
| mysql | superwork-bu-mysql | 127.0.0.1:13306 | 数据库 |
| redis | superwork-bu-redis | 不发布 | 缓存 |
| minio | superwork-bu-minio | 127.0.0.1:19000 / 19001 | 对象存储 |

### 更新部署

> 实际机制（2026-09-26 校正）：241 部署目录**不是 git 检出**（无 .git），241 宿主无 Node 依赖环境（frontend-pro 无 node_modules）、无 JDK/Maven 命令。代码与产物从构建机推送：
>
> ```bash
> # 0. 构建机：提交并推送 master 后
> git archive master -o /tmp/master.tar && scp /tmp/master.tar 241:/tmp/
> # 1. 241：解包到临时目录后 rsync 覆盖（保护运行时/数据目录）
> ssh 241 'rm -rf ~/superwork-claude-sp-new && mkdir ~/superwork-claude-sp-new && \
>   tar -xf /tmp/master.tar -C ~/superwork-claude-sp-new && \
>   rsync -a --delete \
>     --exclude="/.deploy/" --exclude="/DEPLOYED_COMMIT" \
>     --exclude="/.agents/" --exclude="/.claude/" --exclude="/.codex/" --exclude="/.omc/" --exclude="/.omx/" \
>     --exclude="/.playwright-cli/" --exclude="/.playwright-mcp/" --exclude="/.trellis/" \
>     --exclude="/docker/" --exclude="/frontend-pro/dist/" --exclude="/frontend-pro/node_modules/" \
>     --exclude="/backend/target/" --exclude=".DS_Store" \
>     ~/superwork-claude-sp-new/ ~/superwork-claude-sp/'
> # 2. 后端 jar：在 241 用 maven 容器打包（Dockerfile.runtime 直接 COPY target/*.jar，镜像不编译源码；
> #    跳过此步则 docker build 全部命中缓存、部署的是旧 jar）
> ssh 241 'docker run --rm -v ~/superwork-claude-sp/backend:/app \
>   -v ~/.m2/repository:/root/.m2/repository -w /app \
>   maven:3.9-eclipse-temurin-17 mvn -q package -DskipTests'
> # 3. 前端 dist：在构建机打包后推送（241 无 node_modules）
> cd frontend-pro && npm run build && rsync -az --delete dist/ 241:/home/openclaw/superwork-claude-sp/frontend-pro/dist/
> # 4. 重建并启动变更的服务
> ssh 241 'cd /home/openclaw/superwork-claude-sp/docker && \
>   docker compose -f docker-compose.241.yml up -d --build backend frontend-pro && \
>   docker restart superwork-bu-nginx && \
>   docker compose -f docker-compose.241.yml ps'
> ```
>
> Flyway 在后端启动时自动应用新迁移（含菜单/权限 SQL）。
>
> 注意：上面的 rsync 带 `--exclude="/docker/"`，**`/docker/` 目录不同步**——241 上的 `docker-compose.241.yml` 需手动保持同步（改了 compose 就必须单独 scp 过去）。跑 compose 时必须带 `PROJECT_CONTEXT_TOKEN`（值存在 241 的 `/opt/huji-agent/token`），否则 `/internal/project-context/**` 裸奔。

### 数据目录（241 宿主）

```
/home/openclaw/superwork-claude-sp/docker/
├── data/meetings/        ← 会议音频文件（backend 卷 ./data/meetings:/data/meetings）
├── data/project-facts/   ← 投递入口的文件存储（后端容器内 /data/project-facts，属主 spring），新增目录需 mkdir -p 后再 up
└── asr-models/           ← 转写模型缓存（asr-worker 卷 ./asr-models:/models）
```

### 首次启用会议模块

1. 创建录音目录与模型缓存目录并分别授权给容器非 root 用户（`backend` 为 uid 999 `spring`，`asr-worker` 为 uid/gid 10001 `appuser`；宿主目录若为 root 属主，上传录音或写入模型缓存会报权限错误）：

   ```bash
   ssh 241 'mkdir -p /home/openclaw/superwork-claude-sp/docker/data/meetings /home/openclaw/superwork-claude-sp/docker/asr-models && \
     docker run --rm -v /home/openclaw/superwork-claude-sp/docker/data/meetings:/d \
     nginx:alpine chown -R 999:999 /d && \
     docker run --rm -v /home/openclaw/superwork-claude-sp/docker/asr-models:/m \
     nginx:alpine chown -R 10001:10001 /m'
   ```

2. 在 `docker/` 下（或部署环境变量）设置必填的 `MEETING_ASR_TOKEN`（以及 `REDIS_PASSWORD`、`AI_SIDECAR_TOKEN`、`PROJECT_CONTEXT_TOKEN`）。
3. `docker compose -f docker-compose.241.yml up -d --build asr-worker backend frontend-pro`，`ps` 确认 asr-worker 为 `healthy`。
4. 管理端「系统配置」启用 `meeting` 组，`meeting.asr.base-url` 设为 `http://asr-worker:8790`，`meeting.asr.token` 与 `MEETING_ASR_TOKEN` 保持一致。

---

## 访问地址

### 241 生产

| 服务 | 地址 | 说明 |
|------|------|------|
| **前端应用** | http://192.168.1.241:18080 | frontend-pro，Nginx 同时代理 `/api` |
| 后端 API | http://192.168.1.241:18081 | Spring Boot 直连 |
| API 文档 | http://192.168.1.241:18081/doc.html | Knife4j |

> 家中网络也可走 `http://100.85.67.82:18080`。旧 Vue 前端与 `:18084` / `:18088` 入口已于 2026-09-25 下线。

### 本地开发

| 服务 | 地址 | 说明 |
|------|------|------|
| **前端应用（推荐）** | http://localhost:8000 | 通过 Nginx 访问，含 API 代理 |
| 前端直连 | http://localhost:8080 | 前端容器直连 |
| 后端 API | http://localhost:8081 | Spring Boot 直连（本地进程） |
| **API 文档** | http://localhost:8081/doc.html | Knife4j 接口文档 |
| MinIO 控制台 | http://localhost:9001 | 对象存储管理 |

> 本地推荐使用 **http://localhost:8000** 访问，通过 Nginx 统一代理前后端。

---

## 服务配置说明

### 数据库

| 参数 | 值 |
|------|----|
| Host | localhost:3306 |
| 数据库名 | bu_management |
| 用户名 | bu_admin |
| 密码 | ${MYSQL_PASSWORD} |
| Root 密码 | ${MYSQL_ROOT_PASSWORD} |

### Redis

| 参数 | 值 |
|------|----|
| Host | localhost:6379 |
| 密码 | 本地默认 `${REDIS_PASSWORD:-dev-redis-pass}`，241 必填 `${REDIS_PASSWORD}` |

### MinIO

| 参数 | 值 |
|------|----|
| API 端口 | 9000 |
| 控制台端口 | 9001 |
| AccessKey | ${MINIO_ACCESS_KEY} |
| SecretKey | ${MINIO_SECRET_KEY} |

### 数据持久化目录

```
docker/
├── mysql/
│   ├── data/     ← 数据库文件（持久化）
│   ├── conf/     ← MySQL 配置
│   └── init/     ← 初始化脚本（首次启动执行）
├── redis/
│   └── data/     ← Redis 持久化数据
├── minio/
│   └── data/     ← 对象存储文件
└── asr-models/   ← 会议转写模型缓存（首次启动自动下载）
```

---

### 项目智能体闭环（agent-loop / 晨报）

「夜间写晨报 → 次日 07:30 推企微」这条链路的相关配置，默认值写在 `application.yml`，环境变量名见第三列。

| 配置项 | 默认值 | 环境变量 / 作用 |
|--------|--------|----------------|
| `project-context.token` | 空 | `PROJECT_CONTEXT_TOKEN`。`/internal/project-context/**` 的 `X-Sidecar-Token` 校验值；**为空 = 不校验内部端点，仅限本地开发**，生产必须设置，且与 agent-loop 的 `HUJI_TOKEN`、侧车 `SIDECAR_TOKEN` 用同一个值 |
| `project-context.max-source-rows` | 200 | `PROJECT_CONTEXT_MAX_SOURCE_ROWS`。单次汇入每个来源最多拉取行数（防首次汇入被历史数据淹没） |
| `project.fact.ingest-enabled` | true | `PROJECT_FACT_INGEST_ENABLED`。项目事实层定时汇入开关（会议/邮件/云效工作项/大事儿 → `project_fact`） |
| `project.fact.ingest-cron` | `0 */30 * * * *` | `PROJECT_FACT_INGEST_CRON`。汇入周期（Asia/Shanghai） |
| `project.fact.ingest-hours` | 6 | `PROJECT_FACT_INGEST_HOURS`。每次回看小时数 |
| `project.brief.push-enabled` | true | `PROJECT_BRIEF_PUSH_ENABLED`。晨报推送开关（未绑定企微不推、未配 `app.public-base-url` 不推死链、`delivered_at` 非空不重复推） |
| `project.brief.push-cron` | `0 30 7 * * MON-FRI` | `PROJECT_BRIEF_PUSH_CRON`。晨报推送时间（Asia/Shanghai） |

日期口径（不遵守就推空）：

- 夜间规则 22:00 调 `save_daily_brief` 必须传 `briefDate=明天`；
- 晨报补发规则在 **07:00**，写 `briefDate=今天`；
- 07:30 推送读 `brief_date=今天`。

`/internal/project-context/run` 在**模型管理里没有可用助手模型时返回 400**（预期行为：不配模型 key 就不会真的调模型）。

端到端自检：`agent-loop/smoke.sh`（四步：事实汇入 → 事实读取 → 写晨报 → 登录态读晨报），用法与预期输出见 `agent-loop/SMOKE.md`。

> 241 上需把 `PROJECT_CONTEXT_TOKEN` 等变量传给 backend 容器（`docker/docker-compose.241.yml` 的 backend `environment`），否则内部端点在生产是裸奔状态。

---

## 会议转写 worker（asr-worker）

会议模块的录音转写由自托管 FunASR worker 完成（音频不出内网），HTTP 契约：`GET /healthz` → `{"ok":true}`；`POST /v1/transcriptions`（multipart 字段 `audio`，可选 `hotword`；强制校验请求头 `X-Meeting-Token`，未配置时 fail-closed 返回 401）。

### 构建 / 端口 / 卷

| 项 | 241 生产（`docker-compose.241.yml`） | 本地 dev（`docker-compose.yml`） |
|----|------------------------------------|----------------------------------|
| 构建上下文 | `../asr-worker`（`python:3.11-slim` + ffmpeg） | 同左 |
| 容器端口 | 8790 | 8790 |
| 宿主端口 | **不发布**，仅 `bu-network` 内网 | `8790:8790` |
| 模型卷 | `./asr-models:/models`（env `MODEL_DIR=/models`） | 同左 |
| 鉴权 | 强制校验 env `MEETING_TOKEN`（241 必填，未配置 fail-closed 返回 401） | 强制校验 env `MEETING_TOKEN`（本地默认 `dev-asr-token`，未配置 fail-closed 返回 401） |
| backend 接入地址 | `http://asr-worker:8790` | `http://localhost:8790` |

首次启动会把 SenseVoiceSmall 等模型下载到 `docker/asr-models/`（宿主机持久化，后续复用该卷）；下载与加载期间容器处于 `starting`。

```bash
# 241：只重建转写 worker
ssh 241 'cd /home/openclaw/superwork-claude-sp/docker && docker compose -f docker-compose.241.yml up -d --build asr-worker'

# 本地 dev：只启动转写 worker（宿主 backend 经 http://localhost:8790 访问）
cd docker && docker compose up -d asr-worker
```

> **慢链路加速（首次构建实测 18 分钟）**：241 到 `deb.debian.org` / `pypi.org` / `download.pytorch.org` 实测 4KB~90KB/s。
> Dockerfile 支持 `--build-arg`：`APT_MIRROR`（Debian 镜像主机名）、`PIP_INDEX_URL`、`PIP_EXTRA_INDEX_URL`、`PIP_FIND_LINKS`（镜像内 wheelhouse 路径）。
> 推荐做法：本机（国际链路）`pip download` 预取 CPU 轮子（torch+torchaudio ≈ 190MB，`--platform manylinux_2_28_x86_64 --python-version 3.11 --abi cp311`）→ rsync 到 241 的 `asr-worker/wheels/` → 用阿里云源构建：

```bash
docker compose -f docker-compose.241.yml build \
  --build-arg APT_MIRROR=mirrors.aliyun.com \
  --build-arg PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/ \
  --build-arg PIP_EXTRA_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/ \
  --build-arg PIP_FIND_LINKS=/wheels asr-worker
```

### 健康检查

镜像为 slim 无 curl，healthcheck 用 python urllib 探活：

```yaml
healthcheck:
  test: ["CMD", "python", "-c", "import urllib.request;urllib.request.urlopen('http://localhost:8790/healthz')"]
  interval: 30s
  timeout: 10s
  retries: 20
  start_period: 120s
```

`docker compose ps` 显示 `healthy` 表示服务已就绪（模型加载慢时先显示 `starting`）。

### 系统配置（管理端连接）

| 配置项 | 241 生产 | 本地 dev |
|--------|---------|---------|
| `meeting.enabled` | `true`（默认 false，需启用） | 同左 |
| `meeting.asr.base-url` | `http://asr-worker:8790` | `http://localhost:8790` |
| `meeting.asr.token` | 强制校验，与 compose 的 `MEETING_ASR_TOKEN` 一致（241 必填，未配置 fail-closed 返回 401） | 与本地 dev 默认 `dev-asr-token`（或 `MEETING_ASR_TOKEN`）一致 |
| `meeting.audio.max-size-mb` | 按需（默认 100） | 同左 |
| `meeting.asr.timeout-seconds` | 按需（默认 3600） | 同左 |

> 241 不发布 asr-worker 宿主端口，只能在 `bu-network` 内访问，因此 base-url 必须用容器名 `asr-worker`，不能用 `localhost`；本地 dev 相反——backend 跑在宿主机上，只能走 `http://localhost:8790`。

---

## 常用运维命令

```bash
# 查看所有容器状态
docker compose ps

# 查看指定服务日志
docker compose logs -f backend
docker compose logs -f frontend
docker compose logs -f mysql

# 进入容器
docker exec -it bu-management-backend sh
docker exec -it bu-management-mysql mysql -u bu_admin -p${MYSQL_PASSWORD} bu_management

# 重启单个服务
docker compose restart backend

# 查看资源使用
docker stats bu-management-backend bu-management-mysql

# 备份数据库
docker exec bu-management-mysql mysqldump -u bu_admin -p${MYSQL_PASSWORD} bu_management > backup_$(date +%Y%m%d).sql

# 恢复数据库
docker exec -i bu-management-mysql mysql -u bu_admin -p${MYSQL_PASSWORD} bu_management < backup.sql
```

---

## 故障排查

### 后端启动失败 — 数据库连接错误

```bash
# 检查 MySQL 是否就绪
docker exec bu-management-mysql mysqladmin ping -u bu_admin -p${MYSQL_PASSWORD}

# 查看后端启动日志
docker compose logs backend | grep -E "ERROR|WARN|Started|Failed"
```

### 前端无法访问 API

```bash
# 检查 Nginx 代理配置
docker exec bu-management-nginx nginx -t

# 检查后端是否运行
curl -s http://localhost:8081/actuator/health
```

### 端口冲突

若 3306/6379/80 端口已被占用，修改 `docker-compose.yml` 中的端口映射：

```yaml
ports:
  - "13306:3306"   # 改为 13306
```

### 夜间任务报 `失败：Stream ended without finish_reason`

sidecar 里 `undici` 版本与 Node 22 内置 undici（6.28.x）冲突：装上 undici 8.x 后它会接管全局 dispatcher，原生 fetch 的响应体不再解压（`content-type=null`），SSE 流解析不出 `finish_reason` 而提前结束。
根治办法是把 `ai-sidecar/package.json` 的 `undici` 锁死在 `6.28.1`（不带 `^`/`~`）并订阅 `package-lock.json`，重建 sidecar 镜像；不要在容器里临时 `npm i` 热修。

### 查看构建缓存 / 强制重建

```bash
# 清除构建缓存，完全重建
docker compose build --no-cache backend
docker compose up -d backend
```

---

## 测试账号

| 用户名 | 密码 | 角色 |
|--------|------|------|
| admin | 见运维交付（首登改密） | BU 管理员（全权限） |
| pm_zhang | 见运维交付（首登改密） | 项目经理 |
| tech_li | 见运维交付（首登改密） | 技术经理 |
| product_wang | 见运维交付（首登改密） | 产品经理 |
| dev_zhao | 见运维交付（首登改密） | 开发 |
| test_sun | 见运维交付（首登改密） | 测试 |
| ui_zhou | 见运维交付（首登改密） | UI 设计 |

---

## 技术栈版本

| 组件 | 版本 |
|------|------|
| Spring Boot | 3.2.4 |
| Vue | 3.4.x |
| MySQL | 8.0 |
| Redis | 7-alpine |
| Nginx | alpine |
| JDK | Eclipse Temurin 17 |
| Node.js | 20-alpine |
