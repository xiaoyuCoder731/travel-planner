# 第二版增强说明（ENHANCEMENTS）

本文件按模块记录第二版做了什么、为什么这么做、关键代码在哪，以及可以直接写进课程报告/简历的表述。

## 0. 总体原则

| 原则 | 具体做法 |
|---|---|
| 不破坏第一版 | 原同步接口 `POST /api/plans`、`POST /api/plans/{id}/regenerate` 的路径、请求体、响应体完全不变 |
| 不用爬虫、不用 Cookie | 外部数据只有三类：OpenAI 兼容大模型、高德 Web 服务 API、和风天气 API |
| 零前端构建 | 仍然是原生 HTML/CSS/JS，没有 Node、没有 npm、没有打包步骤 |
| 演示模式必须能跑 | 没有配置任何 Key 时，进度、预算、问答、偏好、分享全部可用（问答走离线规则回答） |

## 1. 真实生成进度（SSE）

**做什么**：把前端"每秒换一条假文案"改成后端真实阶段推送。

**关键代码**
- `progress/ProgressHub.java`：任务看板。`register(taskId, userId, SseEmitter)` 绑定连接；`bind(taskId)` / `unbind()` 用 `ThreadLocal` 让深层服务无需层层传参就能发事件；`stage(progress, message)` 推阶段；`complete/fail/close` 收尾。
- `progress/PlanProgressController.java`：`GET /api/plans/progress/new` 申请任务号，`GET /api/plans/progress/{taskId}`（`text/event-stream`）订阅，`DELETE` 主动关闭。
- `plan/TravelPlanService.java`、`plan/OpenAiTravelService.java`：在"地点与天气数据已就绪""逐日规划中""合并保存"等处埋点。

**设计取舍**
- 用 `SseEmitter` 而不是 WebSocket：单向推送足够，且不需要额外协议升级配置。
- 任务号由 `GET progress/new` 预分配，前端拿到后自己拼进 `POST /api/plans?taskId=xxx`，避免"先发请求才知道 taskId"的竞态。
- `belongsTo` 校验 taskId 与当前登录用户绑定，防止订阅别人的进度。

## 2. AI 伴游问答

**做什么**：攻略生成后可就地追问（"这店适合带孩子吗""预算大概多少""想换一个景点"）。

**关键代码**：`companion/CompanionService.java`（`ask(userId, planId, AskRequest)`）、`companion/CompanionController.java` → `POST /api/plans/{id}/ask`。

**设计取舍**
- 复用现有 `app.ai.*` 配置和 `WebClient`，不新增依赖。
- 上下文不是把整个 JSON 丢给模型，而是先压成"每天 时间/地点/花费/理由"的紧凑文本，控制 token。
- 没有 Key 时走离线规则：按关键词（预算、天气、带娃、交通）检索行程字段拼出答案，并标注 `mode=demo`，前端显示"演示模式"角标。
- 支持多轮 `history`，但只保留最近若干轮，避免无限增长。

## 3. 预算明细与可视化

**做什么**：把攻略里的 `estimatedCost` 按 餐饮/门票/市内交通/其他 聚合，给出每日柱状与分类占比。

**关键代码**：`budget/BudgetService.java`（`build(plan)`，返回 `total / knownTotal / unknownCount / categories / daily / hints`）、`budget/BudgetController.java` → `GET /api/plans/{id}/budget`。

**设计取舍**
- 分类靠活动 `type` 推断，不额外建表 —— 第一版的数据模型没有费用分类字段，加字段会破坏兼容。
- 显式区分 `knownTotal` 与 `unknownCount`：有 4 项活动没给费用时，提示"实际支出可能更高"，而不是假装精确。
- 图表用 Canvas 手绘（`enhance.js` 里的 `drawBudgetChart`），不引 Chart.js。

## 4. 用户偏好记忆

**做什么**：把上次填的偏好存下来，下次进页面自动预填，并在生成时注入 Prompt。

**关键代码**：`preference/UserPreferenceEntity.java`（JPA，`userId` 唯一）、`UserPreferenceRepository.java`、`UserPreferenceService.java`、`PreferenceController.java` → `GET/PUT/DELETE /api/preferences`。

