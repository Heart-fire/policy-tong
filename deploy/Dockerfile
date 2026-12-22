# 政策通全栈镜像：按 target 构建 4 个镜像
#   app     主应用（8123，问答 / 检索 / 后台 API）
#   crawler 抓取服务（8124）
#   parser  附件解析 worker（无 HTTP 端口）
#   web     用户端 + 管理后台静态资源（nginx）

# ==================== 主应用 ====================
FROM maven:3.9-eclipse-temurin-21 AS app-build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre AS app
WORKDIR /app
COPY --from=app-build /build/target/policy-tong-0.0.1-SNAPSHOT.jar app.jar
COPY evaluation /app/evaluation
EXPOSE 8123
# local 绑定模型/密钥环境变量；docker 提供容器内数据源、Redis、MinIO 与抓取服务地址
ENTRYPOINT ["java", "-jar", "/app/app.jar", "--spring.profiles.active=local,docker"]

# ==================== 抓取服务 ====================
FROM maven:3.9-eclipse-temurin-21 AS crawler-build
WORKDIR /build
COPY policy-crawler/pom.xml ./
COPY policy-crawler/src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre AS crawler
WORKDIR /app
COPY --from=crawler-build /build/target/policy-crawler-0.0.1-SNAPSHOT.jar app.jar
EXPOSE 8124
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

# ==================== 附件解析 worker ====================
FROM maven:3.9-eclipse-temurin-21 AS parser-build
WORKDIR /build
COPY attachment-parser/pom.xml ./
COPY attachment-parser/src ./src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre AS parser
WORKDIR /app
COPY --from=parser-build /build/target/policy-attachment-parser-0.0.1-SNAPSHOT.jar app.jar
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

# ==================== 前端（用户端 + 管理后台） ====================
FROM node:22-alpine AS web-build
WORKDIR /build
# 管理后台的 .env 不入库：构建参数在此显式注入（Vite 会读取进程环境变量并覆盖 .env）
ENV VITE_VERSION=3.0.2 \
    VITE_BASE_URL=/admin/ \
    VITE_API_URL=/ \
    VITE_ACCESS_MODE=frontend \
    VITE_WITH_CREDENTIALS=true

COPY frontend/user/package.json frontend/user/package-lock.json ./user/
RUN cd user && npm ci --no-audit --no-fund
COPY frontend/user ./user
RUN cd user && npm run build

COPY frontend/admin/package.json frontend/admin/package-lock.json ./admin/
RUN cd admin && npm ci --no-audit --no-fund
COPY frontend/admin ./admin
RUN cd admin && npx vite build

FROM nginx:alpine AS web
COPY deploy/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=web-build /build/user/dist /usr/share/nginx/html
COPY --from=web-build /build/admin/dist /usr/share/nginx/html/admin
EXPOSE 80
