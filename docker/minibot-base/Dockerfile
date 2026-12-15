# 云端工作区容器的基础镜像。
#
# 之前这个镜像是在服务器上手工构建的，仓库里没有构建来源，导致"镜像里到底有什么"无法复现。
# 这里把它固定下来：只要 Alpine/Debian/Ubuntu 三档都在，工作区容器就有统一的运行时底座。
#
# 装进来的东西都是插件与工具真正会用到的：node/npm 跑 JavaScript 插件，python3/pip 跑 Python 插件，
# git 拉代码，curl 让插件联网（出网走容器自己的网络栈，出口 IP 与工作区一致），jq/unzip 处理数据与包。
ARG DISTRO=alpine

FROM alpine:3.20 AS base-alpine
RUN apk add --no-cache \
        ca-certificates \
        curl \
        git \
        jq \
        nodejs \
        npm \
        py3-pip \
        python3 \
        tzdata \
        unzip \
    && rm -rf /var/cache/apk/*

FROM debian:12-slim AS base-debian
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        git \
        jq \
        nodejs \
        npm \
        python3 \
        python3-pip \
        tzdata \
        unzip \
    && rm -rf /var/lib/apt/lists/*

FROM ubuntu:24.04 AS base-ubuntu
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        git \
        jq \
        nodejs \
        npm \
        python3 \
        python3-pip \
        tzdata \
        unzip \
    && rm -rf /var/lib/apt/lists/*

FROM base-${DISTRO}

LABEL org.opencontainers.image.source="https://github.com/Lisir2002/MiniMe-bot" \
      org.opencontainers.image.title="Mini-AIBOT workspace base" \
      org.opencontainers.image.description="Base image for Mini-AIBOT cloud workspaces: shell plus plugin runtimes"

# 与历史镜像保持同一身份：容器内是 1000:1000，家目录 /home/minibot 已存在。
# 插件按这个家目录定位 .minibot/plugins，改了会让已有卷对不上。
RUN (id -u minibot >/dev/null 2>&1 || useradd -u 1000 -m -s /bin/sh minibot 2>/dev/null || adduser -u 1000 -D -h /home/minibot minibot) \
    && mkdir -p /home/minibot /workspace \
    && chown -R 1000:1000 /home/minibot /workspace

WORKDIR /workspace
USER minibot

# 容器本身不跑业务进程，工作区容器由控制面用 exec 驱动；这个循环只是让容器保持存活。
CMD ["sh", "-c", "while true; do sleep 3600; done"]