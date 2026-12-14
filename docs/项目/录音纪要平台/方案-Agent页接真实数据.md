# 方案：Agent 页接真实数据（契约 + 验收清单）

> 状态：**契约稿（t1 产出），不实现；待 Lead/用户拍板后由 t2/t3/t4 落地**。2026-12-14。
> 依据：`决策记录.md` **D-338**「Agent 接真实数据待决策」三选项；`任务卡-P5.md` §0 边界决策 2/3/4/6、§1.1 口径、P5-C4/C6；`P6-质量项目方案.md` §3；`需求确认单-升级-多场景材料Agent.md` §6/§9/Q8；`AGENTS.md` §6 高风险门。
> 现状：A 的 `static/agent-preview.html` 是**纯前端演示**（`agent-preview.html:257-279` 写死 3 条候选、置信度 0.86/0.78/0.72、"我看了最近 5 条材料"），**B 只有 `/health` `/version`**（`app/main.py:53-60`），页面拿不到任何真实数据。

---

## 0. 一句话结论（冻结）

**页面只认 A，A 加一层「Agent 会话代理」，B 加一层「公共编排接口」，两层用服务间 token 串起来；Agent 一律只读、不自动写回；v1 范围 = 1 条已完成材料 + 3 个预设目标。**

- 路线选 D-338 的 **A 选项**（新增 B 编排入口 + A 代理 + 页面），不做 B 选项（保留演示）与 C 选项（先不做）。
- **不做**：浏览器直连 B、自由文本问答、多材料自由提问、自动写回待办、会话费用/单价展示。
- 本文件同时是 t2/t3/t4 的**接口冻结稿**与 t5/t6 的**验收尺子**；改动任一字段/错误码须改本文件并留决策记录。

---

## 1. 为什么是双层（而不是浏览器直连 B）

| 路线 | 否决/采纳理由 | 证据 |
|---|---|---|
| 浏览器直连 `127.0.0.1:8090` | 否决：B 无登录态、无配额、无 CSRF/Origin 面；B 只绑本机回环且不开放 docs/openapi；浏览器跨端口还要开 CORS（放宽暴露面） | `insight-agent/docker-compose.yml`（`127.0.0.1:8090:8090`）、`app/main.py:43-50`（`docs_url=None`） |
| B 自己做前端 | 否决：P5 已定「前端全在 A」（`需求确认单` §6 形态），双前端＝双份维护 | `任务卡-P5.md` §0-3 |
| **A 代理 + B 编排接口**（采纳） | A 已有统一登录（Bearer）、`/api/v1/**` 默认鉴权、用户归属校验、免费额度、审计；B 继续只在内网、只读 A、不持 Key/正文 | `static/auth.js:61-82`、`ApiTokenFilter`（`/api/v1/**` 必须 Bearer）、`AgentAuthFilter.java:104-170`、`AgentLlmController.java:189-209` |

**关键边界（沿用 P5，不改）**：A 是唯一数据源；B 只经 A 的内部接口读写、**不碰数据库、不碰模型 Key、不存正文**（B 的 SQLite 只有 `session/step/run_meta` 三张表，`app/orchestrator/store.py:21-51`）。

---

## 2. 数据流（含鉴权与超时）

```
浏览器（登录态 Bearer，localStorage mn_token）
  │  POST /api/v1/agent/sessions {task_id, goal}          ← A 公开面，ApiTokenFilter 鉴权
  ▼
A  AgentSessionController
  ├─ user_id ← UserContext（只信令牌，绝不信 body）
  ├─ 预检：任务归属/未删/DONE → 400/404/409（A 有库，就近失败）
  ├─ 预检：免费额度 remaining ≥ 1 → 429
  └─ 预检：B token 未配置 → 503（A 不 half-work）
      │  POST http://agent:8090/api/v1/sessions
      │  Header: X-Agent-Token（=AGENT_INTERNAL_TOKEN）+ X-User-Id
      │  超时：connect 2s / read 10s（**不含**会话执行时间，见 §5.3）
      ▼
B  FastAPI sessions 路由
  ├─ 校验 token / X-User-Id / body.user_id 一致
  ├─ 预检：调 A internal 读任务元数据（status 必须 DONE）→ 409
  ├─ 幂等/并发：同键（含 running）→ 复用；**不同键且有 running → 429 AGENT_BUSY**
  ├─ 建/复用 session（幂等键 user_id+task_id+goal+attempt），后台线程执行
  └─ 立即 202 {session_id,status:"queued"|"running",reused}
      │  执行期：B → A /api/v1/internal/agent/{tasks,tasks/{id}/result,materials}
      │          B → A /api/v1/internal/agent/chat（唯一 LLM 出口，A 选 Key/记账）
      ▼
浏览器每 3s 轮询 GET /api/v1/agent/sessions/{session_id}（D-024 既有轮询纪律）
```

