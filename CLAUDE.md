# CLAUDE.md

## 项目概述

这是一个 **Text-to-SQL** 应用（Spring Boot 3.2.4 / Java 17），将自然语言问题转换为 SQL 查询，在人大金仓 KingbaseES V8R6 数据库上执行，并返回格式化结果。它与一个 Python 微服务协同工作，该微服务通过 RAG（检索增强生成）提供数据库 Schema 上下文。

## 构建与运行

```bash
# 首次使用：复制配置模板并填写（application.yml 已被 .gitignore 忽略）
cp src/main/resources/application.yml.example src/main/resources/application.yml

# 构建
mvn clean package -DskipTests

# 运行（依赖：Nacos 127.0.0.1:8848、KingbaseES（地址见 application.yml）、Python 服务 :5000）
mvn spring-boot:run
# 或者
java -jar target/text-to-sql-0.0.1-SNAPSHOT.jar
```

服务启动在 **8088 端口**。

## 架构

```
浏览器 (index.html)
    │ POST /api/chat {"userMessage": "..."}
    ▼
ChatController.java
    │
    ▼
ChatService.java
    │
    ├─1. enrichWithSchemaContext()  — 获取 Schema 上下文
    │     └─ POST http://pythonservice/knowledge/retrieve   (通过 Nacos 负载均衡调用 Python 微服务)
    │
    ├─2. callZhipuAgent()  — 调用智谱 AI 生成 SQL
    │     └─ POST https://open.bigmodel.cn/api/llm-application/open/v3/application/invoke
    │
    ├─3. 解析响应 → 提取 SQL、数据解释、推荐问题
    │
    ├─4. TextToSqlMapper.executeDynamicSql(sql)  — 执行 SQL
    │     └─ JDBC → KingbaseES V8R6 (<数据库地址>:<端口>/<数据库名>)
    │
    └─5. 格式化结果 → 返回浏览器
```

## 关键文件

| 文件 | 用途 |
|------|------|
| `src/main/java/.../controller/ChatController.java` | REST 接口 `POST /api/chat` |
| `src/main/java/.../service/ChatService.java` | 核心业务逻辑：Schema 增强 → AI 调用 → SQL 执行 → 格式化 |
| `src/main/java/.../mapper/TextToSqlMapper.java` | MyBatis Mapper，执行动态 SQL |
| `src/main/java/.../config/RestTemplateConfig.java` | 两个 RestTemplate Bean（负载均衡的用于 Python 服务，普通的用于智谱 API） |
| `src/main/java/.../dto/` | 聊天和智谱 Agent 的请求/响应 DTO |
| `src/main/resources/application.yml` | 应用配置（数据库、Nacos、智谱凭证、Python 服务地址） |
| `src/main/resources/static/index.html` | Vue 3 + Element Plus 前端页面 |
| `lib/kingbase8-8.6.jar` | 本地 KingbaseES JDBC 驱动（不在 Maven 中央仓库） |

## 外部依赖

- **Nacos** (127.0.0.1:8848) — 服务发现与注册，本应用注册为 `javaService`
- **KingbaseES V8R6** (<数据库地址>:<端口>/<数据库名>) — 被查询的数据库
- **智谱 AI** — 云端 Agent，负责 NL→SQL 转换 (`open.bigmodel.cn`)
- **Python 微服务** (`pythonservice`) — Schema 知识检索，详见下文

## 关联项目：zhipu_database（Python 微服务）

**路径：** 独立仓库，本地路径以实际克隆位置为准

这个 Python (Flask) 服务是本 Java 应用依赖的 **Schema 知识层**。它不直接连接数据库——而是搜索包含金仓数据库 Schema 文档的智谱知识库。

### 两个项目如何协作

1. 用户提出自然语言问题 → Java `ChatService` 调用 Python 服务的 `POST /knowledge/retrieve`
2. Python 服务搜索智谱知识库，获取相关表/字段信息
3. Python 服务使用 GLM-4.7 将原始片段提炼为结构化的 `schema.table.column(中文含义)` 格式
4. Java 服务将 Schema 上下文注入发送给智谱 Agent 的提示词中，用于 SQL 生成

### Python 服务接口

| 方法 | 路径 | 说明 |
|--------|------|------|
| `GET` | `/health` | 健康检查 |
| `POST` | `/knowledge/retrieve` | Schema 检索。请求体：`{"query": "...", "top_k": 9}` → 响应：`{"code": 200, "data": {"context": "...", "chunks": [...]}}` |

### Python 服务关键文件

| 文件 | 用途 |
|------|------|
| `main.py` | Flask 应用：`/health` 和 `/knowledge/retrieve` 接口，智谱知识检索 + GLM-4.7 提炼 |
| `register.py` | Nacos 注册，以 `pythonservice` 注册到 `127.0.0.1:5000`，并维持心跳 |
| `requirements.txt` | `flask>=3.0`, `httpx>=0.27`, `zhipuai>=2.0` |

### 运行 Python 服务

```bash
cd <zhipu_database 项目目录>
pip install -r requirements.txt
python main.py
# 在 5000 端口启动，自动注册到 Nacos
```

## 端到端数据流

```
用户提问 → 浏览器 → Java /api/chat
  → Python /knowledge/retrieve（获取 Schema 上下文）
  → 智谱 Agent（结合 Schema 上下文生成 SQL）
  → KingbaseES（执行 SQL）
  → 格式化结果（SQL + 数据 + 解释 + 推荐问题）→ 浏览器展示
```