**设计取舍**
- 单独一张表而不是塞进 `User`：用户实体属于鉴权模块，加字段会让登录链路和业务耦合。
- `planCount` 记录已生成次数，未来可做"按使用强度调参"。
- 注入方式是在 Prompt 末尾追加一段"用户历史偏好"提示，不改原有 Prompt 主体结构。

## 5. 只读分享

**做什么**：生成一条 `token` 链接，别人不登录也能看攻略。

**关键代码**：`share/ShareLinkEntity.java`、`ShareLinkRepository.java`、`ShareController.java` → `POST/DELETE /api/plans/{id}/share`、`GET /api/share/{token}`（无鉴权）；前端 `share.html` + `share.js`。

**设计取舍**
- token 用 `SecureRandom` 生成 32 位十六进制，不猜 ID；分享只暴露 `title/destination/createdAt/request/plan`，不含 `userId`。
- 撤销即删记录，`GET` 立刻 404，实测已验证。
- 分享页复用了同一套渲染逻辑的超集，但没有加载 `app.js`，所以不会被登录拦截。

## 6. 前端增强（原生 JS）

`enhance.js` + `enhance.css`，全部无依赖：

- **SVG 路线图**：把每天的活动经纬度投影到画布，按时间连线，标注序号；同一天用同一色，跨天换色。经纬度缺失时给"未定位"标记而不是错位连线。
- **日程时间轴**：横向时间刻度 + 活动块，一眼看出哪天空、哪天挤。
- **Canvas 预算图**：分类环形图 + 每日柱状图，`devicePixelRatio` 适配高分屏。
- **伴游悬浮窗**：右侧抽屉，带快捷问题 chips（预算/带娃/下雨/换景点）。
- **导出 PNG**：用 `svg` + 离屏 Canvas 把行程卡片画成图片下载，不引 `html2canvas`。
- **SSE 订阅**：`EventSource` 接到进度后更新进度条与阶段文案，完成后自动关闭连接并刷新攻略。

## 7. 修复的历史问题

| 问题 | 处理 |
|---|---|
| `index.html` 里有 58 处非法 UTF-8 字节（中文被写成 `?`），导致文件无法按 UTF-8 打开 | 重写为干净的 UTF-8 版本，DOM id 契约全部保留 |
| 第一版 `start-ai.ps1` 设置了 `AI_API_KEY` 等环境变量，但 `application.yml` 里写死了明文 Key，环境变量实际没生效 | yml 改为 `${AI_API_KEY:}` 形式纯读环境变量；同时移除了仓库里的明文密钥 |
| 默认模型 `Qwen/Qwen3-8B` 生成结构化长 JSON 时容易撞上 180s 超时（实测返回"大模型响应超时"） | 默认模型改为 `deepseek-ai/DeepSeek-V3.2`，同一 Key 下 2 天行程约 70~100 秒完成 |

## 8. 实测结果（本地已验证）

| 项 | 结果 |
|---|---|
| `mvnw.cmd test` | 通过（`TravelFlowIntegrationTest` + `EnhancementIntegrationTest`） |
| 生成"成都 2 天 2 人" | HTTP 200，10 活动（5+5），预计 714 元，天气"多云" |
| 预算接口 | `total=714`，餐饮 93%、市内交通 7%，提示 4 项未给费用 |
| 伴游问答 | 返回带行程依据的自然语言回答（引用 D1 合计 370 元） |
| 偏好 | PUT 后 GET 一致，`planCount` 正常累加 |
| 分享 | 创建 200 → 匿名读取 200 → 撤销 204 → 再读 404 |
| 越权 | 未登录访问预算接口返回 401 |

## 9. 可以写进简历的表述

- "基于 Spring Boot 3 + SSE 实现长耗时 AI 任务的分阶段进度推送，用 `ThreadLocal` 绑定任务上下文，避免逐层透传 taskId。"
- "设计预算聚合模型，显式区分已知费用与未知项，输出分类占比与每日分布，前端用 Canvas 手绘图表零依赖。"
- "实现带行程上下文的 LLM 问答，上下文压缩为紧凑日程文本控制 token，并在无 Key 环境下降级为规则检索。"
- "用 JPA 持久化用户偏好并回注 Prompt，实现个性化生成；用 SecureRandom token 实现只读分享与即时撤销。"

