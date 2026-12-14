# 独立审查报告：Agent 页接真实数据链路（t5）

- **审查对象**：`meeting-notes` commit `20e5212`（A 代理）+ `c121632`（Agent 页）、`insight-agent` commit `553f564`（B 编排接口）；工作区无未提交产品代码改动。
- **审查上下文**：t5 独立上下文（未参与 t2/t3/t4 实现），只读产品代码，未改任何产品文件。
- **判据**：`docs/项目/录音纪要平台/方案-Agent页接真实数据.md`（t1 契约，下称"契约"）§3–§8；`rules/review.md`。
- **结论**：**不通过（needs_revision）**——阻塞 3 项、建议 9 项。链路主路径的权限/白名单/失败态/不写回设计基本成立，但 B 侧进程重启会永久锁死 Agent、A↔B 的 busy 等待秒数实际没有接通、A 代理令牌的空值回退与配置模板相矛盾，这 3 项须在发布前处理。

---

## 一、阻塞项（必须改 / 发布前拍板）

### R1（high）B 无"孤儿会话"恢复：一次重启就会永久锁死 Agent

**事实**
- 并发闸只认 `session.status IN ('queued','running')`：`app/orchestrator/store.py:155-162`，`first_active_session()` 命中即 429。
- `SessionService.start()` / `retry()` 在无同键会话时都调用 `_require_idle()`：`app/orchestrator/session_service.py:103,142,187-191`；`retry()` 又只允许 `status=failed`（`:128-134`）。
- 启动装配没有任何回收：`app/main.py:43-48` 只 `build_default_service()`；`Store.init()`（`store.py:84-96`）只建表/补列/建索引，不处理 active 行。
- 优雅停机还会主动留下 `queued` 行：`session_service.py:159-161` `shutdown(wait=False, cancel_futures=True)` 会取消尚未开始的 future，行保持 `queued`。

**影响**：会话执行中/排队中进程被 kill、容器重启、`docker compose restart`（B 的 compose 没有 `stop_grace_period`，默认 10s，120s 会话极易被杀）→ 该行永远停在 `queued/running`：
- 新会话一律 429 `AGENT_BUSY`；
- 该会话 `retry` 返回 409 `SESSION_NOT_RETRYABLE`；
- GET 永远显示 running，页面 150s 后只能"稍后刷新"。
人工改 SQLite 之前，整个 Agent 功能不可用。契约 §4.1/§5.3 的"绝不停在 running"只在进程内异常时成立，进程级故障没有兜底。

**复现**（已执行，非推测）：临时 SQLite 里造一条 `running` 行后 `SessionService.start()`：
```
NEW_SESSION_BLOCKED 429 AGENT_BUSY
GET_OK running
RETRY_BLOCKED 409 SESSION_NOT_RETRYABLE
```
命令：`insight-agent/.venv/Scripts/python.exe -` 内联脚本（`Store.create_session` + `mark_running` + `SessionService.start/get/retry`）。

**必须的修法**（任一，建议第 1 条）：启动时把 `queued/running` 行幂等标为 `failed`（建议 `error_code=TIMEOUT` 或新增 `INTERRUPTED` 并在契约登记），或加"孤儿回收"（按 `started_at`/`created_at` 超时回收）；同时给 B 的 compose 加 `stop_grace_period` 并在发布脚本里确认重启后无 active 行。补一条"重启后新会话可用"的回归测试。

### R2（medium）`AGENT_BUSY` 的等待秒数：B 放 `Retry-After` 头，A 只读 body，契约"B 判定、A 透传"没有接通

**事实**
- B 的 429 只把秒数放在响应头：`app/api/sessions.py:60-64`（`headers["Retry-After"]`），body 是 `{code,message}`；秒数常量 `session_contract.py:52` `BUSY_RETRY_AFTER_SECONDS=5`。
- A 的传输层只保留状态码和 body，丢弃响应头：`AgentProxyClient.java:54-56`（`Raw(int status, String body)`）、`:279-281`。
- A 的 429 落码只从 **body** 读 `retry_after_seconds`，读不到就用默认 5：`AgentProxyClient.java:215-226`。
- 两端测试各自绿、但都在测"对方不存在的形状"：A 的 `AgentProxyClientTest.java:199-208` 与 `AgentProxyTransportTest.java:86-96` 用 `{"retry_after_seconds":3}` 的 body；B 的 `tests/test_sessions_lifecycle.py:105-107` 断言 `Retry-After: 5` 头。

