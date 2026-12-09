# 压测报告（P5）：读接口 QPS / P95 / 错误率 + 限流阈值对应关系

> 目的：把「高并发」从简历形容词变成**可复跑的三阈值**，并说清**限流配置与实测容量的关系**。
> 全部在本机 Docker 单实例上实测，只打**只读**接口（不写库、不建任务、不烧配额）。

- 实测日期：2026-12-09
- 宿主：i7-13650HX（14C/20T）/ 31.7 GB / Docker Desktop 29.8.0
- 被测：`meeting-notes-app:latest`（本次重建，含 V19 迁移）+ PostgreSQL 16 + Redis 7，单实例
- 数据：产品库当前 **184 个任务**（这是"日常自托管"的真实量级，不是造出来的）
- 工具：k6（`grafana/k6:latest` 容器，`--add-host host.docker.internal:host-gateway` 回打宿主）

## 0. 结论先看

| 指标 | 实测 | 阈值（gate） | 结论 |
|---|---|---|---|
| 吞吐 QPS | **1619.1 req/s**（20 VU，59,900 请求 / 37.0 s） | — | 单实例读路径余量充足 |
| P95 | **5.41 ms** | < 300 ms | ✓ 通过 |
| P99 | 9.76 ms | — | 长尾稳定 |
| 错误率 | **0.00 %**（0 / 59,900） | < 1 % | ✓ 通过 |
| checks | 100 %（119,800 / 119,800） | = 100 % | ✓ 通过 |
| 登录限流 | 第 **11** 次起 **429 `RATE_LIMITED`** + `Retry-After` | 与 `RATE_LIMIT_LOGIN_PER_WINDOW=10` 一致 | ✓ 配置真实生效 |

**一句话**：读接口在 20 并发下 P95 = 5.4 ms、零错误；限流阈值（10 次/60 s）实测在第 11 次精确触发——
**配置不是摆设，但也不是"压测定出来的容量上限"**，见 §3 的诚实说明。

## 1. 复跑命令（命令级）

```powershell
# 实例已起（docker compose up -d），在仓根执行：
$env:BASE_URL = "http://host.docker.internal:8080"
$env:API_TOKEN = (Select-String -Path .env -Pattern '^API_TOKEN=').Line -replace '^API_TOKEN=',''
$p = (Get-Location).Path

# ① 读接口混合负载（列表 / 状态计数 / 版本 / 限额），含 k6 thresholds：失败即 exit 99
docker run --rm -i --add-host host.docker.internal:host-gateway `
  -e BASE_URL -e API_TOKEN -v "${p}\perf\k6:/scripts" `
  grafana/k6:latest run /scripts/list-read.js

# ② 限流边界探针（只用不存在的随机用户名，不锁真实账号、不写数据）
docker run --rm -i --add-host host.docker.internal:host-gateway `
  -e BASE_URL -v "${p}\perf\k6:/scripts" `
  grafana/k6:latest run /scripts/rate-limit-probe.js
```

**通过判据**：① 输出 `http_req_duration p(95)<300` ✓、`http_req_failed rate<0.01` ✓、`checks rate==1` ✓，
且 k6 退出码 0；② 输出里 429 数量 ≥ 1、`has Retry-After` 与 `code RATE_LIMITED` 均 ✓。

## 2. 读接口实测明细（`perf/k6/list-read.js`）

场景：`ramping-vus` 1 → 20（10 s 爬坡）→ 稳态 20 VU（20 s）→ 归零（5 s），实测 37.0 s。
请求配比：`GET /api/v1/tasks?limit=20` 45%、`GET /api/v1/tasks/counts` 25%、
`GET /api/v1/version` 20%、`GET /api/v1/limits` 10%（后两个免 token，顺带验证鉴权豁免面）。

```
checks_total.......: 119800   3238.1/s        （每条请求 2 个 check）
checks_succeeded...: 100.00%  119800 / 119800
http_reqs..........: 59900    1619.05/s
http_req_failed....: 0.00%    0 / 59900
http_req_duration..: avg=3.00ms med=2.69ms p(90)=4.49ms p(95)=5.41ms p(99)=9.76ms max=18.13ms
data_received......: 226 MB   6.1 MB/s        （列表接口每次带 20 条任务 JSON）
```