- **会话执行是异步的**（B 同步执行上限 120s，`runner.py:55-57,132-137`）。A 不等执行完，只等"已受理"。
- 理由：A→B 若同步等 120s，任何一跳超时都会让"用户看到失败但会话仍在跑并已扣额度"——无法对账；异步 + 幂等让重试安全。
- **Agent 页不写回任何东西**（§7）。

---

## 3. 输入契约

### 3.1 v1 允许的输入（写死）

| 输入 | 必填 | 规则 | 说明 |
|---|---|---|---|
| `task_id` | ✅ | 正整数；必须属于当前用户、未软删、`status='DONE'` | **锚点材料**：B 的上下文以一条材料为主（`steps.py:124-134`），跨材料只是同场景参考 |
| `goal` | ✅ | 白名单 `action_items` / `weekly` / `study_plan` | 对应 B 的三个提示词模板（`prompts.py:14,71-93`） |

**不接受**（出现即 400，或前端根本不发）：`user_id`（由令牌决定）、`scene`（B 读 A 的 `task.scene`）、`model`（Key/模型路由在 A）、`question` 自由文本、`material_ids` 多材料、任何写操作。

### 3.2 页面入口：4 条演示文案 → 3 个真实目标 + 1 条明确不做

| 演示页文案（现状） | 映射 goal | v1 处理 |
|---|---|---|
| 整理这周会议里的待办，按负责人分组 | `action_items` | ✅ 保留（"按负责人分组"是**纯前端分组**，不新增后端字段） |
| 把上次没做完的事带过来，标一下来源 | `action_items` | ⚠️ 合并进 `action_items` 入口；**文案不得承诺"一定带入"**（没有未完成项时 B 如实返回，`prompts.py:53-54`） |
| 把这门课的材料变成一个复习计划 | `study_plan` | ✅ 保留 |
| 从最近的访谈里提炼用户需求变化 | 无 | ❌ 隐藏；访谈场景是降级支持（`需求确认单` §2），B 无对应模板，硬做＝编造 |

- **自由输入框 v1 禁用**（禁用态 + 一句说明"当前支持 3 种目标"），不做关键词猜意图。理由：B 只有 3 个模板（`prompts.py:14`），猜错就是假数据。
- 每页只保留 **3 个入口、1 goal 各 1 个**，避免同一 goal 两个入口给出同一结果却文案不同。

### 3.3 A 公开面（新增，`/api/v1/**` 默认鉴权，无需改过滤器）

| 方法 | 路径 | 语义 |
|---|---|---|
| POST | `/api/v1/agent/sessions` | 发起（幂等）；新会话 **202**，已存在终态 **200**（`reused:true`），进行中 **202**（`reused:true`） |
| GET | `/api/v1/agent/sessions/{session_id}` | 轮询/读取；`session_id` 必须属于当前用户，否则 404 |
| POST | `/api/v1/agent/sessions/{session_id}/retry` | 仅 `status=failed` 可重试；创建 `attempt+1`，返回 202 新 `session_id`；其它状态 409 |

请求体（POST，≤8KB）：`{"task_id": 951, "goal": "action_items"}`；响应见 §4.2。`Cache-Control: no-store`。

- **A 不存会话、不记 attempt**：GET/retry 都按 `session_id` 透传，由 B 按 `user_id` 判归属；幂等与并发也由 B 判定（§6.5）。A 侧新增状态为零，避免两份真相。

### 3.4 B 内网编排面（新增，服务间专用）

| 方法 | 路径 | 鉴权 | 语义 |
|---|---|---|---|
| POST | `/api/v1/sessions` | `X-Agent-Token` + `X-User-Id`，body.user_id 必须一致 | 同上（202/200） |
| GET | `/api/v1/sessions/{session_id}` | 同上；按 `user_id` 过滤，跨用户 404 | 读取 |
| POST | `/api/v1/sessions/{session_id}/retry` | 同上 | 重试 → 202 |

请求体与 A 同形但**多 `user_id`**（沿用 P5-C1/C6 的 internal 习惯，`AgentAuthFilter.java:37-44`）：
`{"user_id": 1, "task_id": 951, "goal": "action_items"}`。

- B 必须校验：`X-User-Id == body.user_id` → 否则 400；`goal` 白名单；`task_id` 正整数。
- B **新增且仅新增**的持久化变更：`session` 表加 `attempt INTEGER NOT NULL DEFAULT 1`，唯一键改 `(user_id, task_id, goal, attempt)`（原 `store.py:33-34`）。启动时幂等补列 + 重建索引，**不删旧行**。