**影响**：今天 B 常量正好是 5，用户看到的秒数"碰巧"正确；一旦 B 把等待时间调成别的值（或按负载计算），A 仍返回 5，页面文案与 `Retry-After` 都是错的，且两端测试不会红。契约 §6.5 的"由 B 判定，A 原样透传"实际未实现。

**必须的修法**：二选一并补一条跨端契约测试（A 的 Transport 测试断言读 B 真实响应头，或 B 测试断言 body 含 `retry_after_seconds`）：A 读 `Retry-After` 头（推荐，符合 t3 备案②的"标准头"方向）；或 B 在 body 加 `retry_after_seconds`。改完同步 §6.5 的措辞。

### R3（medium）`AGENT_PROXY_TOKEN=` 空串不会回退 `AGENT_INTERNAL_TOKEN`，照 `.env.example` 配置会把整个代理面关掉

**事实**
- yml 用嵌套默认值：`application.yml:294` `token: ${AGENT_PROXY_TOKEN:${AGENT_INTERNAL_TOKEN:}}`。
- `.env.example:211-213` 明确写了"留空则回退 AGENT_INTERNAL_TOKEN"，并给出 `AGENT_PROXY_TOKEN=` 空行。
- 但 Spring 的占位符默认值只在属性**缺失**时生效，**存在但为空串**时取空串。已用项目同版本 spring-core 6.2.19 实测：
```
EMPTY=[]                                  # AGENT_PROXY_TOKEN="" 存在
ABSENT=[internal-64-chars-value]          # AGENT_PROXY_TOKEN 不存在
```
- A 的 `AgentProxyProperties.isEnabled()` 见空 token 即禁用（`AgentProxyProperties.java:44-46`），随后所有请求 503 `AGENT_UNAVAILABLE`。
- 当前生产 `.env` 恰好没有 `AGENT_PROXY_TOKEN` 这一行（已核对，只打印 key 与长度），所以现在能回退；但任何人按 `.env.example` 补上这一空行，功能就整体 503。

**影响**：部署配置陷阱，属于"照模板配置即坏"。t7/t8 若把 `.env.example` 的内容同步进 `.env`，会在发布时踩到，且日志只会说"代理已禁用"。

**必须的修法**（任一）：`AgentProxyProperties` 在 token 为空时显式回退 `AGENT_INTERNAL_TOKEN`（构造注入或 `@Value` 读取，代码级兜底最稳）；或删掉 `.env.example` 的 `AGENT_PROXY_TOKEN=` 空行并写明"不设置即回退，禁止设空值"，同时在启动日志里区分"未设置"与"设为空"。建议加一条 `AGENT_PROXY_TOKEN=""` + `AGENT_INTERNAL_TOKEN` 非空的配置测试。

---

## 二、建议项（可排期，不阻塞主路径）

### R4（low）创建/重试路径的 B 404 被落成 `SESSION_NOT_FOUND`，语义不对
`AgentProxyClient.java:187-188` 对 404 一律 `SESSION_NOT_FOUND`，而 B 在 `_preflight` 里任务不存在会返回 404 `TASK_NOT_FOUND`（`session_service.py:171-172`）。A 自己已先校验材料，只有 TOCTOU（A 校验后材料被删）或重试时材料被删才会命中，但用户会看到"会话不存在或无权访问"而不是"材料不存在或无权访问"。建议按 `Operation` 分流：CREATE/RETRY 的 404 → `TASK_NOT_FOUND`，GET 的 404 → `SESSION_NOT_FOUND`，并补测试。

### R5（low）`no-store` 只覆盖 200/202 与 429-BUSY，4xx/5xx 没有
`AgentSessionController.java:234-236` 只给成功响应加 `Cache-Control: no-store`；其余 `ApiException` 走 `ApiExceptionHandler.java:32-48`，不带该头。错误体只有 `{code,message}`、无会话数据，实际缓存风险低；但契约 §3.3 写的是响应 `Cache-Control: no-store`。建议在 controller 级统一加（或给该路径加一个只设 no-store 的拦截器/Advice），或在契约里明确"错误响应不需要"。