---

# 第三批增强（参考 TripStar 的设计思路）

以下三个功能借鉴了 TripStar（FastAPI 多智能体旅行规划项目）的模块设计，但全部用 Spring Boot 原生重新实现，未使用其任何代码，也没有引入小红书 Cookie 或爬虫。

## 10. 旅行记忆系统（加权 + 惰性遗忘）

**做什么**：与第 4 节的「表单偏好」互补的第二套记忆。偏好是用户主动填写的一张表；记忆是系统从「每次需求 + 生成结果」中自动提炼的多条线索，每条独立打分、独立衰减、可单独删除。生成攻略时取权重最高的至多 10 条注入 Prompt。

**关键代码**：`memory/` 包。
- `UserMemoryEntity.java`：`user_id + content` 唯一，记录 `source`（explicit 手动 / implicit 自动）、`weight`（0~10）、`hit_count`、`last_access_time`。
- `MemoryService.java`：核心规则三条——
  1. **准入**：初始权重低于 4.0 的线索不写入（只记稳定偏好，不记一次性要求）；
  2. **衰减**：权重每天 ×0.97（约 23 天减半），跌破 2.0 在下次生成时被清理（惰性遗忘，读时计算、写时删除）；
  3. **强化**：只有真正被注入 Prompt 的记忆才刷新 `last_access_time` 并 +0.3 权重。**单纯打开记忆面板浏览不会续命**——这是对 TripStar 原设计的一个修正，否则「遗忘」永远不会发生。
- `PreferenceExtractor.java`：攻略保存成功后异步调用模型，从「本次需求 + 行程」提炼至多 5 条长期偏好（JSON 输出、信度阈值过滤、失败静默降级，绝不影响主流程）。
- `MemoryController.java` → `GET/POST /api/memories`、`DELETE /api/memories/{id}`、`DELETE /api/memories`。
- `TravelPlanService.java`：生成前 `promptSnippet(userId)` 取记忆，以「【长期偏好】…在不违背本次明确要求时优先照顾」的格式追加到 requirements；保存后 `learnAsync()` 异步提炼。**注意 `preferences.record()` 改为记录用户原始输入**，避免把注入的记忆片段再固化回静态偏好。

**设计取舍**
- 手动添加权重 8.5，明显高于自动提炼（通常 5~8），相同文本重复出现会合并权重（+初值×0.4）而不是堆积重复条目。
- 注入带明确标记并与本次要求分段，让模型能区分「硬约束」和「软偏好」。

## 11. 景点实景图

**做什么**：每个活动卡片显示地点实景缩略图（10/10 覆盖率实测）。

**关键代码**
- `map/AmapService.java`：`Poi` 新增 `photoUrl`，在 `extensions=all` 响应中解析 `photos[0].url`（高德对景点和大部分餐饮都返回）。
- `plan/TravelModels.java`：`Activity` 新增 `photoUrl`（老数据反序列化为 null，前端自动降级为类型占位图）。
- `map/PhotoController.java` → `GET /api/photos?u=<高德图片地址>`：同源图片代理。

**为什么需要代理而不是直接引用高德图片**
1. 高德图片多为 http，https 页面直接引用会触发混合内容拦截；
2. 跨域图片会污染 canvas，导致「导出 PNG」功能失败；
3. 同源代理后浏览器缓存、导出、加载失败降级只在一处处理。

**安全设计**：只允许 `*.autonavi.com` / `*.amap.com` 后缀的域名，拒绝带 userinfo 的 URL，端口白名单 80/443，响应体上限 6MB，只透传 `image/*`，缓存 7 天。不是通用 SSRF 跳板。

## 12. 预算升级为「分项汇总 + 逐项明细」

**做什么**：参考 TripStar 的 budget 设计，把预算从 4 类粗聚合升级为：5 类分项（景点门票/餐饮/市内交通/住宿/其他与预留）+ 人均 + 日均 + 消费档位（经济/舒适/品质）+ 逐条明细表（类型/第几天/名称/金额/建议），前端支持按类型筛选、按金额或天数排序。

**关键代码**：`budget/BudgetService.java`（`build(plan, request)` 返回 `Breakdown`）、`budget/BudgetController.java`。

