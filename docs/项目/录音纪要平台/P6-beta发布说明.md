# P6 beta 发布说明（2026-12-14）

> 状态：**beta**。Agent 页已接真实数据（A 代理 → B 编排 → A 内部只读接口 → 真实 LLM）；QA 真实流程与双向独立 review 通过。
> 不是正式版：t5 残余低危项与 t6 观察项见 §5，未对外承诺准确率/完整率。

## 1. 发布内容

| 项 | 版本 / 说明 |
|---|---|
| A `meeting-notes` | `main @ 47649a6`，镜像 build `47649a6-20261214-063238`，Flyway **29** |
| B `insight-agent` | `main @ ddd934f`，镜像 `insight-agent:0.1.0`（sha256:9f9e101d…），`/version` commit=`ddd934f` |
| 默认入口 | `http://127.0.0.1:8080/`（登录后进 Agent 页 `/agent-preview.html`） |
| 运行容器 | A：app/asr/postgres/redis/minio 5/5 healthy；B：`insight-agent-agent-1` healthy（`127.0.0.1:8090`，单副本） |
| 标签 | `v0.4.0-beta`（A/B 本地 annotated tag；**未 push**，见 §6） |

## 2. 本轮交付

- **契约（t1）**：`方案-Agent页接真实数据.md`——浏览器只认 A；A 新增 `/api/v1/agent/sessions` POST/GET/retry 代理；B 新增内网 `/api/v1/sessions`；异步 202+3s 轮询；v1 = 1 条 DONE 材料 + 3 个目标；白名单重建；不自动写回。
- **B 编排接口（t2）**：三端点、幂等（user,task,goal,attempt）、attempt 重试、错误保真（A 的 429/503 分类成 `AGENT_QUOTA_EXCEEDED`/`MODEL_UNAVAILABLE`/`BYOK_UNAVAILABLE`，不再吞成 `TOOL_FAILED`）。
- **A 代理（t3）**：受登录保护的代理/转发；输入白名单（body 出现 `user_id` 等即 400）；材料归属/未删/DONE 预检；免费额度与 `/api/v1/quota` 同源；connect 2s/read 10s；响应按白名单重建（B 的 `reason/debug/transcript` 一律丢弃）。
- **Agent 页（t4）**：演示数据清零，真实接口渲染；失败/空态/轮询停止；3 个目标入口（访谈与自由输入明确不做）；全站不出现费用/置信度；不自动写回。
- **R1 孤儿会话回收（t9）**：B 启动/停机把残留 `queued/running` 幂等回收成 `failed+TIMEOUT`；compose `stop_grace_period: 150s`；实测 SIGKILL 后重启 `orphan_sessions_reclaimed count=1`，同键 200 reused、不同键 202、retry 202 attempt=2 成功。
- **R2 Retry-After 跨端（t9+t10）**：B 只写响应头；A 读头并原样透传到自己的 `Retry-After`，无头/不可解析才默认 5；跨端契约测试用 B 真实 429 形状（头 + `{code,message}`）。
- **R3 令牌空串回退（t10）**：`AGENT_PROXY_TOKEN` 空串/缺省都回退 `AGENT_INTERNAL_TOKEN`（代码级，不依赖 Spring 占位符默认值）。
- **t8**：`StructuringService` 367→297 行（拆解析/落库两职责），既有可维护性门禁唯一阻塞清零。

## 3. 质量状态（如实）

| 门 | 结果 |
|---|---|
| A 单测 | `scripts\test.ps1 -UnitOnly`（JDK 21）exit 0，**1514 / 0 / 0** |
| B 测试 | `pytest -q` **369 passed**；`py_compile` 0 |
| 可维护性 | `tools\check-maintainability.ps1` **0 阻塞 / 4 提示**（提示均为既有 M12/M8） |
| 文档守卫 | `docguard.py all` 0 error |
| QA 真实流程 | 报告 `docs/协作/review/2026-12-14-Agent页真实流程QA.md`：真实登录、3 目标各终态 succeeded、失败注入（SIGKILL/停机）、空态、双用户隔离、不写回 md5、隐私 0 命中、1440/390 无横向滚动；断言 33+17+3+10 全过，`pageerror=0` |
| 独立 review | t5 结论 needs_revision（R1/R2/R3）→ t9/t10 修复 → t11/t12 复审 **pass**（无新增阻塞）；报告 `docs/协作/review/2026-12-14-Agent页链路独立review.md` |

## 4. 部署与复验记录（2026-12-14，本机主栈）

