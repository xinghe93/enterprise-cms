# EnterpriseCMS 企业内容管理系统

四人小组课程设计项目（Java 框架技术（一）），基于 Spring Boot 4 + MyBatis-Plus + Vue 3 + MySQL 8.4 + Redis 的企业级 CMS：文章内容管理、审核发布工作流、标签/分类、权限体系与操作审计。

## 技术栈

| 层 | 技术 |
| --- | --- |
| 后端 | JDK 25、Spring Boot 4.1.1、Spring MVC、MyBatis-Plus 3.5.17、Bean Validation |
| 前端 | Vue 3、Vite、Element Plus、Pinia、Vue Router |
| 数据库 | MySQL 8.4（Docker `mysql8`），字符集 `utf8mb4` |
| 缓存/会话 | Redis 8（Docker `redis`），Bearer Token 会话 + 门户业务缓存 |
| 构建 | Maven Wrapper（`backend/mvnw`，首次运行需联网下载 Maven 3.10.0；离线环境用本机 `mvn`） |

## 目录结构

```
enterprise-cms/
├── backend/                 # Spring Boot 后端（com.xinghe.cms）
│   ├── src/main/java/.../   # auth/user/permission/content/review/log/common
│   ├── src/main/resources/  # application.yaml、mapper XML
│   └── src/test/java/       # 单元/控制器/集成测试
├── frontend/                # Vue 3 前端（工作空间、门户、审核、日志等页面）
├── database/                # 建表脚本 + 唯一数据快照（按 001→006 导入）
├── docs/                    # 接口契约、协作约定与各模块交付说明
│   └── api/                 # OpenAPI 与接口清单
└── AGENTS.md                # 团队协作与 AI 使用约定
```

## 环境要求

- JDK 25（`JAVA_HOME` 指向 JDK 25）
- Node.js 22.12+ 或 24+（`.nvmrc` 为 24；`package.json` engines 为 `^22.12.0 || >=24.0.0`）
- MySQL 8.4（Docker 容器名 `mysql8`，端口 3306）
- Redis 8（Docker 容器名 `redis`，端口 6379，团队环境带密码）

## 快速开始

### 1. 启动依赖

```powershell
docker start mysql8 redis
```

### 2. 初始化数据库（顺序不可颠倒）

六个脚本的职责已彻底分离：**001 建库建表、002~004 为空脚本、005 只建缓存版本表、006 是唯一的数据插入脚本。**

```powershell
# ① 建库建表（12 张业务表）
docker exec -i -e MYSQL_PWD=<root 密码> mysql8 mysql -uroot --default-character-set=utf8mb4 < database/001_init.sql
# ②~④ 历史种子脚本，已改为空脚本（只切库、不插数据），保留是为了执行顺序不断档
docker exec -i -e MYSQL_PWD=<root 密码> mysql8 mysql -uroot --default-character-set=utf8mb4 < database/002_seed_permission_baseline.sql
docker exec -i -e MYSQL_PWD=<root 密码> mysql8 mysql -uroot --default-character-set=utf8mb4 < database/003_seed_user_baseline.sql
docker exec -i -e MYSQL_PWD=<root 密码> mysql8 mysql -uroot --default-character-set=utf8mb4 < database/004_seed_review_log_demo.sql
# ⑤ 门户缓存版本表（只建表；启用 CMS_CONTENT_CACHE_ENABLED=true 时需要）
docker exec -i -e MYSQL_PWD=<root 密码> mysql8 mysql -uroot --default-character-set=utf8mb4 < database/005_portal_cache_revision.sql
# ⑥ 唯一的数据插入脚本（24 账号、65 文章、47 审核、168 标签关联、222 操作日志等）
docker exec -i -e MYSQL_PWD=<root 密码> mysql8 mysql -uroot --default-character-set=utf8mb4 < database/006_snapshot_current_data.sql
```

脚本均含 `USE enterprise_cms;`；`spring.sql.init.mode=never`，应用启动不会自动建表。`006` **不可重复执行**，完整说明见 [database/README.md](database/README.md)。

### 3. 启动后端

```powershell
cd backend
$env:SPRING_DATASOURCE_PASSWORD="<MySQL root 密码>"
$env:SPRING_DATA_REDIS_PASSWORD="<Redis 密码>"
mvn spring-boot:run          # 或 mvn -Dmaven.test.skip=true clean package 后 java -jar target/...
```

默认端口 8080。业务时间由连接池强制会话时区 `Asia/Shanghai`，无需设置 `TZ`；目标 MySQL 需已导入时区表 `mysql.time_zone_name`。

### 4. 启动前端

```powershell
cd frontend
npm ci
npm run dev
```

## 默认账号（来自 `006` 数据快照）

| 账号 | 密码 | 角色 |
| --- | --- | --- |
| admin | `123456` | 系统管理员 |
| editor | `123456` | 内容编辑 |
| reviewer | `123456` | 审核员 |
| staff | `123456` | 普通员工 |

`006` 中另有 20 个演示员工账号（密码同为 `123456`），其中 1 个为停用状态，用于演示状态校验。

系统不提供公开注册，账号由管理员在「员工管理」中创建。

## 测试

```powershell
# 后端全量（本机 JDK25 需带 Mockito javaagent，否则 Mockito 测试会初始化失败）
cd backend
$env:SPRING_DATASOURCE_PASSWORD="<MySQL root 密码>"
mvn -B -o clean verify -DargLine="-javaagent:$env:USERPROFILE\.m2\repository\org\mockito\mockito-core\5.23.0\mockito-core-5.23.0.jar -Dnet.bytebuddy.experimental=true"

# 前端
cd frontend
npm test
npm run build
```

2026-11-29 在 `dev 6d2fed4` 实测：后端 **840 / 840**、前端 **135 / 135**，构建通过。

## 文档索引

| 文档 | 内容 |
| --- | --- |
| [docs/api/接口清单.md](docs/api/接口清单.md) | 57 个接口、权限码与默认角色基线 |
| [docs/api/enterprise-cms.openapi.json](docs/api/enterprise-cms.openapi.json) | OpenAPI 3.0 契约（Apifox 导入用） |
| [docs/接口与协作约定 V1.0.md](docs/接口与协作约定%20V1.0.md) | ID/时间/响应/权限/事务等跨模块约定 |
| [docs/跨模块服务接口 V1.0.md](docs/跨模块服务接口%20V1.0.md) | 跨模块 Java 服务签名 |
| [docs/四人协作开发指南 V1.0.md](docs/四人协作开发指南%20V1.0.md) | 环境、分支、提交与协作流程 |
| [docs/D模块交付与验收说明.md](docs/D模块交付与验收说明.md) | 审核/发布/日志模块验收步骤 |
| [docs/B模块交付与验收说明.md](docs/B模块交付与验收说明.md) | 权限模块验收说明 |
| [docs/操作日志说明.md](docs/操作日志说明.md) | 审计日志实现、种子与隔离库复验 |
| [docs/Redis门户缓存.md](docs/Redis门户缓存.md) | 门户缓存启用方式、失效策略与验证 |
| [database/README.md](database/README.md) | 脚本顺序、E-R 图、索引与时区约定 |

## 分支约定

`main`（验收基线）← `dev`（集成分支）← `feature/<模块>/<功能>`；一功能一分支一 PR，经组长评审后合入 `dev`。
