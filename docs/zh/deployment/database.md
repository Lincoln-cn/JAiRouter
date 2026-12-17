# 数据库部署

JAiRouter 默认使用 **H2 嵌入式数据库**，它适合单实例部署与开发。一旦需要**多副本（`replicas > 1`）**，就必须改用**外部共享数据库**——本文说明如何接入 PostgreSQL。

## 为什么多副本必须外置数据库

H2 的单文件库**同一时刻只能被一个进程打开**。实测（H2 2.3.232、URL 参数与默认配置一致、两个 JVM 进程并发打开）：

```
[B] 失败: org.h2.jdbc.JdbcSQLNonTransientConnectionException:
    Database may be already in use: ".../data/jairouter.mv.db".
    Possible solutions: close all other connection(s); use the server mode [90020-232]
```

因此多副本下两种挂载方式都是坏的：

| 挂载方式 | 实际表现 |
|---|---|
| 多个 Pod 共享同一卷（`ReadWriteMany`） | 第 2、3 个 Pod **无法打开库** ⇒ 启动即失败，crash-loop |
| 每个 Pod 各自独立卷 | 每 Pod 一份数据 ⇒ 用户 / 账号 / API Key / 角色权限各存一份 ⇒ **请求轮询时随机 401** |

> 共享卷若落在 NFS 上，风险**可能**从「干净失败」升级为「并发写损坏」（NFS 锁语义不可靠）。该点未实测。

**结论**：不接外部共享数据库时，`replicas` 必须保持 `1`。参见 issue #160。

## 前置要求

| 项 | 要求 |
|---|---|
| PostgreSQL | 12 或更高（自动化测试跑在 `postgres:16-alpine` 上） |
| JDBC 驱动 | 已内置 `org.postgresql:postgresql`（随发行包提供，无需另行安装） |
| 数据库账号权限 | 需要 `CONNECT`、目标 schema 上的 `USAGE` + `CREATE`（Flyway 建表、建索引、维护 `flyway_schema_history` 都要用到） |
| 字符集 | UTF-8（默认） |

## 配置

数据源通过三个环境变量外化，**默认值仍指向 H2**，因此不设这些变量时行为与从前完全一致：

```yaml
# config/config-service/core.yml
spring:
  datasource:
    url: ${DATABASE_URL:jdbc:h2:file:./data/jairouter;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_UPPER=FALSE}
    username: ${DATABASE_USERNAME:sa}
    password: ${DATABASE_PASSWORD:}
```

连接到 PostgreSQL：

```bash
export DATABASE_URL="jdbc:postgresql://pg.internal:5432/jairouter"
export DATABASE_USERNAME="jairouter"
export DATABASE_PASSWORD="<强密码>"
```

说明：

- **不要设置 `spring.jpa.properties.hibernate.dialect`**。方言由 Hibernate 按连接自动探测；显式写死会在换库时被静默沿用，生成错误的 DDL 且报错难以定位。
- 驱动无需显式声明（`driver-class-name` 已移除），Spring 会按 URL 前缀推断。
- 数据库需**预先创建**（`CREATE DATABASE jairouter;`），应用只负责建表。

### 连接池

连接池的大小现在**显式写在 `src/main/resources/config/config-service/core.yml`**（10，与 Hikari 默认值相同）。写出来的意义有两个：它出现在配置面里，运维能看见；它可被环境变量 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` 覆盖，不再是一次性的隐形默认值。

```yaml
spring:
  datasource:
    hikari:
      maximum-pool-size: 10       # 多副本时：实例数 × 该值 < PostgreSQL max_connections
      minimum-idle: 2
      connection-timeout: 30000
      max-lifetime: 1800000