### R6（low）8KB 上限按 `Content-Length` 判，chunked 请求可绕过，且 body 已先被解析
`AgentSessionController.java:172-180` 在 `@RequestBody JsonNode` 解析之后才看 `getContentLengthLong()`；`-1`（chunked）直接放行。契约 §3.3 的"POST ≤8KB"目前只在正常长度头下成立。t3 备案⑤已诚实声明；建议加一个前置 `Filter`/`ContentCachingRequestWrapper` 计数，或至少在契约里把"8KB 是软上限"写清楚。

### R7（low）"14 条请求层错误码"与代码/契约表不一致
`AgentSessionContract.java:15-17` 写"14 条"，但契约 §5.1 表是 13 行；A 常量是 12 条（`UNAUTHORIZED` 由 `ApiTokenFilter` 负责，不在 Contract）。数字对不上不影响行为，但验收会按数字核对。建议统一为"13 条（其中 1 条由既有过滤器负责）"并同步契约。

### R8（low）契约 B2"全树 0 命中"未满足：`workbench-preview.html` 仍有演示数据
`workbench-preview.html:396`（Q4 增长复盘会）、`:440-441`（王琳）仍在，`agent-preview.html` 本身已 0 命中。该页没有被任何导航引用（`grep workbench-preview.html static/` 0 命中），是孤立原型；但契约 §8.2 B2 写的是"全树"。请 Lead 二选一：把 B2 判据限定为 `agent-preview.html`（并在契约里写明理由），或另开卡清理/删除该原型页。t5 不能改产品页，故只登记。

### R9（low）Agent 页 957 行触发 M12"前端文件过大"，未登记技术债
`tools/check-maintainability.ps1` 当前 **阻塞 0 / 提示 4**：新增提示 `agent-preview.html = 957 行（>600）`（另有 settings.html/shell-app.css 两条既有）。门禁通过（exit 0），但按项目惯例 >600 的前端文件应登记到 T4.54 的技术债清单；t4 报告未提。建议登记后再关闭。

### R10（low）B 没有校验 `task_id` 为正整数
`app/api/sessions.py:50-57` 的 `SessionRequest.task_id: int` 没有 `gt=0`；契约 §3.4 要求"B 必须校验 task_id 正整数"。A 永远发正数，实际会落到 A internal 404，但 B 作为独立内网接口应按契约在入口 400 `INVALID_PARAM`。加 `Field(gt=0)` 与用例。

### R11（low）同键复用的幂等路径也被预检挡住
`SessionService.start()` 在查 `latest_by_key` 之前先 `_preflight`（`session_service.py:95-102`）：同键已成功/失败的会话，只要 A internal 暂时不可达或材料已被删，POST 就返回 503/404/409，而不是契约 §3.3 的"已存在终态 200 reused"。GET 仍可读，影响有限；若希望"复用不依赖下游"，把幂等查询提到预检之前。A 侧同样先做材料/额度预检（`AgentSessionController.java:80-87`），契约的预检顺序本身允许，故只作建议。

### R12（low）页面不持久化 session_id，"额度刚好用完 + 刷新"后旧结果不可达
`agent-preview.html` 无 localStorage/sessionStorage（grep 0 命中）；浏览器刷新后只能靠"再点一次同一目标"触发同键 POST 恢复（`agent-preview.html:574`）。但 A 在复用前也做额度预检（`AgentSessionController.java:86-87`），若该会话正好用掉第 30 次，刷新后再次 POST 会 429，旧结果无法从页面找回；v1 又没有会话列表端点。属产品边界，建议在契约/页面上写明"刷新后重新发起同一目标"，或后续加会话历史。

---

## 三、已验证（本次实跑）

