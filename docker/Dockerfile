# syntax=docker/dockerfile:1
# OpenWeb Container (OWC) 多阶段镜像
#   build:   maven:3.9-eclipse-temurin-21 → mvn install + 演示 WAR + 发行装配（jlink runtime/lib/SBOM）
#   runtime: eclipse-temurin:21-jre-jammy → 非 root (uid 1000) 运行 /opt/owc 发行版
#
# 构建（在源码仓库根目录；.dockerignore 已排除 dist/ 与 **/target/，构建阶段从源码完整产出）：
#   docker build -f docker/Dockerfile -t owc:0.9.0 .
# 多架构（需 buildx + 对应平台模拟/QEMU）：
#   docker buildx build --platform linux/amd64,linux/arm64 -f docker/Dockerfile -t owc:0.9.0 --push .
# 镜像级冒烟（有 docker 的环境 / CI ubuntu-latest）：
#   python3 scripts/smoke-docker.py --require-docker
#
# 2026-12-26 静态审查（构建环境未提供 Docker CLI，镜像未在该环境构建；真构建/运行由 CI 的 docker job 执行）：
#   - .dockerignore 排除 dist/ → 构建阶段必须自行生成演示 WAR（dist/demo-wars/ROOT.war 等），
#     否则 build-distribution.py 会报 missing dist/demo-wars/ROOT.war（本次已补 build-demo-wars.py）；
#   - build-distribution.py 末尾已调用 generate-sbom.py（sbom/ 随发行目录/镜像），无需再单独调用；
#   - 健康检查走镜像内置的 owc-cli（bundled runtime；eclipse-temurin:21-jre-jammy 不保证带 curl/wget），
#     并显式把探针 JVM 的 JAVA_OPTS 降到 -Xms16m -Xmx64m，避免每 30s 的探针 JVM 按 -Xms256m 提交堆。

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
# 先复制源码上下文（.dockerignore 已排除 docs/、dist/、**/target/、.git/ 等），再执行 Maven 与发行装配。
COPY . .
# 说明：apt 安装 python3 供 build-*.py / generate-sbom.py 使用；本阶段产物只保留 /out/owc。
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 \
 && rm -rf /var/lib/apt/lists/* \
 && mvn -B -q -Dmaven.test.skip=true install \
 && python3 scripts/build-demo-wars.py \
 && python3 scripts/build-distribution.py --no-build \
 && DIST_HOME="$(ls -d dist/owc-*/ | head -n 1)" \
 && test -f "${DIST_HOME}VERSION" \
 && mkdir -p /out/owc \
 && cp -a "${DIST_HOME}." /out/owc/ \
 && test -x /out/owc/bin/owc \
 && test -x /out/owc/bin/owc-cli \
 && test -f /out/owc/runtime/bin/java \
 && test -f /out/owc/apps/ROOT.war \
 && test -f /out/owc/sbom/owc-*.cdx.json

FROM eclipse-temurin:21-jre-jammy
LABEL org.opencontainers.image.title="OpenWeb Container (OWC)" \
      org.opencontainers.image.description="自研 Java Web 容器与运行中间件 (Servlet 6.0 / JSP 子集 / WebSocket / TLS / 管理面)" \
      org.opencontainers.image.url="https://github.com/allenli/owc" \
      org.opencontainers.image.source="https://github.com/allenli/owc" \
      org.opencontainers.image.licenses="Apache-2.0"

# 非 root 运行（uid/gid 1000）
RUN groupadd --gid 1000 owc \
 && useradd --uid 1000 --gid owc --create-home --shell /usr/sbin/nologin owc

WORKDIR /opt/owc
COPY --from=build --chown=owc:owc /out/owc/ /opt/owc/
COPY --chown=owc:owc docker/docker-entrypoint.sh /opt/owc/bin/docker-entrypoint.sh
RUN chmod +x /opt/owc/bin/docker-entrypoint.sh \
 && mkdir -p /opt/owc/logs /opt/owc/work /opt/owc/temp /opt/owc/apps \
 && chown -R owc:owc /opt/owc

USER owc
ENV OWC_HOME=/opt/owc \
    JAVA_OPTS="-Xms256m -Xmx512m"
EXPOSE 8080 8443
# 8443：按需启用 TLS 连接器时使用（默认 conf/server.json 仅启用 8080 HTTP）；9080 管理面仅绑容器回环、不 EXPOSE。
VOLUME ["/opt/owc/apps", "/opt/owc/logs", "/opt/owc/work"]
# 健康检查用镜像内置的 owc-cli（无需 curl/wget）；管理面 9080 仅在容器内绑定 127.0.0.1（不对外发布）；
# 需要远程管理请显式改 conf/server.json + allowRemote + TLS。探针为短命 JVM，单独用小的 JAVA_OPTS。
HEALTHCHECK --interval=30s --timeout=5s --start-period=25s --retries=3 \
  CMD JAVA_OPTS="-Xms16m -Xmx64m" /opt/owc/bin/owc-cli health --url http://127.0.0.1:9080 || exit 1
ENTRYPOINT ["/opt/owc/bin/docker-entrypoint.sh"]
CMD ["run"]
