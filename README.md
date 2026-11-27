# 旅策 · AI 旅行攻略规划器

一个基于 Spring Boot 的 AI 旅行规划应用。输入目的地、日期、天数、偏好，后端调用大模型生成结构化的每日行程（含景点、餐饮、住宿、交通、天气、预算），支持 SSE 实时进度、伴游问答、PDF/PNG 导出。

## 功能特性

| 模块 | 说明 |
|------|------|
| 🤖 AI 行程生成 | 基于大模型生成每日结构化行程；未配置 API Key 时自动降级为 Demo 模式 |
| 📡 实时进度 | SSE 推送生成阶段进度，前端进度条可视化 |
| 🔄 反馈再生成 | 对不满意的天数/类型提交反馈，重新生成局部或全量行程 |
| 💬 AI 伴游 | 基于当前行程上下文的问答（离线关键词降级 + 在线 AI 增强） |
| 📍 高德地图集成 | POI 搜索、路径规划、实景图代理（解决混合内容与 Canvas 污染问题） |
| 🌤️ 和风天气 | 每日天气、温度区间、穿衣建议 |
| 💰 预算估算 | 交通/门票/餐饮/住宿分项汇总，人均与合计双口径 |
| 🏨 智能住宿 | 按天推荐酒店（高德评分 + AI 估算房价 + 到首景点距离） |
| 📄 导出 | PDF / PNG 两种格式，文件名含目的地与日期 |
| ⭐ 收藏 | 行程一键收藏/取消，列表置顶展示 |
| 👤 用户系统 | 注册/登录/会话 + 自动游客模式（未登录即绑定 guest 账号） |

## 技术栈

| 分类 | 技术 |
|------|------|
| 语言 | Java 17 |
| 框架 | Spring Boot 3.4.5 |
| Web | Spring Web / WebFlux (WebClient) |
| 持久化 | Spring Data JPA + H2 (默认) / MySQL (可选) |
| 安全 | BCryptPasswordEncoder + HttpSession |
| 校验 | Jakarta Validation |
| PDF | OpenHTMLToPDF (openhtmltopdf-pdfbox 1.0.10) |
| 构建 | Maven |
| 前端 | 原生 HTML / CSS / JS（无构建工具） |
| AI | OpenAI 兼容接口（默认 SiliconFlow + DeepSeek-V3.2） |
| 地图 | 高德开放平台 |
| 天气 | 和风天气 |

## 项目结构

```
travel-ai-planner2/
├── pom.xml
├── src/
│   ├── main/
│   │   ├── java/com/example/travel/
│   │   │   ├── TravelAiPlannerApplication.java   # 启动类
│   │   │   ├── auth/                             # 认证
│   │   │   │   ├── AuthController.java           # /api/auth/* 注册/登录/登出/当前用户
│   │   │   │   └── GuestSessionFilter.java       # 自动游客会话过滤器
│   │   │   ├── common/
│   │   │   │   └── ApiExceptionHandler.java      # 全局异常处理
│   │   │   ├── companion/                        # AI 伴游
│   │   │   │   ├── CompanionController.java      # /api/plans/{id}/ask
│   │   │   │   └── CompanionService.java        # 问答逻辑（在线+离线降级）
│   │   │   ├── config/
│   │   │   │   └── AppConfig.java                # 通用 Bean (WebClient.Builder, BCrypt)
│   │   │   ├── map/
│   │   │   │   ├── AmapService.java              # 高德 API 封装
│   │   │   │   └── PhotoController.java          # /api/photos 实景图代理
│   │   │   ├── plan/                             # 核心行程模块
│   │   │   │   ├── AiTravelService.java          # 生成策略接口
│   │   │   │   ├── DemoTravelService.java        # 离线降级实现
│   │   │   │   ├── OpenAiTravelService.java      # AI 实现（调用大模型）
│   │   │   │   ├── PdfExportService.java         # PDF / PNG 导出
│   │   │   │   ├── PlanBudget.java               # 预算计算器
│   │   │   │   ├── PlanLookup.java               # 行程归属校验+查询
│   │   │   │   ├── TravelModels.java             # 所有 record 数据模型
│   │   │   │   ├── TravelPlanController.java      # /api/plans/* 主接口
│   │   │   │   ├── TravelPlanEntity.java          # JPA 实体
│   │   │   │   ├── TravelPlanRepository.java      # JPA Repository
│   │   │   │   └── TravelPlanService.java         # 业务编排层
│   │   │   ├── progress/                         # 实时进度
│   │   │   │   ├── PlanProgressController.java    # /api/plans/progress/* SSE 端点
│   │   │   │   └── ProgressHub.java               # 任务进度总线
│   │   │   ├── user/
│   │   │   │   ├── User.java
│   │   │   │   └── UserRepository.java
│   │   │   └── weather/
│   │   │       └── QWeatherService.java           # 和风天气 API 封装
│   │   └── resources/
│   │       ├── static/                            # 前端静态资源
│   │       │   ├── index.html
│   │       │   ├── app.js
│   │       │   ├── styles.css
│   │       │   ├── detail.css
│   │       │   ├── polish.css
│   │       │   └── integrations.css
│   │       ├── application.yml                   # 默认配置（H2 + AI 开启）
│   │       └── application-mysql.yml             # MySQL 切换配置
│   └── test/
│       └── java/com/example/travel/
│           ├── EnhancementIntegrationTest.java
│           └── TravelFlowIntegrationTest.java
├── mvnw / mvnw.cmd
├── start.cmd / start-ai.cmd / start-ai.ps1       # Windows 便捷启动脚本
└── README.md
```