```

**实测口径（2026-11-01，H2 文件库 + mock 上游；方法见「性能故障排查」）**：把池从 10 调到 32，吞吐没有上升（384.7 → 368.6 RPS），p99 反而从 1.2 s 涨到 2.6 s。池 10 时 `hikaricp_connections_pending` 峰值到过 72，说明写库并发确实高，但**加池并不等于变快** —— 排队的根因在单请求的固定开销（每请求 3 次写库 + 序列化 + 指标记录），不在连接数。

⇒ 建议：先按 PostgreSQL 的 `max_connections` 折算上限（多副本时 `实例数 × maximum-pool-size` 要给运维连接留余量），再到真实库上复测。**这组数字尚未在 PostgreSQL 上复测**，本仓的压测基线跑在 H2 上。
## 跨库注意事项

以下两点是 H2 与 PostgreSQL 的真实差异，均由自动化测试在真实 PG 上验证：

### 索引与约束名是 schema 级命名空间

PostgreSQL 里表、索引、序列、视图**共用一个 schema 级命名空间**，而 H2 / MySQL 的索引名是**表级**的。因此两个不同的表**不能使用同名索引**：

```
ERROR: relation "idx_audit_timestamp" already exists
```

Hibernate 遇到这种冲突**只记 WARN 并继续**，结果是**索引被静默丢失**——功能不受影响，但相关查询会失去索引而变慢。仓库已修正三处历史重名（`idx_audit_*`、`idx_instance_id`），并加了自动化测试守卫名唯一性与索引实际存在性。

新增实体声明 `@Index` 时请确保**名字全局唯一**，建议加表名前缀（如 `idx_cb_metrics_instance_id`）。

### JSON 列的物理类型约定（`tags` / `headers`）

`service_instance` 的 `tags` / `headers` 用 JSON 映射（`@JdbcTypeCode(SqlTypes.JSON)`），**实体不再硬编码 `columnDefinition`**：物理类型交给方言 —— PostgreSQL 上建为 **`jsonb`**（实测 `information_schema.columns.udt_name = jsonb`），H2 / MySQL 上为各自的 `json` 类型，读写正常。

`tags` / `headers` 的物理类型一致性现在由**版本化迁移**保证：PostgreSQL 上
`db/migration/postgres/V2__legacy_convergence.sql` 把早期补成 `TEXT` / `CLOB` 的列**收敛为 `jsonb`**，
于是两种来历的库收敛到同一物理类型（原分歧见 issue #190）；H2 侧历史上不存在这种分歧
（旧库的 `tags` / `headers` 一直是 `json`，与实体一致），因此没有收敛步骤。

> 核对某库的实际类型：
> `SELECT udt_name FROM information_schema.columns WHERE table_name = 'service_instance' AND column_name IN ('tags', 'headers');`

## 版本化 schema 迁移（Flyway）

PostgreSQL 与 H2 的建表都由 **Flyway** 承担（issue #191 / #192）。**不需要额外开关**：应用按数据源
URL 的方言自行决定用哪套脚本，见 `FlywayDialectEnvironmentPostProcessor`。

| 数据源 | Flyway | 脚本目录 | `ddl-auto` | 建表方 |
|---|---|---|---|---|
| `jdbc:postgresql://…` | 启用 | `classpath:db/migration/postgres` | `validate` | Flyway |
| H2（默认 / 未设 `DATABASE_URL`） | 启用 | `classpath:db/migration/h2` | `none` | Flyway |

之所以按 URL 而不是按 profile 判定：本仓库连哪个库只由 `DATABASE_URL` 决定，同一个 `prod` profile
既可能连 H2 也可能连 PG。两种方言都注入 `spring.flyway.enabled=true`、`baseline-on-migrate=true`、
`baseline-version=<该方言脚本目录里的最新版本号>`；`ddl-auto` 分别被覆盖为 PostgreSQL 的 `validate`
与 H2 的 `none`（H2 为什么不用 `validate`，见本节末「H2 为什么是 `none`」）。

两种方言各有一套脚本，因为物理类型不同（H2 是 `json` / `TEXT` / `enum`，PG 是 `jsonb` / `TEXT` /
`varchar` + check）：**改动实体后两侧都要补脚本**。

### 基线（`V1__baseline.sql`）

两侧的 `V1__baseline.sql` 都是**基线建立时实体模型的完整 schema**，由 Hibernate 的 schema 导出生成
（不是手写 DDL）；之后的模型演进由 `V2__…` 起的版本化脚本逐版补齐（当前共 31 个版本），
最终结构与实体一致 —— 这是 PostgreSQL 上 `validate` 能通过的前提。

- **空库**：Flyway 从 `V1` 起依次执行全部迁移脚本（当前为 `V1`–`V31`，共 31 个版本；后续还会继续增加），每个已执行脚本在历史表记一行 `type = SQL`、`success = true`。
- **已有库**（表已存在、无 `flyway_schema_history`）：`baseline-on-migrate=true` 使其被记为**脚本目录最新版本的基线**（`baseline-version` 取最新版本号，当前为 `31`；历史表记 `type = BASELINE`），**不会重放任何历史脚本**，库内容不动；之后版本号更大的新脚本仍正常执行。

