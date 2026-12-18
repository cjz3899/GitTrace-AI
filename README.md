# GitTrace

GitTrace 是面向源码学习的 Git 仓库演化分析平台。当前里程碑为 M2，提供后台仓库导入、增量同步、持久化任务和 Git 读取 API。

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

## M1 Git 仓库读取

`GitRepositoryStore` 和 `GitRepositoryReader` 是由启动模块装配的 Spring Bean。导入成功后返回仓库 UUID、跟踪分支和 tip SHA。托管仓库位于 `GITTRACE_GIT_STORAGE`，默认路径为 `./.gittrace/repositories`。每次导入生成一份独立的裸仓库快照。

- 本地导入使用 `GITTRACE_GIT_IMPORT_ROOT` 配置管理员提供的只读目录，并为 `importLocal` 传入该目录下的相对路径。导入根须和托管存储彼此独立。
- 公开 GitHub 导入接受 `https://github.com/{owner}/{repo}`。部署方通过出口策略限制连接目标，并为托管卷设置磁盘配额后，可通过 `GITTRACE_GITHUB_ENABLED=true` 启用。JGit 连接使用 HTTPS、证书校验和固定 refspec，重定向已关闭。
- 跟踪分支可传 `refs/heads/main` 一类的完整名称。缺省使用仓库默认分支。提交详情、Diff 和源码只读取该分支可达的完整 Commit SHA。

```java
var imported = store.importLocal("sample", "refs/heads/main");
var branchPage = reader.refs(imported.id(), GitRepositoryReader.RefKind.BRANCH, 0, 50);
var history = reader.commits(imported.id(), 0, 50);
var latest = reader.commit(imported.id(), imported.tipSha());
var changes = reader.diff(imported.id(), latest.sha(), null, 0, 50);
```

`diff` 分页列出变更文件，可用返回的文件序号调用 `fileDiff` 查看补丁与新旧行区间。普通提交默认比较第一父提交，根提交比较空树，合并提交也可以指定其他直接父提交。删除行用父 SHA 和旧路径调用 `source`，新增行用目标 SHA 和新路径调用。源码读取的行号从 1 开始。

独立调用 M1 Java Bean 时，导入同步生成裸仓库快照。单次源码读取最多返回 200 行，单文件文本及补丁各有 256 KiB 上限。二进制和不受支持的文件类型通过状态标识。


## M2 REST API

启动前设置 `GITTRACE_ADMIN_TOKEN`。通过 `POST /api/v1/session` 提交 JSON `{"token":"部署配置中的管理员凭据"}`，保存服务器返回的会话 Cookie。后续写请求使用返回的 `csrfToken` 设置 `X-CSRF-Token`。HTTPS 部署可启用 `GITTRACE_SECURE_COOKIE=true`。

本地仓库使用 `POST /api/v1/repositories`，请求 JSON 如下。

```json
{
  "source": {"type": "LOCAL", "rootId": "default", "path": "sample"},
  "trackedRef": "refs/heads/main"
}
```

公开 GitHub 来源使用 `{"type":"GITHUB","url":"https://github.com/owner/repo"}` 作为 `source`。首次受理响应为 202，按 `Location` 轮询任务，或访问下列接口。

| 路径 | 用途 |
| --- | --- |
| `GET /api/v1/jobs/{jobId}` | 查询任务状态和结果版本 |
| `POST /api/v1/jobs/{jobId}/retry` | 重试可重试的失败任务 |
| `GET /api/v1/repositories/{id}` | 查询仓库和当前版本 |
| `POST /api/v1/repositories/{id}/sync` | 提交同步任务 |
| `GET /api/v1/repositories/{id}/refs?kind=BRANCH` | 按已发布版本分页查询分支或 Tag |
| `GET /api/v1/repositories/{id}/commits` | 查询提交时间线 |
| `GET /api/v1/repositories/{id}/commits/{sha}/diff` | 分页查询变更文件，可传 `fileId` 获取单文件补丁 |
| `GET /api/v1/repositories/{id}/source` | 传入 `sha`、`path`、`startLine` 和 `endLine` 读取源码 |

列表分页使用 `limit` 和 `cursor`。写请求支持 `Idempotency-Key`。同步时保留已发布的版本。公开 GitHub 传输复用托管对象。本地同步先复制一次受控的 Git 数据用于检查，再增量拉取到托管仓库。