## 快速开始

### 环境要求

- JDK 17+
- Maven 3.8+（或使用项目自带的 `mvnw` / `mvnw.cmd`）

### 启动

```bash
# 使用 Maven Wrapper（推荐）
./mvnw spring-boot:run        # Linux / macOS
mvnw.cmd spring-boot:run      # Windows

# 或用系统 Maven
mvn spring-boot:run
```

启动后访问：http://localhost:8081

### 数据库切换

默认使用 H2 文件数据库，无需额外配置。切换到 MySQL：

```yaml
# application-mysql.yml（已预置）
spring:
  datasource:
    url: jdbc:mysql://localhost:3306/travel?useSSL=false&serverTimezone=Asia/Shanghai&characterEncoding=utf8
    username: root
    password: your-password
```

激活 MySQL profile 启动：

```bash
mvn spring-boot:run -Dspring-boot.run.profiles=mysql
```

### 配置 AI / 地图 / 天气 API

所有外部服务 Key 都在 `application.yml` 中配置：

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `app.ai.enabled` | `true` | 设为 `false` 可强制离线 Demo 模式 |
| `app.ai.base-url` | `${AI_BASE_URL:https://api.siliconflow.cn/v1}` | OpenAI 兼容接口 |
| `app.ai.api-key` | （需填入） | API Key |
| `app.ai.model` | `${AI_MODEL:deepseek-ai/DeepSeek-V3.2}` | 模型名称 |
| `app.amap.key` | （需填入） | 高德开放平台 Key |
| `app.qweather.key` | （需填入） | 和风天气 Key |

环境变量覆盖：

```bash
export AI_API_KEY=sk-xxx
export AI_MODEL=deepseek-ai/DeepSeek-V3
mvn spring-boot:run
```

## API 文档

所有接口以 `/api/` 为前缀，统一 JSON 响应，使用 HttpSession（Cookie）鉴权。

错误响应格式：
```json
{ "message": "错误描述" }
```

---

### 认证

#### POST /api/auth/register
注册并自动登录（创建会话）。

```json
{ "username": "alice", "password": "secret123" }
```
- 用户名规则：3-20 位字母/数字/下划线
- 密码规则：6-72 位
- 成功 → `201 Created` + `{ "id": 1, "username": "alice" }`
- 用户名重复 → `409 Conflict`

#### POST /api/auth/login
```json
{ "username": "alice", "password": "secret123" }
```
- 成功 → `{ "id": 1, "username": "alice" }`
- 失败 → `401 Unauthorized`

#### GET /api/auth/me
返回当前登录用户信息。未登录 → `401`。

#### POST /api/auth/logout
注销会话。`204 No Content`。

---

### 行程生成与管理

