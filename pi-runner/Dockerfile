FROM node:22-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends git ca-certificates curl \
 && rm -rf /var/lib/apt/lists/*

# 镜像构建时 registry 偶发 504，因此加大重试与超时
RUN npm config set fetch-retries 8 \
 && npm config set fetch-retry-mintimeout 5000 \
 && npm config set fetch-retry-maxtimeout 180000 \
 && npm config set fetch-timeout 600000 \
 && npm install -g @earendil-works/pi-coding-agent@1.11.0 --registry=https://registry.npmmirror.com

WORKDIR /app
COPY package*.json ./
RUN npm ci --ignore-scripts --registry=https://registry.npmmirror.com
COPY tsconfig.json ./
COPY src ./src
RUN npm run build \
 && mkdir -p /tmp/pi-runs /data/pi-runner \
 && chown -R node:node /app /tmp/pi-runs /data/pi-runner

USER node
ENV PORT=8791
ENV WORK_ROOT=/tmp/pi-runs
ENV STATE_FILE=/data/pi-runner/runs.json
EXPOSE 8791
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${PORT}/healthz" || exit 1
CMD ["node", "dist/server.js"]
