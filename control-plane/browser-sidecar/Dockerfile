FROM node:20-alpine

# Chromium 只在 sidecar 里跑，控制面容器和用户工作区都不需要浏览器运行时。
RUN apk add --no-cache \
        chromium \
        nss \
        freetype \
        harfbuzz \
        ca-certificates \
        ttf-freefont \
    && rm -rf /var/cache/apk/*

WORKDIR /app
COPY package.json ./
RUN npm install --omit=dev --no-audit --no-fund
COPY server.js ./

ENV CHROME_BIN=/usr/bin/chromium
ENV PORT=8790
EXPOSE 8790

# 容器内存有限，Chromium 用单进程 + 禁用 dev-shm，避免被宿主 OOM。
ENTRYPOINT ["node", "server.js"]