#### POST /api/plans
生成新行程。可选传 `taskId` 参数启用 SSE 进度推送。

请求体：
```json
{
  "destination": "东京",
  "startDate": "2026-03-15",
  "days": 5,
  "travelers": 2,
  "pace": "适中",
  "interests": ["美食", "购物", "历史"],
  "arrivalTransport": "飞机",
  "localTransport": "地铁",
  "requirements": "希望多安排一些自由购物时间",
  "accommodationPref": "商务酒店",
  "budgetTier": "中档"
}
```

响应 `PlanDetail`：
```json
{
  "id": 1,
  "request": { ... },          // 原始 GenerateRequest
  "plan": {
    "title": "东京5日精华之旅",
    "summary": "...",
    "days": [
      {
        "day": 1,
        "date": "2026-03-15",
        "theme": "初见东京",
        "weather": { "dayWeather": "晴", ... },
        "activities": [
          {
            "startTime": "09:00",
            "endTime": "11:00",
            "placeName": "浅草寺",
            "address": "...",
            "type": "景点",
            "estimatedCost": 0,
            "reason": "...",
            "tips": "...",
            "transportFromPrevious": {
              "mode": "步行",
              "distanceMeters": 500,
              "durationMinutes": 8,
              "estimatedCost": 0,
              "costMin": 0, "costMax": 0
            },
            "photoUrl": "https://..."
          }
        ],
        "dailyCost": 2000,
        "accommodation": {
          "poiId": "B0FFF...",
          "name": "东京湾酒店",
          "pricePerNight": 800,
          "rating": "4.5",
          ...
        }
      }
    ],
    "estimatedTotalCost": 15000,
    "notes": ["建议提前办理 Suica 卡"],
    "accommodation": { ... }
  },
  "createdAt": "2026-11-19T10:30:00",
  "favourite": false
}
```

#### GET /api/plans
获取当前用户的所有行程（列表视图）。

```json
[
  { "id": 1, "title": "东京5日精华之旅", "destination": "东京", "createdAt": "...", "favourite": false }
]
```

#### GET /api/plans/{id}
获取单个行程详情。

#### DELETE /api/plans/{id}
删除行程。`204 No Content`。

#### POST /api/plans/{id}/favourite
切换收藏状态。返回更新后的 `PlanDetail`。

#### POST /api/plans/{id}/regenerate
根据反馈重新生成行程。可选传 `taskId` 启用 SSE 进度。

请求体：
```json
{
  "unsatisfiedDays": [2, 3],
  "unsatisfiedTypes": ["餐饮", "购物"],
  "feedback": "希望 D3 少走路，D2 餐厅太贵",
  "maxDistanceKm": 2,
  "maxBudget": 3000,
  "dayStartTime": "09:00",
  "dayEndTime": "20:00"
}
```

#### GET /api/plans/{id}/export.pdf
导出 PDF 文件。响应头含 `Content-Disposition` 附件下载。

#### GET /api/plans/{id}/export.png
导出 PNG 图片。适合分享到社交媒体。

---

### 实时进度（SSE）

#### GET /api/plans/progress/new
创建新任务，返回 `taskId`：
```json
{ "taskId": "a1b2c3d4e5f6..." }
```

#### GET /api/plans/progress/{taskId}
SSE 流端点。客户端订阅后，后端在生成过程中推送进度事件。

事件格式（type 为 `stage` 或 `complete` 或 `fail`）：
```
event: stage
data: {"percent": 42, "message": "正在调用大模型生成行程"}
```

#### DELETE /api/plans/progress/{taskId}
手动关闭任务订阅。

**典型流程**：前端先调用 `/progress/new` 拿到 `taskId`，订阅 SSE 端点，然后调用生成接口时带上 `?taskId=xxx`。生成完成后 SSE 自动结束。

---

### AI 伴游

#### POST /api/plans/{id}/ask
向当前行程的 AI 伴游提问。

请求体：
```json
{
  "question": "这趟行程大概要花多少钱？",
  "history": [
    { "role": "user", "content": "D3 有什么适合带小孩的活动？" },
    { "role": "assistant", "content": "D3 安排了..." }
  ]
}
```