| 项 | 命令 | 结果 |
|---|---|---|
| A 全量单测 | `scripts\test.ps1 -UnitOnly`（JDK21 / Maven 3.9.9） | **1504/0/0，BUILD SUCCESS，exit 0**；脚本汇总 1492（排除 smoke/E2E） |
| A 新增 5 个测试类 | `mvn -Dtest=AgentSessionViewTest,AgentSessionControllerTest,AgentProxyClientTest,AgentProxyTransportTest,AgentProxyPropertiesTest test` | **62/0/0**（6+20+3+20+13），MVN exit 0 |
| B 全量测试 | `.venv\Scripts\python.exe -m pytest -q` | **362 passed，exit 0** |
| B sessions 专项 | `pytest tests/test_sessions_api.py tests/test_sessions_lifecycle.py -q` | **17 passed，exit 0** |
| A 可维护性门禁 | `tools\check-maintainability.ps1` | **阻塞 0 / 提示 4，通过，exit 0** |
| Agent 页内联脚本 | 提取两段 `<script>` 后 `node --check` | 两段均 **exit 0**；无重复 id |
| R1 复现 | 内联 Python：造 running 行后 `start/get/retry` | 429 BUSY / running / 409 NOT_RETRYABLE（见 R1） |
| R3 复现 | spring-core 6.2.19 `PropertySourcesPropertyResolver` | `EMPTY=[]`、`ABSENT=[internal…]`（见 R3） |

**静态核对结论**
- 权限：新公开端点未加任何 `ApiTokenFilter` 豁免（`ApiTokenFilter.java:72-106` 无 `agent/sessions`），身份只取 `UserContext`；B 三端点全部 `require_service_token`（`sessions.py:83-99,117-154`），body.user_id 必须等于 `X-User-Id`；GET/retry 均按 user_id 过滤；B 的 `X-Agent-Token` 常量时间比较。
- 白名单：A 的 `AgentSessionView` 重建响应，`debug/reason/transcript/model`（含嵌套层）在单测中 0 出现；`artifact` 仅 succeeded；error_code 只认 7 条；`message` 仅 failed。B 的 `build_payload` 13 键 + `whitelist_artifact` 丢弃无来源/无 what 条目。
- 失败态：请求层 13 条码与固定中文集中在 `AgentSessionContract`；B 的 409/404/429/503 与 A 的 503/504/502 落码矩阵有单测；t4 页面逐字用接口 `message`，429 读 `Retry-After`。
- 不写回：A 请求链只有 `select task`、`QuotaGuard.status`、B 三端点；B 请求链文件静态守卫 `tests/test_sessions_api.py:175-192` 无 candidates/todos，`deliver.py` 仍是唯一持有 candidates 路径的模块；t2 真实冒烟记录 `todos/agent_candidates` md5 三次会话前后不变。页面只 POST `/api/v1/agent/sessions` 与 `/retry`，无"加入待办"按钮（grep 0 命中）。
- 契约/UI：3 个 goal、自由输入禁用、访谈入口删除、who=null→「待确认」、来源「材料 #N · 第 N 段」、stats/额度逐值取接口、150s 停轮询、401 走 `auth.js`，均与 §4.4/§5.1/§8.2 对齐。

---

## 四、未验证 / 发布前置（t6/t7 处理，不当作 t5 结论）

1. **A→B 真实端到端未跑**：当前 8080 的 A 容器创建于 t3 提交之前（镜像 `meeting-notes-app`，created 2026-12-14T02:01Z），没有 `/api/v1/agent/sessions`；t4 用同形桩验证页面层。契约 A3/A4/A6/A7/A8/A11/A12 仍需 t6 在 t7 部署后补测。
2. **B 生产容器 `AGENT_INTERNAL_TOKEN` 长度为 0**（`docker exec … wc -c` = 0）→ B 新端点现在会一律 503；t7 必须把 A 的同值 token 注入 B 的 `.env` 并重建 agent 容器，否则整条链路不可用。网络已确认：B 容器别名 `agent` 与 A 的 `app` 同在 `meeting-notes_default`，`http://agent:8090` 可解析。
3. **高风险门**：本卡同时触碰额度（钱）与跨用户隔离（越权），按 AGENTS.md §6 / 契约 §8.4 还需**不同模型的异构只读复核**；t5 是独立上下文但同模型，不能替代该门。

---

## 五、对 t3 四条备案的逐条结论

| 备案 | 结论 |
|---|---|
| ① 新增 `AgentSessionContract`/`AgentSessionView` 两文件守 M3 + 单一事实源 | **成立**。文件 133/215 行、方法均短；码/文案只在 Contract，白名单只在 View；controller/client 引用同一份。门禁 0 阻塞（仅有既有/前端提示）。 |
| ② `AGENT_BUSY` 秒数走 `Retry-After` 头、body 保持 `{code,message}` | **A→浏览器成立，A←B 不成立**：A 只读 body、丢弃 B 的头，默认 5 掩盖了断链（R2）。**t10 已修为读头，见 §六/§七**。 |
| ③ `no-store` 仅 200/202 与 429-BUSY | **属实**；4xx/5xx 无该头（R5，低风险）。 |
| ④ 8KB 按 `Content-Length` 判 | **属实**；chunked 可绕过、body 已先解析（R6，低风险；本轮未改）。 |