**⚠️ 取舍（#1046）**：对「有表、无迁移历史、结构其实落后」的库，上述策略也会把它认作最新而不会自动修复；需要人工比对结构后重建或手工补迁移。

> 历史上的 `V2` / `V3` 两个脚本已随 #191 删除，原因可核对：它们无任何代码引用，且 `V2` 要给 `service_instance` 补 5 个**当前模型已不存在**的列（限流、熔断字段现已独立为 `instance_rate_limit` / `instance_circuit_breaker` 两张表）。

### 老库收敛（`V2__legacy_convergence.sql`，两侧都有）

改造前，老库的兼容修补由两个**启动期** Java 组件承担（补列、收敛 JSON 列、把 `security_blacklist.expires_at` 改可空）。它们的执行时机都在 Hibernate 建 `EntityManagerFactory` **之后**，而 `validate` 恰恰就在那一步 —— 所以缺列的老库会在补丁跑到之前就启动失败。**这两个组件已随 #192 删除**，语义搬进了版本化脚本（执行时机早于 Hibernate，更安全）：

- **空库**：`V1` 已建好一切，后续 `V2` 每一步都是空操作。
- **已有 Flyway 历史且版本低于 2 的库**：`V2` 补齐缺列，并在 PG 上把 JSON 列收敛为 `jsonb`；PG 随后 `validate` 通过。
- ⚠️ 从 #1046 起 `baseline-version` 取脚本目录最新版本：**「有表但无 `flyway_schema_history`」的库会被直接记为最新基线，`V2` 等历史脚本都不会执行**；这类老库若确实缺列或仍是 `text` 类型，需人工比对结构后处理（见上文「基线」小节的取舍说明）。
- 两侧脚本的所有语句都幂等，重复执行安全。

> 版本号提示：这里的 `V2__legacy_convergence.sql` 与上面提到的、已删除的历史脚本 `V2__add_rate_limit_circuit_breaker_fields.sql` 只是编号撞车，内容无关。
>
> 核对老库收敛结果（PostgreSQL）：
> `SELECT column_name, udt_name FROM information_schema.columns WHERE table_name = 'service_instance' AND column_name IN ('tags', 'headers');`
> 两列都应已是 `jsonb`。

### H2 为什么是 `none`（不切 `validate`）

实测（H2 2.3.232 + Hibernate 6.6）：应用默认 URL 带 `DATABASE_TO_UPPER=FALSE`，对象建成**小写**（`PUBLIC.api_call_history`），而 Hibernate 的 schema 校验在 JDBC 元数据里按另一侧大小写去找 schema 名，一律报 `Schema-validation: missing table …` —— 用 JDBC 元数据探针确认 `getTables(cat, 'PUBLIC', …)` 命中、`'public'` 不命中，且 `default_schema=PUBLIC` 与 `jdbc_metadata_extraction_strategy=grouped` 都不解决。同一份脚本在**去掉**该模式的 H2 默认大小写下跑得通（实测：迁移 + 校验 + 启动、退出码 0），但那会让既有小写 H2 库全部失配、必须重建 —— 属破坏性变更，本步不做。

`update` 也不再保留（#1037）：建表已完全交给 Flyway；`update` 在同一库的第二次启动会逐表重新发 `CREATE TABLE`、被 H2 以 `already exists` 拒绝并刷出十余条 WARN 堆栈。因此 H2 在 Flyway 启用时 `ddl-auto` 被覆盖为 `none`；只有显式关闭 Flyway 的场景（如测试的 `application-test.yml` + `create-drop`）保持原有行为。

> ⚠️ 已知限制（与改造前一致，未变差）：≤v2.9.7 的老 H2 库若 `tags` 列曾被补成 `CLOB`，H2 无法就地转成 `json`，`V2` 不会修它（原先的 Java 组件在 H2 上也只打一条 WARN）。处理办法是删除该 H2 库文件让它重建。

### 写新迁移

- 已发布的脚本**不可再改**（Flyway 按校验和判定）；schema 变更请**两侧都**新增下一个版本号（当前最新为 `V31`，下一个是 `V32__…`）。
- 脚本只针对各自方言（PG 用 `jsonb` / `generated by default as identity`，H2 用 `json` / `TEXT` / `enum`）。
- 并发语义：Flyway 在 `flyway_schema_history` 上有自己的锁，多实例同时启动只有一个真正执行、其余等待 —— 已比「每个 Pod 都跑 DDL」安全。进一步做法是让迁移由先行的 K8s Job 跑完（见 `kubernetes.md`）。

