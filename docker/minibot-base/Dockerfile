# 云端工作区容器的基础镜像。
#
# 之前这个镜像是在服务器上手工构建的，仓库里没有构建来源，导致"镜像里到底有什么"无法复现。
# 这里把它固定下来：只要 Alpine/Debian/Ubuntu 三档都在，工作区容器就有统一的运行时底座。
#
# 装进来的东西都是插件与工具真正会用到的：node/npm 跑 JavaScript 插件，python3/pip 跑 Python 插件，
# git 拉代码，curl 让插件联网（出网走容器自己的网络栈，出口 IP 与工作区一致），jq/unzip 处理数据与包。
#
# 用户统一是 1000:1000、家目录 /home/minibot，与历史镜像一致：已有卷里的 .minibot 按这个身份映射，
# 换了会让插件目录权限对不上。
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
    && rm -rf /var/cache/apk/* \
    && (id -u minibot >/dev/null 2>&1 || adduser -u 1000 -D -h /home/minibot -s /bin/sh minibot)

FROM debian:12-slim AS base-debian
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        git \
        jq \
        nodejs \
        npm \
        passwd \
        python3 \
        python3-pip \
        tzdata \
        unzip \
    && rm -rf /var/lib/apt/lists/* \
    && (id -u minibot >/dev/null 2>&1 || useradd -u 1000 -m -s /bin/sh minibot)

FROM ubuntu:24.04 AS base-ubuntu
# ubuntu 官方镜像自带占用 UID 1000 的 ubuntu 用户，直接 useradd -u 1000 会因 UID 冲突失败；
# 这里把既有用户改名复用，保证宿主侧仍按 1000:1000 挂卷。
RUN apt-get -o Acquire::Retries=5 update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        curl \
        git \
        jq \
        nodejs \
        npm \
        passwd \
        python3 \
        python3-pip \
        tzdata \
        unzip \
    && rm -rf /var/lib/apt/lists/* \
    && (id -u minibot >/dev/null 2>&1 \
        || { old=$(getent passwd 1000 | cut -d: -f1); \
             usermod -l minibot -d /home/minibot -m "$old" \
             && groupmod -n minibot "$old"; })

FROM base-${DISTRO}

LABEL org.opencontainers.image.source="https://github.com/Lisir2002/MiniMe-bot" \
      org.opencontainers.image.title="Mini-AIBOT workspace base" \
      org.opencontainers.image.description="Base image for Mini-AIBOT cloud workspaces: shell plus plugin runtimes"

RUN mkdir -p /home/minibot /workspace \
    && chown -R 1000:1000 /home/minibot /workspace

WORKDIR /workspace
USER minibot

# 容器本身不跑业务进程，工作区容器由控制面用 exec 驱动；这个循环只是让容器保持存活。
CMD ["sh", "-c", "while true; do sleep 3600; done"]