### 3.5 材料选择（不新增接口）

- 材料列表复用既有 `GET /api/v1/tasks?status=DONE&limit=20`（`TaskListController.java:33-43`，返回 `items[].id/display_name/summary_head/status/created_at`），按 `created_at` 倒序给下拉/最近材料，**不新增列表接口**。
- 默认选中最近一条 `DONE` 材料；无 `DONE` 材料时页面显示"先去处理一条材料"并禁用发起（不发请求）。
- 选中的 `id` 即 `task_id`；页面**不得**用 `original_name` 猜测场景或目标。

---

## 4. 输出契约

### 4.1 B 响应（字段白名单，snake_case 全局）

```json
{
  "session_id": "6f1c…32hex",
  "status": "queued|running|succeeded|failed",
  "goal": "action_items",
  "task_id": 951,
  "attempt": 1,
  "reused": false,
  "artifact": {
    "summary": "一句话结论…",
    "action_items": [
      {"id": "act-1", "who": "张三", "what": "把方案发到群里", "when": "明天下午三点前",
       "source_turn": 1, "source_task_id": "951", "confidence": 0.8}
    ],
    "notes": ["…"]
  },
  "source_task_ids": [920, 951],
  "stats": {"llm_calls": 1, "total_tokens": 1822, "steps": 4, "latency_ms": 42100},
  "error_code": null,
  "created_at": "2026-12-14T02:11:03Z",
  "started_at": "2026-12-14T02:11:03Z",
  "finished_at": "2026-12-14T02:11:45Z"
}
```

| 字段 | 类型 | 可空 | 口径（必须可复算） |
|---|---|---|---|
| `session_id` | string | 否 | B 生成的 32 位 hex（`runner.py:116`） |
| `status` | enum | 否 | `queued→running→succeeded/failed`（`runner.py:3-6` 状态机注释；`store.py:53` 终态常量），**绝不停在 running** |
| `artifact` | object | ✅ | 仅 `succeeded` 非空；结构由 `schema.py:34-51` 校验，多余字段丢弃 |
| `action_items[].who/when` | string | ✅ | 材料没写 → `null`（不补造，`schema.py:62-66`） |
| `action_items[].source_turn/source_task_id` | int/string | ✅ | 二者至少一个非空，否则该条已在校验时丢弃（`schema.py:104-107`） |
| `source_task_ids` | int[] | 否（可空数组） | **派生**：`{task_id} ∪ {action_items[].source_task_id}`；`source_task_id` 是字符串，仅纯数字转 int，非数字丢弃（不编）、去重升序；不新增存储 |
| `stats.llm_calls` | int | 否 | `run_meta.llm_calls`，**失败会话也如实给**（模型调用已发生，`steps.py:190-197`） |
| `stats.total_tokens` | int | 否 | 同上 |
| `stats.steps` | int | 否 | `step` 表行数 |
| `stats.latency_ms` | int | ✅ | `finished_at-started_at`；进行中为 `null` |
| `error_code` | string | ✅ | 仅 `failed` 非空，取值见 §5.2 |
| `created_at/started_at/finished_at` | string | ✅ | B 的 UTC ISO-8601 Z（`store.py:56-58`），原样透传 |

### 4.2 A 响应（= B 白名单 + A 侧两键）

在 §4.1 全部字段之外，A **只加**：

| 字段 | 类型 | 口径 |
|---|---|---|
| `message` | string \| null | 用户可见中文；`status=failed` 时按 §5.2 固定文案，`succeeded`/进行中时 `null`。**B 的英文 `reason` 一律不外露**。注意：非 2xx 响应体是 `ErrorResponse{code,message}`（§5.1），两者都叫 `message` 但语义分别对应"会话失败原因/请求被拒原因" |
| `quota` | object | `{"used": 12, "limit": 30, "remaining": 18}`，来自 `QuotaGuard`（`QuotaController.java:66-70`）；**实时值，不是会话时快照**；不限时 `limit/remaining=null` |

**A 必须按白名单重建响应，不原样透传 B 的 JSON**：B 若多返回 `debug`/`transcript`/`reason`/`model` 等键，A 丢弃。判据见 §8 A10。

### 4.3 明确不提供的字段（宁缺不编）

