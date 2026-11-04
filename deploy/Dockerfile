# 重症医学临床科研数据平台（CCR）· 单容器运行时镜像
# 约束来源：《重症医学临床科研数据平台工程方案》§3.5（单容器形态）、§16.1（部署规格）
#
# 设计要点：
#   1. 容器内只有「应用 + 轮询线程 + 本地缓存」，不装 Nginx / Redis / 调度器进程
#   2. 镜像内不含任何 IP、库名、口令 —— 配置一律外挂到 /app/config（只读）
#   3. 运行时镜像只留 jar + 前端静态资源；Maven 构建在镜像外完成
#
# 构建（在仓库根目录执行，离线交付前先完成 mvn package）。
# 版本号不写死，从 pom.xml 派生后以构建参数注入（《打包与版本管理规范》§1.1）：
#   APP_VER=$(node tools/check-version.js --print-version)
#   docker build -f deploy/Dockerfile -t zing-ccr-platform:v${APP_VER} \
#     --build-arg APP_VERSION=${APP_VER} .
#
# 构建上下文必须是仓库根目录：target/app.jar、src/main/resources/static
# 与 deploy/entrypoint.sh 都从这里复制，不再依赖未生成的 build/dist。

ARG JRE_IMAGE=eclipse-temurin:21-jre-alpine

# ---------- 运行阶段 ----------
FROM ${JRE_IMAGE} AS runtime

# 版本必须注入，默认值仅用于开发自测，不可用于交付
ARG APP_VERSION=0.0.0-dev

LABEL org.opencontainers.image.title="zing-ccr-platform" \
      org.opencontainers.image.description="重症医学临床科研数据平台 · 单容器应用" \
      org.opencontainers.image.version="${APP_VERSION}"

ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    JAVA_OPTS="-Xmx2560m -XX:MaxMetaspaceSize=512m -XX:+UseG1GC \
-Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

# tzdata 让容器内 date / 日志时间戳与 JVM 时区一致；curl 供 HEALTHCHECK 使用
# 时区不设对，所有时序指标的入库时间会偏移 8 小时，属于静默数据错误
RUN apk add --no-cache tzdata curl \
 && cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
 && echo "Asia/Shanghai" > /etc/timezone

# 非 root 运行（uid 10001），禁止 privileged
RUN addgroup -g 10001 -S app \
 && adduser  -u 10001 -S -G app -h /app app \
 && mkdir -p /app/config /app/data /app/logs /app/lib/web \
 && chown -R 10001:10001 /app

WORKDIR /app

# jar 位置随出包场景不同：源码仓库是 target/app.jar，
# 交付包里是 app/zing-ccr-platform-v<版本>.jar —— 故必须由构建方传进来。
ARG APP_JAR=target/app.jar

COPY --chown=10001:10001 ${APP_JAR} /app/lib/app.jar

# ⚠️ 不再 COPY src/main/resources/static 到 /app/lib/web。
#    原因：前端资源（login.html / js / css / app，共 0.05 MB）在 mvn package 时
#    就会进 jar 的 BOOT-INF/classes/static/，由内嵌 Spring 容器直接提供；
#    全代码库没有任何一处引用 /app/lib/web（已逐文件核对）。
#    而交付包内**没有 src/**（只带 Dockerfile 与 entrypoint.sh），
#    于是这条 COPY 会让「现场/PACK 机构建镜像」因缺 src/ 而直接失败 —— 
#    镜像都构建不出来，容器模式就无从谈起。
#    /app/lib/web 仍由 adduser 那段的 mkdir 建出来（留给将来真需要外挂静态时用），
#    但 entrypoint 不再检查它，改为检查 jar 内是否含 BOOT-INF/classes/static/。

COPY --chown=10001:10001 deploy/entrypoint.sh /app/entrypoint.sh
RUN chmod 0755 /app/entrypoint.sh

USER 10001

# 仅暴露一个端口，静态资源与 API 由内嵌 Web 容器统一托管
EXPOSE 2003

# 健康检查必须反映「数据库可达 + 调度存活」，不能只回 UP。
# 已由 com.ccr.startup.CcrHealthIndicator 实现：
#   researchDb     —— 目标库执行 SELECT 1（3 秒超时）
#   etlScheduler   —— 调度线程是否存活（started && executor 未 shutdown）
# 任一不满足则整体 DOWN，此时本 HEALTHCHECK 会让容器被编排层重启。
# 这才是「数据停更」能被发现的前提：只看端口通的话，
# 调度线程死掉后容器仍显示健康，数据停更几天都没人知道。
# 注意：不能匹配字面量 '"status":"UP"'——JSON 常见 '"status": "UP"'（带空格），
# 严格匹配会永远判定不健康，导致容器被反复重启。这里按正则容忍空白。
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
  CMD curl -fsS http://127.0.0.1:2003/actuator/health \
      | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' || exit 1

ENTRYPOINT ["/app/entrypoint.sh"]
CMD ["--spring.config.additional-location=file:/app/config/application.yml"]