## 从 H2 迁移数据到 PostgreSQL

> ⚠️ **下述步骤未在真实业务数据上端到端验证过**，请先在副本库上演练并逐表核对行数。

1. **先在 PG 上建好表结构**：以指向 PG 的 `DATABASE_URL` 启动一次应用 —— Flyway 会依次执行从 `V1` 起的全部迁移脚本把表建起来 —— 然后停掉。

2. **从 H2 逐表导出为 CSV**（在 H2 端执行）：

   ```sql
   CALL CSVWRITE('/tmp/export/api_call_history.csv', 'SELECT * FROM api_call_history');
   ```

3. **导入到 PostgreSQL**：

   ```bash
   psql -h pg.internal -U jairouter -d jairouter \
     -c "\copy api_call_history FROM '/tmp/export/api_call_history.csv' CSV HEADER"
   ```

4. **修正自增序列**（关键，容易漏）。表的 ID 用的是 `IDENTITY` 列，批量导入**不会**推进底层序列，后续插入会撞主键冲突：

   ```sql
   SELECT setval(pg_get_serial_sequence('api_call_history', 'id'),
                 COALESCE((SELECT MAX(id) FROM api_call_history), 1));
   ```

   对**每一张**有自增主键的表都要执行。

5. **核对**：逐表比对 H2 与 PG 的行数，并抽查关键实体（账号、API Key、角色权限）能否正常读出。

## 验证接入是否生效

1. **看启动日志**：数据源 URL 应为 `jdbc:postgresql://…`；若仍是 `jdbc:h2:file:…`，说明 `DATABASE_URL` 没被读到。
2. **查表**：

   ```sql
   SELECT table_name FROM information_schema.tables
   WHERE table_schema = 'public' ORDER BY table_name;
   ```

   应看到 32 张业务表（另有 Flyway 自己的 `flyway_schema_history`）。
3. **确认迁移已跑且没有失败记录**：

   ```sql
   SELECT version, description, type, success FROM flyway_schema_history ORDER BY installed_rank;
   ```

   空库应看到 `V1`–`V31` 共 31 行（`type = SQL`、`success = t`）；已有库（表已存在、无历史表）应看到一行 `BASELINE` 记录，其 `version` 为脚本目录最新版本（当前 `31`）、`type = BASELINE`、`success = t`。
4. **查索引是否齐全**（对照上一节的命名空间陷阱）：

   ```sql
   SELECT indexname FROM pg_indexes WHERE schemaname = 'public' ORDER BY indexname;
   ```

## 自动化测试

`PostgresCompatibilityIntegrationTest` 在**真实 PostgreSQL** 上验证跨库适配（全部实体建表、`EXTRACT(HOUR …)`、TEXT 大文本、JSON 列、IDENTITY 主键、`@Modifying` 原子自增、HQL `LIMIT`、索引名唯一性与索引实际存在性）。

它由环境变量门控，未开启时整类跳过：

```bash
export PG_TEST=true
export PG_TEST_URL="jdbc:postgresql://127.0.0.1:5432/postgres"
export PG_TEST_USERNAME=postgres
export PG_TEST_PASSWORD=postgres
./mvnw test -Dtest=PostgresCompatibilityIntegrationTest
```

CI（`.github/workflows/java-tests.yml`）已配 `postgres:16-alpine` 服务容器并设置了上述变量，且有一道「门控测试未被跳过」的校验——若该测试被跳过，CI 直接失败。

> 为什么不用 H2 的 `MODE=PostgreSQL`：兼容模式只覆盖语法子集，**验不出**方言函数、列类型、DDL 生成这些真实差异——而那正是跨库问题的所在（例如 `FUNCTION('HOUR', …)` 在 H2 可用、在 PG 无此函数）。

## 尚未覆盖的部分

以下内容**不在**当前支持范围内，横向扩展前需要单独处理：

- **H2 不切 `ddl-auto: validate`**：原因与实测证据见上文「H2 为什么是 `none`」，因此 H2 上 schema 漂移不会被启动期拦住。要上 validate，需先接受「既有小写 H2 库全部重建」这次破坏性改动。
- **≤v2.9.7 的老 H2 库若 `tags` 曾被补成 `CLOB`**：H2 无法就地转 `json`，需删除该库文件重建（与改造前一致）。
- 面向生产的多副本 K8s 部署制品（清单 / Helm、PodDisruptionBudget、迁移作业）见 issue #165。