| 不提供 | 理由 |
|---|---|
| 本次会话费用（¥） | `usage_record` 无 `session_id`，按会话聚合做不出来；估算＝编数（P6 文档已因"数字不可复现"被判 needs_revision，`决策记录` D-326） |
| 本次使用的模型名 | B 不落 per-session 模型；A 的 chat 响应有 `model` 但 B 未记账（`AgentLlmController.java:163-165`） |
| 置信度展示 | `confidence` 是**模型自评**，未校准；字段可透传，页面**不渲染**（避免把自评当准确率） |
| 覆盖率/读取材料明细 | B 未落"读了哪些材料"；只有 `source_task_ids` 可从产物反推 |

### 4.4 页面渲染口径（t4 按此验收）

- `who=null` → 显示 **「待确认」**（与详情页一致），不显示空、不显示 `null`。
- 按负责人分组：全部在浏览器内对 `action_items` 分组（`who` 升序，`待确认` 排最后），**不请求新接口、不落库**。
- 每条行动项必须显示来源：`source_task_id` → 「来源：材料 #951」；`source_turn` 有值时附「第 N 段」；两者都无的条目**不可能出现**（后端已丢弃）。
- 结果区必须有固定提示：**「AI 生成，请核对来源；不会自动写入待办」**。
- 页面所有数字（调用次数/tokens/额度）必须来自接口；接口失败显示 `—`，**不许回落到演示数据**（现有演示页的假数字必须删干净，`agent-preview.html:257-279`）。

---

## 5. 失败态（冻结）

### 5.1 请求层（非 2xx，A 用统一 `{code,message}`，`ErrorResponse`）

| HTTP | code | 触发 | 页面文案（固定） | 可重试 | 是否计费 |
|---|---|---|---|---|---|
| 400 | `INVALID_PARAM` | `task_id/goal` 缺失或非法、body 超限 | 请求参数不合法 | 否 | 否 |
| 400 | `UNSUPPORTED_GOAL` | goal 不在白名单 | 暂时只支持三种：整理待办、本周回顾、复习计划 | 否 | 否 |
| 401 | `UNAUTHORIZED` | 未登录/令牌失效 | （apiFetch 既有行为：清态跳登录，`auth.js:69-79`） | — | 否 |
| 404 | `TASK_NOT_FOUND` | 任务不存在/他人/回收站 | 材料不存在或无权访问 | 否 | 否 |
| 404 | `SESSION_NOT_FOUND` | 会话不存在/他人 | 会话不存在或无权访问 | 否 | 否 |
| 409 | `TASK_NOT_DONE` | 任务非 `DONE`（转写/结构化未完） | 这条材料还没处理完，完成后再让 Agent 分析 | 稍后 | 否 |
| 409 | `SESSION_NOT_RETRYABLE` | 对非 `failed` 会话调 retry | 这次会话不需要重试 | 否 | 否 |
| 429 | `AGENT_QUOTA_EXCEEDED` | free 用户本月额度已满（任务+对话合计 30） | 本月 Agent 额度已用完（任务 + 对话合计 30 次），下月 1 日重置 | 否（等下月） | 否 |
| 429 | `AGENT_BUSY` | B 侧已有**其它**键的 running 会话（同用户/全局）；同键重复请求返回 202 `reused`，不算 busy | Agent 正在处理另一条请求，请约 5 秒后重试 | 是 | 否 |
| 502 | `AGENT_BAD_RESPONSE` | B 返回非 JSON / 结构不符 | Agent 返回异常，请稍后重试 | 是 | 否 |
| 503 | `AGENT_UNAVAILABLE` | B 未启动/连接被拒；A 侧 token 未配置 | Agent 服务未启动或暂不可用 | 是 | 否 |
| 504 | `AGENT_TIMEOUT` | A→B 建会话/轮询超过 10s | Agent 服务响应超时，请稍后重试 | 是 | 否 |
| 500 | `INTERNAL_ERROR` | 未预期异常 | 服务器内部错误 | 是 | 否 |

### 5.2 会话层（HTTP 200 + `status=failed`，`error_code` 白名单）

> 同名 `AGENT_QUOTA_EXCEEDED` 在两层都出现：请求层是 HTTP 429（还没开始），会话层是 HTTP 200 + `failed`（跑一半没额度）。**页面按 HTTP 状态分流**，不要只看 `error_code`。

B 的四个既有码（`errors.py:15-25`）+ 三个**新增透传码**：