解读：
1. **P95 5.41 ms 里含 k6 容器 → 宿主 → Docker 端口映射的往返**，比真实浏览器同机访问偏大，属保守估计；
2. 226 MB / 37 s 的响应体说明瓶颈更可能在**列表 JSON 序列化与体积**，不在数据库（184 行数据，查询本身 <1 ms，见 `docs/sql-optimization.md`）；
3. 这组数字**不能**外推到 ASR 转写 / LLM 调用路径——那些是秒级、且受外部模型服务限制，本次未压（见 §4）。

## 3. 限流阈值 ↔ 实测容量：对应关系（`perf/k6/rate-limit-probe.js`）

配置（`application.yml` 默认值，`.env` 未覆盖 → 容器内 `printenv | grep RATE_LIMIT` 为空，走默认）：

| 键 | 值 | 语义 |
|---|---|---|
| `RATE_LIMIT_ENABLED` | true | 总开关（误伤时 `false` 止血） |
| `RATE_LIMIT_WINDOW_SEC` | 60 | 固定窗口 |
| `RATE_LIMIT_LOGIN_PER_WINDOW` | 10 | 每 IP 每窗口登录次数 |
| `RATE_LIMIT_REGISTER_PER_WINDOW` | 5 | 每 IP 每窗口注册次数 |
| `RATE_LIMIT_TASKS_PER_WINDOW` | 30 | 每用户每窗口提交任务次数 |

探针实测（14 次 `POST /api/v1/auth/login`，随机不存在用户名）：

```
14 次请求 → 10 次通过限流层（返回 401 凭据错）+ 4 次 429
429 响应头含 Retry-After、body 含 "RATE_LIMITED" —— 与上面的 10/60s 精确一致
```

**对应关系的诚实说法（不要吹）**：

- 限流阈值是**防刷下限**，不是容量上限。实测读容量 1619 req/s，而登录限流是 10 次/60 s ≈ 0.17 req/s，
  两者相差约 4 个数量级——**限流不是为了"卡到机器极限"，而是防撞库/防刷**。
- 因此本轮**没有改** `application.yml` 的任何限流默认值：实测结果支持"维持现状"（既没有把正常用户误伤的证据，
  也没有"阈值高到失去防护意义"的证据）。方案 P5 里写的"必要时改配置"，本次判定为**不必要**。
- 多实例语义：拦截器是**单实例内存计数**（`RateLimitInterceptor` javadoc 已声明），多副本时真实上限 = 配置 × 实例数；
  本报告只对单实例成立。

## 4. 局限（如实写，不美化）

1. **单实例、单机、无并发写**：没压 ASR 转写、LLM 调用、上传大文件、批量导入——这些才是真正的重负载，且受外部服务/磁盘限制。
2. **只读比例 100%**：读多写少的真实场景下写路径（PostgreSQL 事务 + 队列 + MinIO 写）未覆盖。
3. **k6 与 app 在同一台机器**：争用同一颗 CPU，实际独立部署时 P95 可能更低也可能更高（取决于网络）；数字只用于"同机相对比较与门槛判定"，不作为 SLA。
4. **数据量小**（184 任务）：`GET /tasks` 的 P95 在大数据量下会上升；`docs/sql-optimization.md` 里给的是查询层结论，不是端到端结论。
5. **计时单次**：未做多轮取中位数；P99 的 9.76 ms 有噪声成分。

## 5. 与简历/README 的口径

- 简历可写：「读接口压测：20 并发下 1619 req/s、P95 5.4 ms、错误率 0」，**不要**写成"系统支持 1600 QPS"
  （会被追问写路径/模型调用；写"读接口"三个字是保护自己）。
- 面试一句话（报告 §6 P5 的口径，改成本次事实）：「限流阈值是防刷下限，实测读容量比它高 4 个数量级；
  阈值与容量都测过，改不改配置有依据，不是拍的。」