---

## 六、复审记录（2026-12-14，t11：R1/R2 修复）

**复审对象**：`insight-agent` commit `ddd934f`（R1 孤儿回收 + R2 秒数单源）、`meeting-notes` commit `47649a6`（A 读 `Retry-After` 头；同时修 R3 令牌空串回退）。工作区无产品代码未提交改动。

### R1（B 孤儿会话回收）——已解决

- **实现**：`Store.reclaim_active`（`store.py:166-179`）只 UPDATE `queued/running` → `failed + TIMEOUT + finished_at`，终态行不动、返回 rowcount；`SessionService.reclaim_orphans_at_startup`（`session_service.py:177-207`）在 `build_default_service` 启动时调用，DB 不存在 no-op；`shutdown` 从 `wait=False` 改为 `wait=True` 后再回收（`:165-175`）；`docker-compose.yml` 加 `stop_grace_period: 150s`。
- **独立复现**（临时 SQLite，不碰生产 DB）：
```
reclaim1 2
rows [('q','failed','TIMEOUT'), ('r','failed','TIMEOUT'), ('s','succeeded',None)]
reclaim2 0
active None
shutdown_elapsed 1.21 row succeeded None active None   # 真实 ThreadPoolExecutor + wait=True
queued_before queued -> queued_after failed TIMEOUT active None
```
- **回归**：`pytest -q` **369 passed**（t9 报告 369，一致）；`test_store.py` 覆盖只动 active/幂等/终态不改；`test_sessions_lifecycle.py` 覆盖启动回收后新会话 202、同键 200 reused、旧会话 retry 202 attempt=2、成功会话 retry 409、queued 未启动停机回收、DB 不存在不建库、`build_default_service` 启动回收。**接受**。

### R2（`Retry-After` 单源）——已解决

- **B**：保持只写响应头（`app/api/sessions.py:60-64`），body 严格 `{code,message}`；新增 `test_busy_seconds_come_from_one_source_not_hardcoded` 把常量 monkeypatch 成 9，断言头 `Retry-After: 9` 且 body 无 `retry_after_seconds`。
- **A**：`Raw` 携带 `retryAfterHeader`（`AgentProxyClient.java:51,283`），429 只认头（`:190,219-235`），无头/非正整数/HTTP-date → 默认 5；`AgentProxyTransportTest` 用本地真 HttpServer 复刻 B 的 429 形状（头 + `{code,message}` + no-store），覆盖非默认头 9→9、无头→5；`AgentSessionControllerTest#busyRetryAfterHeaderFromBBecomesOwnRetryAfterHeader` 断言 A 自己的响应头同步 9，且 B 英文 message 不外露。A 全量 **1514/0/0**（复跑确认），定向 72/0/0。
- **接受**。

### 复审裁决（round 2）

**通过（pass），无新增阻塞**。R1/R2 的验收行为均有代码级 + 独立复现 + 测试三层证据。以下为不影响本轮通过的残余项，交 t7/Lead：

1. **契约文档需补**（t9 已列）：§5.2/§5.3 写明"重启遗留 active 回收为 TIMEOUT、重启后新会话可用、旧会话可 retry"；§6.5 写明"B 只写 `Retry-After` 头、A 读头，body 严格 `{code,message}`"。当前契约仍写 `retry_after_seconds`，与实现不一致。
2. **单副本是硬前提**：启动回收会 UPDATE 全表 active 行；若滚动部署时新旧两个 B 同时活着，新实例会把旧实例正在跑的会话标 failed。contract §6.5 已是单进程，t7 必须保证"先停旧再起新、绝不 scale/replicas>1"，建议在部署脚本/README 写死。
3. **`TIMEOUT` 复用是语义折中**：重启孤儿显示"处理超时，本次没能完成"；可 retry、在 7 条白名单内，但审计上无法区分真超时与进程中断。t9 已说明 v1 不新增 `INTERRUPTED`，后续可评估。
4. **最坏停机仍可能 SIGKILL**：单步 60s 可跨过 120s 会话预算，150s grace 仍可能不够；这种情况由下次启动回收兜底，不会永久锁死，但会丢失"优雅退出"的证据。
5. **测试隔离小风险**：`TestClient(app)` 的 lifespan 会调 `build_default_service()` → 对默认 `./data/agent.db` 做一次启动回收；当前仓库无该文件（实测）所以无副作用，若开发者把 `AGENT_DB_PATH` 指向真实库再跑测试，测试可能改动该库。建议测试 helper 显式注入隔离 DB，或让 `running_api` 不触发 lifespan 的默认 service。
6. 本轮**未**在真实容器上复跑 SIGKILL/SIGTERM（t9 有容器证据）；A→B 真实端到端仍归 t6/t7，与 t5 结论相同。