| error_code | 来源 | 页面文案（固定） | 说明 |
|---|---|---|---|
| `STEP_LIMIT` | B 计划 >6 步 | 这个材料需要的步骤太多，本次没能完成 | 防御性，正常不出现 |
| `TIMEOUT` | 单步 60s / 会话 120s | 处理超时，本次没能完成 | 可 retry |
| `TOOL_FAILED` | A internal 调用失败（非额度/模型类） | 读取材料或调用模型失败，本次没能完成 | 可 retry |
| `SCHEMA_INVALID` | 模型输出 JSON 校验失败 | 模型输出格式不符合要求，本次没能完成 | 可 retry |
| **`AGENT_QUOTA_EXCEEDED`** | A chat 返回 429 | 额度用完，处理中断 | **新增**，可 retry（补额度后） |
| **`MODEL_UNAVAILABLE`** | A chat 返回 503 `MODEL_UNAVAILABLE` | 模型不可用，处理中断 | **新增** |
| **`BYOK_UNAVAILABLE`** | A chat 返回 503 `BYOK_UNAVAILABLE` | 你的 Key 不可用，处理中断 | **新增**；不自动回退平台 Key（`AgentLlmController.java:231-240`） |

> **t2 必做**：`a_client.py` 现在把 429/503 一律吞成 `AClientError(code=TOOL_FAILED)`（`a_client.py:140-146`），会让"额度用完"显示成"读取材料失败"。必须按 A 的 `code` 分类抛出，并在 `errors.py` 增加上面三个码。这是本契约唯一的**既有行为变更**。

### 5.3 超时/断链语义

- A→B 只对"受理/读取"设超时：connect 2s、read 10s。**会话执行时间不占 HTTP**。
- POST 超时后 B 可能已建会话 → 页面重试同一 (task,goal) 会命中同一会话（幂等），不会重复计费；因此 A **不自动重试**，交给页面显式重试。
- 页面轮询 3s，超过 **150s** 仍未终态 → 显示「仍在处理，可稍后刷新」并停止自动轮询（B 会话上限 120s，留 30s 余量）；GET 是幂等的，刷新不产生费用。

### 5.4 重试语义

- 只允许 `status=failed` → `POST …/{id}/retry`；新会话 `attempt+1`，旧会话行**原样保留**（审计）。
- 额度：失败会话可能已消耗 1 次调用（`steps.py:190-197` 在 schema 失败时也落 `llm_calls`），**失败不退额度**；重试前 A 重新预检 `remaining ≥ 1`。

---

## 6. 权限与安全（冻结）

### 6.1 三道闸

| 跳 | 凭据 | 校验点 | 失败 |
|---|---|---|---|
| 浏览器→A | `Authorization: Bearer`（账号令牌/API_TOKEN） | `ApiTokenFilter`（`/api/v1/**` 默认，新增端点**不得加豁免**） | 401 |
| A→B | `X-Agent-Token` + `X-User-Id` | B 侧常量时间比较 + `X-User-Id==body.user_id`；仅 compose 网络可达（B 只绑 `127.0.0.1:8090`，不 CORS、不开 docs） | 401/403 |
| B→A | `X-Agent-Token` + `X-User-Id` | `AgentAuthFilter`（token + CIDR + 用户存在），`AgentAuthFilter.java:104-170` | 401/403/404 |

### 6.2 越权判据（负向必测）

1. 用户 B 的令牌读用户 A 的 `session_id` → **404**；B 的令牌对 A 的任务发起 → **404**。
2. **请求体里出现 `user_id` → 400**（A 只认令牌，防止照抄 internal 调用习惯）；A 也绝不把 body 的任何身份字段写进下游调用。
3. B 的 GET 按 `user_id` 过滤；SQLite 里不得出现他人会话。
4. internal 面从宿主/公网来源 → 403（`AgentAuthFilter.java:129-133`），A 侧新增端点不改变该行为。

### 6.3 数据最小化与日志

- B 只读 A 的 `task`/`result`/`materials`（**均无 transcript 全文**，`AgentInternalController.java:32-38,211-238`），产物与运行元数据落 SQLite，**无正文列**（`store.py:21-51`）。
- A 代理日志只记 `session_id/user_id/status/error_code/latency`；**不记** action 文本、summary、token、Key。
- B 日志只记 `step_no/tool/latency/tokens/error_code`（`steps.py:90-101`）；命中词表：`transcript|content|messages|token` 不得出现在日志值里（P5-C3/C4 既有判据）。
- 禁项（响应/页面/日志三处 0 命中）：`transcript` 全文字段、`sk-` Key、`X-Agent-Token` 值、B 的英文 `reason`。

### 6.4 配额（沿用 P4-C3，口径写死）