响应：
```json
{
  "answer": "合计约 15000 元，2 人同行人均约 7500 元。构成：交通 4000、门票 2000、餐饮 6000、住宿 3000（4 晚）。\n逐日：\n· D1（2026-03-15）：约 2500 元\n...",
  "mode": "ai",
  "suggestions": ["这趟行程大概要花多少钱？", "哪天最适合带老人小孩？", "下雨的话怎么调整？", "帮我把餐饮安排列出来"]
}
```

- `mode` 字段：`"ai"` 表示在线 AI 回答，`"local"` 表示离线关键词匹配降级
- AI 不可用时自动降级为离线模式，不会让请求失败
- `history` 可选，最多保留最近 12 轮对话

---

### 实景图代理

#### GET /api/photos?u={url}
代理高德 POI 实景图。

为什么要代理？
1. 高德图片通常是 HTTP，HTTPS 页面直接引用触发混合内容拦截
2. 跨域图片会污染 Canvas，导致导出图片功能失败
3. 统一缓存策略（7 天公共缓存），减少重复下载

安全限制：只允许 `amap.com` / `autonavi.com` 域名，拒绝带用户信息的 URL，最大 6MB。

---

## 数据模型

### User

| 字段 | 类型 | 说明 |
|------|------|------|
| id | Long | 主键 |
| username | String | 唯一用户名 |
| passwordHash | String | BCrypt 加密 |

### TravelPlanEntity

| 字段 | 类型 | 说明 |
|------|------|------|
| id | Long | 主键 |
| owner | User | 外键，归属用户 |
| title | String | 攻略标题 |
| destination | String | 目的地 |
| requestJson | String (Lob) | 生成参数 JSON |
| planJson | String (Lob) | 完整行程 JSON |
| createdAt | LocalDateTime | 创建时间 |
| favourite | boolean | 收藏标记 |

### GenerateRequest

| 字段 | 类型 | 约束 | 说明 |
|------|------|------|------|
| destination | String | 非空，≤60 | 目的地 |
| startDate | LocalDate | 未来或今天 | 出发日期 |
| days | int | 1-10 | 行程天数 |
| travelers | int | 1-20 | 同行人数 |
| pace | String | 非空 | 节奏（轻松/适中/紧凑） |
| interests | List\<String\> | ≤10 项 | 兴趣偏好 |
| arrivalTransport | String | 非空 | 大交通方式 |
| localTransport | String | 非空 | 市内交通方式 |
| requirements | String | ≤300 | 补充要求 |
| accommodationPref | String | ≤20 | 住宿偏好 |
| budgetTier | String | ≤10 | 预算档位 |

### TravelPlan

| 字段 | 类型 | 说明 |
|------|------|------|
| title | String | 攻略标题 |
| summary | String | 攻略摘要 |
| days | List\<DayPlan\> | 每日行程 |
| estimatedTotalCost | int | AI 给出的活动费用合计（不含住宿） |
| notes | List\<String\> | 出发前提醒 |
| accommodation | Accommodation | 第一天住宿（兼容旧前端） |

### DayPlan

| 字段 | 类型 | 说明 |
|------|------|------|
| day | int | 第几天（1-based） |
| date | String | 具体日期 |
| theme | String | 当日主题 |
| weather | WeatherInfo | 当日天气 |
| activities | List\<Activity\> | 当天活动列表 |
| dailyCost | int | 当日合计费用 |
| accommodation | Accommodation | 当日入住酒店（最后一天为空） |

### Activity

| 字段 | 类型 | 说明 |
|------|------|------|
| startTime | String | 开始时间（HH:mm） |
| endTime | String | 结束时间 |
| poiId | String | 高德 POI ID |
| placeName | String | 地点名称 |
| address | String | 地址 |
| longitude | String | 经度 |
| latitude | String | 纬度 |
| type | String | 类型（景点/餐饮/交通...） |
| estimatedCost | int | 预估费用 |
| reason | String | 推荐理由 |
| tips | String | 实用提示 |
| transportFromPrevious | TransportAdvice | 从上一个地点过来的交通建议 |
| photoUrl | String | 实景图 URL |

## 核心设计

### 双模式生成（AI + Demo 降级）