**设计取舍**
- **不做无依据的估算**：住宿、往返大交通没有数据支撑时不编数字，而是在分类 note 和 hints 里明确说「本行程未含住宿，请按 N 晚另行预留」——比悄悄塞进「其他」更诚实。
- 明细层的 `advice` 只在「信息缺失」时给提示（如费用未知、需要预约），不凭金额猜结论；占比异常（餐饮 >45%、门票 >40%）才给可执行的调整建议。
- 日合计有值但未拆分时单独记一笔「当日其余支出（未拆分）」，保证分类合计与总额自洽。
- 逐条明细来自行程数据本身，排序筛选全部在前端完成，切换无需再请求。

## 13. 第三批实测结果

| 项 | 结果 |
|---|---|
| `mvnw.cmd test` | 通过（预算断言更新为 5 类 + 明细 + 人均；新增记忆接口用例） |
| 生成"成都 2 天" | 10/10 活动全部带高德实景图 |
| 图片代理 | HTTP 200，image/jpeg，54KB，0.3s |
| 预算接口 | 5 类分项 + 18 条明细 + 人均/日均/档位，分类合计与总额一致 |
| 记忆自动提炼 | 第一轮生成后 4 条（如「饮食上明确不吃辣」权重 9.0） |
| 记忆注入 | 第二轮生成 requirements 中出现「【长期偏好】…」段落，且 5 条记忆 `hitCount` 全部 +1、权重 +0.3 |
| 记忆面板 | 手动添加 / 单条删除 / 权重条 / 来源徽章（浏览器截图验证） |

## 14. 第四批增强：分页、真实地图、真实交通与费用区间（11-05 晚）

按用户需求做的第四轮改造：删除分享、结果页分页、真实地图、交通段调真实路径规划并输出费用区间。

### 14.1 分享功能整体移除
- 删除 `share` 包（Entity/Repository/Controller）与前端 `share.html`、分享按钮、分享弹窗。
- 顺带修复一个真 Bug：`ApiExceptionHandler` 的兜底 `Exception` 处理器把 Spring 6.1 的 `NoResourceFoundException` 也吞成 500，导致**所有 404 都被误报成服务器错误**；现单独映射为 404。

### 14.2 结果页分页
- 结果页顶部新增「行程安排 / 行程地图 / 费用预算」三个 tab，各页独立容器（`#mapSlot`/`#budgetSlot`），不再全部堆一页。
- 地图页首次可见时才初始化（`onMapTabShown`），避免隐藏容器导致的渲染错位。

### 14.3 真实地图（三级降级）
- 优先高德 **JS API 2.0** 交互地图（`AMAP_JS_KEY`/`AMAP_JS_SECURITY` 环境变量，`GET /api/map/config` 下发），支持缩放、点击信息窗、按天（全部/D1/D2）切换路线。
- 未配 JS Key 时降级高德**静态地图 API**：`GET /api/map/static` 服务端代理注入 Key（参数白名单 + URL 编码防注入），前端叠加 A/B/C 编号图例。
- 两者都无则回退自绘 SVG 示意图。
- 两个踩坑：① `markers` 里的 `| * : ;` 是非法 URI 字符，必须 `UriComponentsBuilder.encode()` 否则请求发不出去；② 高清静态图约 360KB，超过 WebClient 默认 256KB 缓冲上限，需 `maxInMemorySize(8MB)`。

### 14.4 交通段真实路径规划 + 费用区间
- `AmapService.route()` 改调高德真实路径规划：步行（<1.5km 强制步行）/ 公交整合 / 驾车，失败降级为直线估算。
- `TransportAdvice` 增加 `costMin/costMax`：公交按票档 2-5 元/条线路，驾车按起步价+里程浮动；描述带**真实线路名**（如「地铁5号线(华桂路--回龙)」「58路」）与真实距离/时长。
- 预算汇总同步输出 `totalMin/totalMax` 区间，前端显示「合计约 ¥784 - ¥816」。

### 14.5 AI 伴游 TripStar 风格
- 打开即有欢迎语（自动总结当前行程），下方 4 个快捷问题 chips（花费/亲子/下雨调整/餐饮清单），点击直接提问；回答后可返回后续问建议。