1. A 重建：`GIT_SHA=47649a6 docker compose up -d --build --no-deps app` → 容器 Recreated/Started，`healthy`；`/api/v1/version` = `47649a6-20261214-063238`；`/actuator/health` 的 db/asr/minio/redis 全 UP。
2. B 重建：`GIT_SHA=ddd934f docker compose --profile agent up -d --build agent` → Recreated/Started；`/health` 200；`/version` commit=`ddd934f`；启动日志 `agent_startup token_configured=true`。
3. **发布校验（t6 发现①）**：B compose 改为 `${AGENT_INTERNAL_TOKEN:?…}` 硬校验；实测 `docker compose config --quiet` 有 `.env` exit 0、**无 `.env` exit 1 且报错点名 AGENT_INTERNAL_TOKEN**；`insight-agent/.env` 已落与 A 同值的 token（gitignored，不入库/不入镜像）。
4. A 启动日志：`Agent 会话代理已启用：令牌来源 AGENT_INTERNAL_TOKEN`——A 的 `.env` **没有** `AGENT_PROXY_TOKEN`，t10/R3 回退在真实环境生效。
5. 真实调用：`POST /api/v1/agent/sessions {"task_id":951,"goal":"weekly"}`（Bearer API_TOKEN）→ **200 reused=true**（QA 已建同键会话）；`succeeded`，`stats={llm_calls:1,total_tokens:7647,steps:4,latency_ms:32000}`，`action_items=5`，`source_task_ids=[945,949,951]`，`quota` 实时（ADMIN 不限）。
6. 响应头：`GET /api/v1/agent/sessions/{id}` → `HTTP/1.1 200` + `Cache-Control: no-store`；响应键 = 契约白名单（含 `message/quota`，无 `reason/debug/transcript`）。
7. 页面资源：`/agent-preview.html` 957 行；`王琳|Q4 增长复盘会|0.86|¥|费用|加入待办` **0 命中**。
8. 幂等说明：本轮部署后复验走的是「同键复用」路径（200 reused）——fresh 三目标跑通证据见 t6 报告（同一 commit `47649a6` / `ddd934f` 的真实浏览器记录）。

## 5. 已知限制与残余（非阻塞，均已在 review/QA 报告登记）

- **t5 R4–R12（low）**：A 对 B 的 404 一律落 `SESSION_NOT_FOUND`（create/retry 更应是 `TASK_NOT_FOUND`）；`no-store` 只覆盖 200/202/429-BUSY；8KB 上限在 `@RequestBody` 解析后判定（chunked 可绕）；请求层码「13 条 vs A 常量 12 条」口径待统一；`workbench-preview.html` 仍是未被导航引用的演示页；`agent-preview.html` 957 行触发 M12 提示（技术债）；B 的 `task_id` 未加 `gt=0`；B 预检先于幂等查询；页面不持久化 `session_id`。
- **t6 观察**：SIGKILL 场景 B 未落 `run_meta`（页面显示「0 次调用」）但 A `usage_record` 记 1 次——次数展示与额度口径不一致（建议契约 §5.2/§6.4 注明）；结果出来后 3 个目标入口随空态区隐藏，二次发起需点顶栏「新对话」；B 会话中途被杀先 504、完全停机才是 503。
- **运维硬前提**：B **必须单副本**（启动做全表回收）；容器不要用 `sh -c "uvicorn …"` 包（PID1=sh 会吞 SIGTERM，实测停机 150.3s vs 17.9s；当前 Dockerfile 已是 exec 形式 `CMD ["uvicorn", …]`）；生产必须把 `AGENT_INTERNAL_TOKEN` 落 B 的 `.env`（本轮已加 compose 硬校验）。
- **`docker compose config` 会打印 token 明文**：发布日志/截图不得包含 `config` 输出。
- **契约待 Lead 补**：§5.2/§5.3「重启孤儿回收为 TIMEOUT、重启后新会话可用」；§6.5「B 只写 Retry-After 头、A 读头」。

## 6. 发布建议

- 已打：A `v0.4.0-beta` @ `47649a6`（= 部署镜像的代码 commit）；B `v0.4.0-beta` @ `c12983c`（镜像 commit `ddd934f` + 发布校验 compose 改动）。
- **未 push**：沿用 P5 流程——push GitHub 需用户确认后执行（`git push origin main --tags`，两仓分别执行）。
- **入库前须脱敏**：QA 报告 `docs/协作/review/2026-12-14-Agent页真实流程QA.md` 含本地 QA 账号密码明文（§2 与 §6 两处），本轮**未**把它同步进代码仓；提交前请改写为「重置为受控口令（值不落库）」或改为引用 `artifacts\t6\` 的备份文件。
- 回滚：A 用上一镜像/上一 main 重建 app 即可（数据卷不动）；B `docker compose --profile agent down` 即整体回退，A 主链路不受影响。
- 未验证（不当作通过）：free 用户第 31 次 429 未在真实栈触发（单测覆盖）；`who=null`→「待确认」真实数据未触发；详情页候选勾选写回真实链路未跑（951 候选为空）；30 天长稳、多副本、公网 HTTPS 未验证。

## 7. 变更边界

- 未改 B 的 `eval/` 与 `AGENT.md`；未改 A 的契约文档与 `static/` 之外代码（t4 只改 `agent-preview.html`）。
- QA 环境数据不属产品变更：本地用户 1 密码已重置（原哈希备份在 `artifacts\t6\db-user1-password-hash.bak.txt`，回滚 SQL 见 QA 报告 §6）、新增 `qa_free2`（id=101）、B SQLite 会话与 A `usage_record` 增量。