---

## 七、复审记录（2026-12-14，t12：A 端 R2/R3）

**复审对象**：`meeting-notes` commit `47649a6`（A 读 `Retry-After` 头 + 令牌空串回退）。HEAD 未变、工作区干净；未改产品代码。

### R2（A 读取 Retry-After 头）——已解决

- **实现**：`AgentProxyClient.Raw` 增加 `retryAfterHeader`（`AgentProxyClient.java:51`），生产传输层从 `ClientHttpResponse` 读头（`:283`）；429 落码只调 `busy(raw.retryAfterHeader())`（`:190,219-238`），**不再解析 body**。
- **解析**：空/非正整数/`NumberFormatException`（HTTP-date）→ null → 默认 5；正整数原样用。
- **测试**：`AgentProxyClientTest` 22 例覆盖"头 9→9、无头→5、body 里 3 但无头→5、HTTP-date→5"；`AgentProxyTransportTest` 5 例用本地真 `HttpServer` 复刻 B 的 `_problem()` 形状（`Retry-After` + `Cache-Control: no-store` + `{code,message}`），覆盖 5/9/无头；`AgentSessionControllerTest#busyRetryAfterHeaderFromBBecomesOwnRetryAfterHeader` 断言 A 自己的响应头同步 9 且 B 的英文 message 不外露。
- **实跑**：定向 5 类 **72/0/0**（11+22+5+21+13）；全量 `scripts\test.ps1 -UnitOnly` **1514/0/0，exit 0**。**接受**。

### R3（token 空串回退）——已解决

- **实现**：yml 拆成 `token: ${AGENT_PROXY_TOKEN:}` + `internal-token: ${AGENT_INTERNAL_TOKEN:}`（`application.yml:293-296`）；`AgentProxyProperties.effectiveToken()` 在代理令牌 blank/null 时回退 internal，`isEnabled()` 与 `AgentProxyClient.restExchange` 都用生效令牌；启动日志只打印令牌来源。
- **测试**：`AgentProxyPropertiesTest` 11 例覆盖空串/缺省回退、显式优先、两者都空、空白令牌、binder 级 `app.agent.proxy.token=` 空串 + internal 非空仍启用；`.env.example` 原文案"留空则回退"在修复后对空串/缺省都为真，无需改模板。
- **实跑**：同上定向/全量通过；`git status` 无产品代码未提交改动。**接受**。

### 复审裁决（t12）

**通过（pass），无新增阻塞**。R2/R3 的验收行为均有代码级 + 测试证据；A 侧全量 1514/0/0 零回归。残余（不影响本轮）：
1. 契约 §6.5 仍写 `retry_after_seconds`，需 Lead 改为"B 只写 `Retry-After` 头、A 读头、body 严格 `{code,message}`"（t9/t11 已列）。
2. `DEFAULT_RETRY_AFTER_SECONDS=5` 仍是 B 常量的镜像；B 正常总发头，仅"头缺失"时兜底。若未来 B 改常量而头链路断，A 会回落到 5，建议契约把"无头=5"写死或让 B 的常量与契约联动。
3. `parseRetryAfter` 对不可解析头会把原值写进 warn 日志；B 是可信内网服务，风险低。
4. 真实 B 容器 429 透传未在本轮复跑（t9 有真实抓包：`retry-after:5`、body_keys=code,message）；仍归 t7 部署后 t6 E2E。
5. t5 报告中的 R4–R12 建议项不在 t10 范围（本轮未改），发布前按 t5 报告排期。