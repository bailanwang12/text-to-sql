# 当前架构说明

## 1. 项目定位

这是一个基于 Spring Boot 的 Text-to-SQL 数据问答服务。用户以自然语言提出查询需求，服务先执行三阶段 Schema Linking：锁定目标表、在目标表内定位字段、用新的检索证据独立校验字段；仅在校验通过后，才调用智谱应用生成 SQL 和目标数据库名，最后在 KingbaseES 中执行查询并返回格式化结果。

当前代码以“Java 服务直连智谱 API”为核心，不依赖 Nacos，也不调用独立的 Python 知识检索服务。

## 2. 技术栈

| 类别 | 当前实现 |
| --- | --- |
| 运行时 | Java 17、Spring Boot 3.2.4 |
| Web 层 | Spring MVC、`RestTemplate` |
| 数据访问 | Spring JDBC、`JdbcTemplate`、HikariCP |
| 数据库 | 人大金仓 KingbaseES V8R6（本地 JDBC 驱动） |
| AI 与知识库 | 智谱知识库检索 API、GLM-4 Flash、智谱应用 Agent API |
| 前端 | Vue 3、Element Plus、原生 Fetch |
| 构建 | Maven |

## 3. 系统结构

```text
浏览器（Vue 3 / Element Plus）
    |
    | POST /api/chat  { "userMessage": "..." }
    v
ChatController
    v
ChatService
    |
    +--> KnowledgeRetrieveService
    |      |
    |      +--> 阶段一：检索候选 Schema 文档片段，模型选择目标表
    |      |
    |      +--> 阶段二：以目标表为硬约束重新检索，并定位字段与语义问题
    |      |
    |      +--> 阶段三：以纯业务语义重新检索，用独立证据校验字段
    |      |
    |      +--> Java 精确过滤：仅保留 XLSX 行内表名与 targetTable 完全一致的片段
    |
    +--> 智谱应用 Agent API：生成 SQL、DataBase、RecommendedSentence
    |
    +--> DynamicSqlExecutor
           |
           +--> DynamicDataSourceManager：按数据库名创建并缓存连接池
           |
           +--> KingbaseES：执行查询
    |
    v
格式化为文本响应（已校验的问题和参考字段、SQL、查询结果、数据库名、推荐问题）
    v
前端正则解析并以表格展示
```

## 4. 请求处理流程

1. 前端从 `index.html` 调用 `POST /api/chat`，请求体为 `{"userMessage": "用户问题"}`。
2. `ChatController` 将问题交给 `ChatService.processChat()`。
3. 阶段一：`KnowledgeRetrieveService` 使用原始问题检索最多 20 个片段，GLM-4 Flash 只能从已解析的候选表名中选择 `targetTable`；选表以核心指标/业务对象为主、时间维度为辅，并且必须给出可由 Java 验证的指标字段证据。置信度不足、表名不在证据中或只有时间字段证据时即停止。
4. 阶段二：服务以 `targetTable + 原始问题` 再次检索。Java 按规范化后的表名精确过滤片段，再由模型输出字段绑定和不含物理字段名的语义改写问题。
5. 阶段三：服务以 `targetTable + 语义改写问题` 进行新的检索，仍执行精确表过滤；模型用这批独立证据校验第二阶段候选字段。任何字段缺少证据、表不一致或时间表达被改写时，流程停止。
6. 通过校验后，Java 固定渲染“问题＋参考信息”，其内容是最终 SQL Agent 唯一可用的 Schema 上下文。
7. `ChatService` 从 Agent 返回的 `msg` 文本中提取 `SQL`、`DataBase` 和 `RecommendedSentence` 字段。
8. `DynamicDataSourceManager` 以配置的主机、端口、用户名和密码，加上 Agent 返回的数据库名，按需创建并缓存 Hikari 连接池。
9. `DynamicSqlExecutor` 用 `JdbcTemplate.queryForList()` 执行 SQL。
10. 后端将已校验的 Schema 信息、SQL、JSON 查询结果、数据库名和推荐问题拼装为文本响应。
11. 前端通过正则提取已验证的 Schema Linking 摘要、SQL、结果集和数据库名；若结果集是 JSON 数组，则使用 Element Plus 表格展示。

## 5. 关键目录与文件

