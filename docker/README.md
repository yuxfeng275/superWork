# Docker 编排说明

本目录包含合拍（superWork）的 Docker Compose 编排与中间件配置，涵盖本地开发、241 生产与独立 AI 预览栈。详细生产发布与运维流程请一并查阅 [部署文档](../docs/deployment.md)。

## 编排文件概览

| 文件 | 用途 | 项目名 / 容器前缀 | 说明 |
|---|---|---|---|
| `docker-compose.yml` | 本地开发 | `bu-management-*` | 启动 MySQL、Redis、MinIO、前端、AI Sidecar、ASR Worker 与 Nginx（默认假设后端在宿主机 `8081` 运行） |
| `docker-compose.241.yml` | 241 生产环境 | `superwork-bu` | 完整生产栈：MySQL、Redis、MinIO、Backend、AI Sidecar、ASR Worker、Mihomo 出口代理、Frontend-Pro、Nginx |
| `docker-compose.buai.yml` | 独立 AI 预览栈 | `bu-ai` | 复用 `superwork-bu-network` 网络，挂载独立 `backend-ai`（18082）与 `frontend-ai`（18083） |

## 服务与端口

### 1. 本地开发（`docker-compose.yml`）

所有宿主映射均绑定 `127.0.0.1`：

- **Nginx**（反向代理入口）：`127.0.0.1:8000 -> 80`
- **Frontend（`frontend-pro`，React 19 + Ant Design Pro 6）**：`127.0.0.1:8080 -> 80`
- **AI Sidecar（`ai-sidecar`）**：`127.0.0.1:8787 -> 8787`（回调宿主机 `BACKEND_BASE_URL`，默认 `http://host.docker.internal:8081`）
- **ASR Worker（`asr-worker`，FunASR）**：`127.0.0.1:8790 -> 8790`（模型卷 `./asr-models:/models`）
- **MySQL 8.0**：`127.0.0.1:3306 -> 3306`（库 `bu_management`，用户 `bu_admin`，挂载 `./mysql/conf:/etc/mysql/conf.d`）
- **Redis 7**：`127.0.0.1:6379 -> 6379`
- **MinIO**：API `127.0.0.1:9000 -> 9000`，Console `127.0.0.1:9001 -> 9001`

### 2. 241 生产环境（`docker-compose.241.yml`）

- **Nginx**（唯一对外入口）：`18080 -> 80`（挂载 `./nginx/conf.d/241.conf`）
- **Backend**（`../backend/Dockerfile.runtime`）：`127.0.0.1:18081 -> 8081`
- **Frontend-Pro**（`../frontend-pro`）：仅容器内网 `80`，由 Nginx 反代
- **AI Sidecar**（`../ai-sidecar`）：仅容器内网 `8787`（启用企微智能机器人长连接）
- **ASR Worker**（`../asr-worker`）：仅容器内网 `8790`
- **Mihomo**（`./mihomo`）：仅容器内网 `7890`（外网模型出口代理）
- **MySQL 8.0**：`127.0.0.1:13306 -> 3306`（挂载 `./mysql/conf:/etc/mysql/conf.d:ro`）
- **Redis 7**：仅容器内网 `6379`
- **MinIO**：API `127.0.0.1:19000 -> 9000`，Console `127.0.0.1:19001 -> 9001`

## 环境变量与安全说明

不要在编排文件或仓库中写入硬编码生产密钥，请通过同目录 `.env`（已被 `.gitignore` 忽略）或部署环境注入：

- **本地开发**：需配置 `MYSQL_ROOT_PASSWORD`、`MYSQL_PASSWORD`、`MINIO_ACCESS_KEY`、`MINIO_SECRET_KEY`；`REDIS_PASSWORD`、`AI_SIDECAR_TOKEN`、`MEETING_ASR_TOKEN` 具备本地开发默认值。
- **241 生产**：编排文件强制校验必填项——`MYSQL_ROOT_PASSWORD`、`MYSQL_PASSWORD`、`REDIS_PASSWORD`、`MINIO_ACCESS_KEY`、`MINIO_ROOT_PASSWORD`、`MINIO_SECRET_KEY`、`AI_SIDECAR_TOKEN`、`PROJECT_CONTEXT_TOKEN`、`JWT_SECRET`、`MEETING_ASR_TOKEN`；缺失会直接拒绝启动。

## 常用命令

```bash
cd docker

# 仅启动本地基础中间件
docker compose up -d mysql minio

# 启动完整本地开发栈
docker compose up -d

# 查看状态与日志
docker compose ps
docker compose logs -f ai-sidecar

# 241 生产环境更新后务必重启 nginx 以刷新上游容器 IP
docker compose -f docker-compose.241.yml restart nginx
```

## 访问地址

- **本地开发**：Nginx 入口 `http://127.0.0.1:8000`、前端直连 `http://127.0.0.1:8080`、MinIO Console `http://127.0.0.1:9001`
- **241 生产**：唯一对外入口 `http://192.168.1.241:18080`（后端 `18081` 仅监听本机回环，经 Nginx `/api` 反代）

## 数据持久化

- `./mysql/data` — MySQL 数据（启动后由后端 Flyway 自动执行数据库迁移）
- `./redis/data` — Redis 数据
- `./minio/data` — MinIO 对象存储数据
- `./asr-models` — FunASR 语音模型缓存
- `./data/{meetings,ai-agent-attachments,project-facts,wecom-cli}` — 241 业务附件与会议资料卷