- 免费档（`plan=free` 且非 ADMIN）**任务级 Agent + 对话共享 30 次/月**（`AgentLlmController.java:36-40,68-81`）。
- 页面展示的 `quota` 与"对话预检"**必须同源**：都读 `FREE_AGENT_CALLS_PER_MONTH`（`QuotaGuard.java:76`、`AgentLlmController.java:102`），避免页面显示还剩额度而调用被拒。
- 一次会话通常 = **1 次** LLM 调用（`steps.py:114-122` 只 `extract_actions` 调模型；`actions.py:76-101` 单次 chat），所以预检 `remaining ≥ 1` 即可。
- **已发生的调用不退额度**：schema 校验失败时 `llm_calls` 仍落库（`steps.py:190-197`），`usage_record(source='agent')` 也有行；只有"调用前就失败"（读材料失败等）才 0 次。
- 中途耗尽（并发/竞态）→ 会话 `failed` + `AGENT_QUOTA_EXCEEDED`（§5.2），不出现"只写了一半的 success"。
- 不限用户（ADMIN/byok/subscription/limit≤0）照旧不限。

### 6.5 并发

- 同用户同时只允许 **1 个 running 会话**；但**同键**（同 task+goal+attempt）重复 POST 一律返回同一会话（202 `reused`），不判 busy。
- 不同键 + 已有 running → 429 `AGENT_BUSY`，附 `retry_after_seconds:5`（由 B 判定，A 原样透传）。
- B 单进程 + SQLite：全局同时执行 **1 个**会话（超出同样 429）。v1 不引入任务队列（复用 P5 的简单性）；若实测排队明显，再单开卡。

---

## 7. 不自动写回边界（红线）

| 规则 | 具体 |
|---|---|
| **Agent 页只读** | 除 §3.3 三个端点外，页面不得调用任何写接口；不得在结果区提供"加入待办"按钮直接写（现有演示页的"加入待办"按钮 `agent-preview.html:270` 必须删除或改为跳详情页） |
| **请求链内禁止写回** | B 的 `POST /sessions` 执行路径中**不得**调用 `/internal/agent/candidates` 或 `/todos`；`deliver.py` 保持"手工/独立 CLI"（`deliver.py:14-17,254-280`），不挂进 run 流程 |
| **写回唯一通道** | 仍走 P5-C6：详情页勾选 → `POST /api/v1/tasks/{id}/agent-todos`（`TaskAgentTodoController.java:43-49`，只追加、按 `agent_item_id` 幂等、`AgentTodoController.java:93-104`）。Agent 页最多给"去详情页处理"链接 |
| **其它** | 不建任务、不改 `task_result`、不发邮件/不建日历（Q8 默认），不写 A 库（B 无库权限） |
| **判据** | 一次完整会话前后：`task_result.todos`、`task_result.agent_candidates` 的 md5 **逐字节不变**；A 侧 `usage_record` 的变化只来自 `source='agent'` 的 chat 行（见 §8 A4/A5） |

---

## 8. 验收清单（每条给命令/操作 → 期望 → 证据）

> 统一前置：A 主栈 `http://127.0.0.1:8080`（真实登录令牌 `$TOK`）、B `http://127.0.0.1:8090`（`$T=AGENT_INTERNAL_TOKEN`）、真实材料 `task 951`（已 DONE）。

### 8.1 契约层（t2/t3 自测 + t5 复核）