| 文件 | 职责 |
| --- | --- |
| `src/main/java/com/example/texttosql/TextToSqlApplication.java` | Spring Boot 启动入口 |
| `src/main/java/com/example/texttosql/controller/ChatController.java` | `POST /api/chat` REST 接口 |
| `src/main/java/com/example/texttosql/service/ChatService.java` | 编排三阶段 Schema Linking、Agent 调用、SQL 提取、执行与响应格式化 |
| `src/main/java/com/example/texttosql/service/KnowledgeRetrieveService.java` | 三阶段检索、表名硬过滤、模型字段定位与独立证据校验 |
| `src/main/java/com/example/texttosql/dto/SchemaField.java` | 已关联的物理表字段及业务含义 |
| `src/main/java/com/example/texttosql/dto/SchemaLinkingResult.java` | 已验证 Schema 的唯一输出及固定展示格式 |
| `src/main/java/com/example/texttosql/service/DynamicDataSourceManager.java` | 创建并缓存不同数据库名对应的 Hikari 数据源 |
| `src/main/java/com/example/texttosql/service/DynamicSqlExecutor.java` | 在指定数据源执行 SQL |
| `src/main/java/com/example/texttosql/dto/` | 智谱知识库、模型和应用 Agent 的请求/响应 DTO |
| `src/main/resources/application.yml` | 服务端口、KingbaseES、智谱 API 配置 |
| `src/main/resources/static/index.html` | 聊天页面及响应解析、表格渲染逻辑 |
| `src/main/resources/static/config.js` | 前端 API 地址配置 |
| `lib/kingbase8-8.6.jar` | KingbaseES JDBC 驱动 |

## 6. 配置与运行

服务默认监听 `8081` 端口，前端默认访问 `http://localhost:8081/api/chat`。

启动前需要确保以下外部资源可用：

- KingbaseES 数据库可访问；
- 智谱 API Key、知识库 ID 和应用 ID 配置有效；
- 本地 JDK 为 17，且 Maven 能解析项目依赖。

```bash
mvn clean package -DskipTests
java -jar target/text-to-sql-0.0.1-SNAPSHOT.jar
```

开发时也可使用：

```bash
mvn spring-boot:run
```

## 7. 与旧架构说明的差异

旧说明中提到的 Nacos、`pythonservice`、Python Flask 项目、MyBatis Mapper 和 `8088` 端口，不是当前代码的运行链路。

当前实现的变更如下：

| 旧方式 | 当前方式 |
| --- | --- |
| 8088 端口 | 8081 端口 |
| Nacos 服务发现 | 不使用服务发现 |
| 调用 Python `/knowledge/retrieve` | Java 直连智谱知识库检索 API |
| Python 服务使用模型精炼上下文 | `KnowledgeRetrieveService` 调用 GLM-4 Flash 精炼上下文 |
| MyBatis `TextToSqlMapper` | `JdbcTemplate` + 动态 Hikari 数据源 |
| 固定 `spring.datasource` | 根据 Agent 返回的 `DataBase` 选择目标数据库 |

## 8. 当前约束与注意事项

- 只有 `SchemaLinkingResult.verified()` 为真时才会调用最终 SQL Agent；检索或校验失败会直接返回“Schema 证据不足”，不会回退为跨表检索。
- 表名硬约束依赖每条 XLSX 行都包含可解析的“表名：实际表名”。缺失、含多张表或与 `targetTable` 不完全一致的片段都会被丢弃。
- 第二阶段的语义改写禁止出现物理字段名；第三阶段重新检索后才会拿到候选字段，用以避免“模型验证自己”的确认偏差。
- Agent 输出必须包含可提取的 `SQL`、`DataBase` 和 `RecommendedSentence` 字段；后端目前通过文本位置提取，输出格式变化会影响解析。
- 后端返回的是带有中文分段标签的纯文本，前端再通过正则解析；前后端的分段标签必须保持一致。
- 动态数据源的数据库名来自 Agent 输出，但数据库主机和账号来自服务端配置。
- SQL 会直接交由 JDBC 执行。生产环境应限制为只读查询、使用最小权限数据库账号，并增加接口鉴权与访问控制。
- API 密钥和数据库密码不应长期明文保存在配置文件或默认注解值中，建议改为环境变量或专用密钥管理方案。
