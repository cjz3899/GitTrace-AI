# GitTrace

GitTrace 是面向源码学习的 Git 仓库演化分析平台。当前里程碑为 M0，提供 Java 模块化单体、应用启动入口、数据库迁移与本地开发环境。

## 本地运行

需要 JDK 21、本机安装的 Maven 3.9.x，以及运行中的 Docker 引擎和 Docker Compose。首次构建需要联网下载依赖。

```bash
docker compose up -d --wait
mvn verify
java -jar GitTrace-Bootstrap/target/GitTrace-Bootstrap-1.0-SNAPSHOT.jar
```

应用启动后，在另一个终端查询健康状态。正常响应包含 `"status":"UP"`。

```bash
curl --fail --silent --show-error http://127.0.0.1:8080/actuator/health
```

Compose 在本机 `127.0.0.1:5432` 提供 PostgreSQL 17，用命名卷保存数据库。Spring Boot 启动时执行 Flyway 迁移，将业务 schema 初始化为 `gittrace`，并在 `public.flyway_schema_history` 中记录版本。应用和数据库默认仅监听回环地址，默认凭据用于本地开发。

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `GITTRACE_DB_PORT` | `5432` | Compose 发布到宿主的端口及 Java 默认连接端口 |
| `GITTRACE_DB_NAME` | `gittrace` | Compose 初始化的数据库名及 Java 默认连接的数据库 |
| `GITTRACE_DB_USER` | `gittrace` | 数据库用户名 |
| `GITTRACE_DB_PASSWORD` | `gittrace_dev` | 数据库密码 |
| `GITTRACE_DB_URL` | 由端口和库名构成的本机 JDBC URL | 需要连接其他 PostgreSQL 实例时使用 |
| `GITTRACE_HTTP_PORT` | `8080` | 应用监听端口 |

通过终端 `export` 设置共享配置，使 Compose、构建测试和 Java 进程读取一致的值。PostgreSQL 容器仅在数据目录为空时使用初始化凭据。调整已有数据库的密码时，需要同时修改数据库账号密码和应用配置。

应用用 Ctrl+C 停止。`docker compose down` 停止数据库并保留数据卷。

## 验证工程基线

`mvn verify` 构建整个 Maven Reactor。启动 PostgreSQL 后，使用以下命令运行真实数据库上的集成测试。

```bash
mvn -Ppostgres-it verify
```

测试启动完整 Spring Boot 应用并使用临时 HTTP 端口，检查 Flyway 迁移、MyBatis-Plus 查询和健康端点。Spring AI 测试通过进程内模型验证 ChatClient 调用链，无需配置模型密钥。

## 模块职责

| 模块 | 职责 |
| --- | --- |
| `GitTrace-Bootstrap` | 启动应用、装配模块、执行数据库迁移，产出可运行 JAR |
| `GitTrace-Common` | 公共类型和错误语义 |
| `GitTrace-Repository` | Git 仓库管理与对象读取 |
| `GitTrace-Task` | 持久化任务和执行机制 |
| `GitTrace-AI` | 模型适配与调用能力 |
| `GitTrace-Analysis` | Diff 证据、提交解读及结果校验 |
| `GitTrace-API` | HTTP 接口和用例编排 |

M0 已建立依赖关系。Git 导入、任务处理、业务 API 和真实模型接入在后续里程碑实现。