| # | 项 | 操作/命令 | 期望 |
|---|---|---|---|
| A1 | B 鉴权 | `curl -s -o N -w "%{http_code}" -X POST http://127.0.0.1:8090/api/v1/sessions -d '{}'`；带错 token；缺 `X-User-Id` | 401 / 403 / 400，且三者响应体不含 token |
| A2 | 输入校验 | goal=`chat`、`task_id=abc`、`body.user_id≠header` | 400 `UNSUPPORTED_GOAL` / 400 `INVALID_PARAM` / 400 `INVALID_PARAM` |
| A3 | 真实成功路径 | A：`POST /api/v1/agent/sessions {"task_id":951,"goal":"action_items"}` → 202；3s 轮询 GET | 150s 内 `succeeded`；`artifact` 三键齐全；`action_items ≤5`；每条有 `source_turn|source_task_id`；`who/when` 与材料一致或 null |
| A4 | 幂等不重复计费 | 记录 `select count(*) from usage_record where source='agent' and user_id=1` → 再 POST 同 payload → 再查 | 第二次 200/202 且 `reused:true`、`session_id` 相同；`usage_record` 计数**不变** |
| A5 | 不自动写回 | 会话前 `select md5(todos::text), md5(agent_candidates::text) from task_result where task_id=951` → 跑会话 → 再查 | 两值逐字节不变 |
| A6 | 额度耗尽透传 | free 用户把 30 次打满（或临时调 `FREE_AGENT_CALLS_PER_MONTH=1`）后再发起 | A：429 `AGENT_QUOTA_EXCEEDED`；会话中途耗尽时 `status=failed` + `error_code=AGENT_QUOTA_EXCEEDED`（**不是** `TOOL_FAILED`） |
| A7 | 模型不可用 | A 以 `OFFLINE_MODE=true` 起栈（`application.yml:118` 的 `app.offline-mode`）后发起 | 会话 `failed` + `MODEL_UNAVAILABLE` + 固定文案 |
| A8 | B 不可用 | 停 agent 容器后 A 发起 | 503 `AGENT_UNAVAILABLE`；页面显示固定文案，不显示任何示例数据 |
| A9 | 隐私 0 命中 | A 响应：`curl <A session> \| Select-String -Pattern 'transcript\|sk-\|X-Agent-Token'`；B 日志：`docker logs insight-agent-agent-1 \| Select-String -Pattern 'transcript\|sk-'` | 均为 0；B 响应含 `reason` 时 A 响应中不得出现 |
| A10 | 白名单不透传 | 用 stub B（或单测）返回多余键 `debug`/`transcript`/`reason` | A 响应中这些键 **0 出现**；未知键不进入浏览器 |
| A11 | 失败重试 | 造 `TOOL_FAILED`（停 A 内部接口/桩）→ GET `failed` → `POST /retry` | 202 新 `session_id`、`attempt=2`；旧会话仍可读且 `status=failed` |
| A12 | 并发 | 同用户用**不同键**连续两次 POST（如 task 951 + 两个不同 goal，不等第一次终态） | 第二次 429 `AGENT_BUSY`（附 `retry_after_seconds`）；**同键**重复 POST 返回同一会话 202 `reused`（不判 busy） |

### 8.2 页面层（t4）

| # | 项 | 期望 |
|---|---|---|
| B1 | 真实渲染 | 选 951 + 3 个目标各 1 次：summary/要点/行动项/notes 全部来自接口；`who=null` 显示「待确认」；来源显示「材料 #N」 |
| B2 | 无演示残留 | 全树 `Select-String -Pattern 'Q4 增长复盘会\|王琳\|0\.86'` → 0 命中；断 B 时页面显示"Agent 服务未启动"，**数字位置显示 `—`** |
| B3 | 数字真实 | 结果区"本次 N 次模型调用 / M tokens"与接口 `stats` 逐值相等；"本月 Agent X/30"与 `GET /api/v1/quota` 的 `agent_calls_month.used/limit` 相等 |
| B4 | 不编费用 | 页面文本 `¥` / `费用` / `元` 0 命中（v1 不提供费用） |
| B5 | 入口收敛 | 只有 3 个目标入口；访谈那条隐藏；自由输入禁用且有说明；不存在"加入待办"直接写按钮 |
| B6 | 失败态文案 | 429/409/503/504 + 会话 `failed` 六态逐字匹配 §5 表；失败页有"重试"且重试后 `attempt` 递增 |
| B7 | 轮询与停止 | 3s 轮询；终态停止；150s 后停止并提示"仍在处理，可稍后刷新" |
| B8 | 登录态 | 令牌失效（删 localStorage）→ 跳 login 并原路返回（既有 `apiFetch` 行为，无新代码） |

### 8.3 端到端 QA（t6，真实用户流程）

| # | 操作 | 期望 |
|---|---|---|
| C1 | 登录 → 选材料 → 3 个目标各跑 1 次 | 3 次都终态；结果可读、有来源、无 console error；`pageerror=[]` |
| C2 | 双用户隔离 | A 用户 `session_id` 用 B 用户令牌 GET → 404；B 用户列表中看不到 A 的会话 |
| C3 | 额度现实 | free 用户第 31 次 → 429，文案逐字；`usage_record` 无新增 |
| C4 | 不写回 | 全流程跑完 → `todos`/`agent_candidates` md5 不变；详情页候选面板仍可用（P5-C6 回归） |
| C5 | 回归门 | A：`powershell -NoProfile -ExecutionPolicy Bypass -File scripts\test.ps1 -UnitOnly` exit 0（≥1442/0/0）；B：`python -m pytest -q` exit 0（≥327 + 新增）；A 门禁 `tools/check-maintainability.ps1` 0 阻塞；8000/8080 真浏览器复验（K-136） |

### 8.4 高风险门（钱 + 越权）

本轮落地（t2–t4）同时触碰**额度计数**与**跨用户隔离** → 按 `高风险卡-异构复核门.md`：Lead 独立验收后**必须**由不同模型/外部 AI 只读复核（同模型换上下文不算），`pass` 前不合并、不部署；复核证据落 `docs/协作/review/2026-*-Agent页真实数据复核.md`。