`AiTravelService` 是接口，有两个实现：
- `OpenAiTravelService` —— 调用大模型，要求配置 `app.ai.api-key`
- `DemoTravelService` —— 内置模板化行程，无外部依赖

启动时根据 `app.ai.enabled` 和 `app.ai.api-key` 自动选择。即使 AI 模式下，请求失败也会在伴游问答处自动降级为离线回答。

### 会话即用户

认证方案不使用 JWT，而是传统 HttpSession + Cookie。好处：
- 前端无需处理 Token 存储与刷新
- `GuestSessionFilter` 在任何未登录请求时自动把会话绑定到共享的 `guest` 账号
- 用户体验零门槛：打开页面直接能用，想收藏/分享再注册

### 进度总线（ProgressHub）

`ProgressHub` 是一个线程安全的内存注册表：
- 生成/重新生成前，业务层先 `bind(taskId)`
- 执行中调用 `stage(percent, message)` 推送进度
- 完成/失败调用 `complete` / `fail` 推送终态
- SSE 订阅方通过 `register(taskId, userId, emitter)` 加入

SSE 超时 10 分钟，与 AI 超时配置在同一量级。

### 预算统一口径

所有费用显示（行程页面、伴游问答、PDF 导出）都通过 `PlanBudget.of(plan)` 计算：
- 交通：各活动间 `transportFromPrevious.estimatedCost` 累加 + 大交通估算
- 门票：景点类 `estimatedCost` 累加
- 餐饮：餐饮类 `estimatedCost` 累加
- 住宿：按天 `accommodation.pricePerNight * (days-1)`

避免多处硬编码导致显示不一致。

### 实景图代理

`PhotoController` 白名单校验 + 大小限制，解决了三个问题：
1. HTTP→HTTPS 混合内容拦截
2. 跨域 Canvas 污染（阻止导出图片）
3. 统一 7 天公共缓存

这是典型的"后端帮前端擦屁股"，但在导出场景下至关重要。

## 部署

### 本地运行（H2）

```bash
mvn spring-boot:run
# 访问 http://localhost:8081
```

### 打包

```bash
mvn clean package -DskipTests
# 产出 target/travel-ai-planner2-0.2.0-SNAPSHOT.jar
java -jar target/travel-ai-planner2-0.2.0-SNAPSHOT.jar
```

### MySQL 生产部署

```bash
mvn clean package -DskipTests
java -jar target/travel-ai-planner2-0.2.0-SNAPSHOT.jar \
  --spring.profiles.active=mysql \
  --spring.datasource.url=jdbc:mysql://your-host:3306/travel \
  --spring.datasource.username=appuser \
  --spring.datasource.password=secret \
  --app.ai.api-key=sk-xxx \
  --app.amap.key=xxx \
  --app.qweather.key=xxx
```

## 测试

```bash
mvn test
```

两个集成测试覆盖：
- `TravelFlowIntegrationTest` — 完整行程生成→列表→查询→删除流程
- `EnhancementIntegrationTest` — 导出、伴游问答、重新生成等增强功能

测试使用 MockMvc + H2，不依赖外部 API。

## 注意事项

1. **API Key 安全** — `application.yml` 中当前是硬编码的开发 Key，生产部署请用环境变量或配置中心注入，不要提交到 Git
2. **H2 文件锁** — H2 文件数据库在同一路径多实例启动会冲突，`AUTO_SERVER=TRUE` 已开启，生产建议切换 MySQL
3. **SSE 与代理** — 若部署在 Nginx 后，需要添加 `proxy_buffering off` 让 SSE 流实时推送
4. **PDF 中文字体** — OpenHTMLToPDF 默认不支持中文，若导出 PDF 出现乱码，需要在 HTML 模板中嵌入中文字体（项目已处理或可自行扩展）
5. **AI 超时** — 默认 180 秒，若使用更慢的模型可通过 `app.ai.timeout-seconds` 调整

## 版本历史

| 版本 | 说明 |
|------|------|
| 0.2.0-SNAPSHOT | 当前版本：支持按天住宿推荐、费用分项、SSE 实时进度、伴游问答、PDF/PNG 导出 |
| 0.1.x | 基础行程生成与管理 |