---

## 9. 实施边界与写范围（给 t2/t3/t4）

| 任务 | 允许改动 | 明确禁止 |
|---|---|---|
| **t2（B）** | 仓内：`projects/insight-agent/app/main.py`（挂路由）、新增 `app/api/sessions.py`、`app/orchestrator/{store,runner,errors,steps}.py`（attempt/后台执行/新码）、`projects/insight-agent/app/a_client.py`（错误分类）、`tests/**`、`README.md` 接口段 | 不改 `deliver.py` 语义、不把候选写进请求链、不引 LangChain/队列、不在 SQLite 存正文、不改 A 的库 |
| **t3（A）** | 新增 `web/AgentSessionController.java`、`web/AgentProxyClient.java`（RestClient，2s/10s）、`config/AgentProxyProperties.java`（B base-url/token）、`application.yml`/`.env.example`、`app/src/test/**` | 不动 `AgentAuthFilter`/internal 面/现有公开端点、不在内部过滤器里放行公开路径、不把 B 的 JSON 直接透传 |
| **t4（UI）** | `static/agent-preview.html`（**保留文件名**：`index/tasks/task/settings/workbench` 五处导航都指向它，改名要同批改导航）、必要的 CSS 复用 `shell-app.css` | 不加后端接口、不写回、不改其它页、不留演示数据 |
| **t5/t6** | 只读验收 + 报告 | 不改产品代码（K-63） |

---

## 10. 待拍板（不拍即按默认）

| # | 项 | 默认 | 影响 |
|---|---|---|---|
| Q1 | 异步会话（202 + 轮询）还是同步等待 | **异步**（§2 理由） | 同步会让 120s 会话压在一次 HTTP 上，断链即"已扣费却看不到结果" |
| Q2 | 是否允许自由文本问答 | **不允许**（3 个目标） | 允许即需意图解析 + 更多模板，v1 会造出假映射 |
| Q3 | 是否显示 `confidence` | **不显示** | 未校准的自评会误导 |
| Q4 | 失败是否退额度 | **不退**（模型已调用） | 与 P4-C3 现行口径一致 |
| Q5 | 是否展示会话费用 | **不展示** | 无 per-session 聚合，估算＝编数 |
| Q6 | 会话数据保留期 | v1 不清理 | 只有产物/元数据、无正文；后续可加 |
| Q7 | 并发上限 | 1/用户、全局 1 | B 单进程 + SQLite |

> 本节 7 条与 §0/§3/§4 一起构成冻结口径；建议由 Lead 落一条决策记录（编号顺延，定位 D-339）。

---

## 附录 A：现有代码事实（写契约时逐条核对过）

| 结论 | 证据 |
|---|---|
| B 当前只有 `/health` `/version`，无编排 HTTP | `insight-agent/app/main.py:53-60` |
| B 编排同步执行、上限 120s、幂等键 `(user_id,task_id,goal)` | `app/orchestrator/runner.py:55-57,98-137` |
| B 存储只有 3 表、无正文列、唯一键在建表语句里 | `app/orchestrator/store.py:21-51` |
| B 读 A 只走 4 个 internal 调用，不含写 | `app/a_client.py:12-17,154-204` |
| B 单会话只 1 次 LLM（extract_actions），失败也计数 | `app/orchestrator/steps.py:114-122,190-206`、`app/tools/actions.py:76-101` |
| B 零编造：无来源条目校验收阶段丢弃 | `app/schema.py:97-120` |
| B 交付候选是手工 CLI，不在 run 链内 | `app/deliver.py:14-17,254-280` |
| A internal 三端点 + materials 不含 transcript | `AgentInternalController.java:32-38,128-238` |
| A internal 鉴权：token+Cidr+X-User-Id、body 与 header 一致 | `AgentAuthFilter.java:104-170` |
| A chat 代理：Key 路由/记账/429 共享额度/503 不回退 | `AgentLlmController.java:140-168,189-209,231-240` |
| A 写回只追加、按 `agent_item_id` 幂等 | `AgentTodoController.java:93-104,193-241` |
| A 公开面 `/api/v1/**` 默认 Bearer；配额端点有 `agent_calls_month` | `ApiTokenFilter`、`QuotaController.java:44-72` |
| 前端统一 `apiFetch` + 401 跳登录 + 3s 轮询纪律 | `static/auth.js:61-82`、`static/app.js:106-120,125-136` |
| 演示页假数据位置（必须删） | `static/agent-preview.html:205-211,257-279,291-295` |
| 详情页候选写回 UI（保留，唯一写回通道） | `static/task.html:1392-1420,3273-3310` |