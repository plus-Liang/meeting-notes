# SQL 优化实测（P2）：3 条复杂查询 + 1 条索引的证据链

> 目的：把「写得动复杂 SQL」从**简历上的形容词**变成**可复跑的查询 + 执行计划 + 前后对比**。
> 全部在本机 Docker 里的 PostgreSQL 16 上实测，**不碰产品库 `meetingnotes` 的数据**：
> 隔离库 `perf_lab` 由 `pg_dump -s` 克隆同构 schema，再灌合成数据。

## 0. 结论先看

| 项 | 查询类型 | 实测 | 结论 |
|---|---|---|---|
| Q1 | 多表聚合（task × task_result × share_link 聚合子查询，`FILTER` 拆成功/失败） | 30 日窗口 / 5 万任务 **31.1 ms** | 聚合写法可用；这是运营统计口径的模板 |
| Q2 | 窗口函数（`row_number` + `lag` + `count(*) over`，每账号最近 5 条） | 5 万行 **44.6 ms** | 一次用上 3 个窗口函数，无自连接 |
| Q3 | 真实列表端点形状（keyset 分页 + 每行死信子查询） | 加索引前 **6.58 ms → 后 1.13 ms**（缓冲区 3370 → 175） | **采纳 V19**：`dead_letter(task_id, id DESC)` |
| Q3d | 把死信子查询放大到 5,000 次 | **1051.4 ms → 6.69 ms（157×）** | 索引收益的主证据 |
| — | 评估过但**未采纳** | `task(user_id, id DESC)`：0.087 ms → 0.067 ms | 收益不足一次写放大，不采 |

**一句话**：慢查询先看计划——本次慢的不是主查询而是**每行的相关子查询**，索引加在 `dead_letter` 上，不是加在 `task` 上。

## 1. 复现方法（命令级）

```powershell
# 1) 建隔离库（幂等：先删再建）
docker exec meeting-notes-postgres-1 psql -U mn -d postgres -c "DROP DATABASE IF EXISTS perf_lab"
docker exec meeting-notes-postgres-1 psql -U mn -d postgres -c "CREATE DATABASE perf_lab OWNER mn"
# 2) 克隆同构 schema（V1..V18 迁移后的真实结构）
docker exec meeting-notes-postgres-1 pg_dump -U mn -s -d meetingnotes > D:\temp\schema.sql
docker cp D:\temp\schema.sql meeting-notes-postgres-1:/tmp/schema.sql
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -v ON_ERROR_STOP=1 -f /tmp/schema.sql
# 3) 灌合成数据：task 50,000 / task_result 50,000 / dead_letter 10,000 / share_link 20,000
docker cp docs/sql/perf-lab-seed.sql meeting-notes-postgres-1:/tmp/seed.sql
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -v ON_ERROR_STOP=1 -f /tmp/seed.sql
# 4) 跑三条查询（脚本里自带 EXPLAIN (ANALYZE, BUFFERS)）
docker cp docs/sql/q1-daily-aggregate.sql meeting-notes-postgres-1:/tmp/q1.sql
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -f /tmp/q1.sql
docker cp docs/sql/q2-window-ranking.sql meeting-notes-postgres-1:/tmp/q2.sql
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -f /tmp/q2.sql
docker cp docs/sql/q3-task-list.sql meeting-notes-postgres-1:/tmp/q3.sql
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -f /tmp/q3.sql          # 优化前
# 5) 应用 V19 后再跑一次（对比）
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -c `
  "CREATE INDEX IF NOT EXISTS ix_dead_letter_task_id_desc ON dead_letter (task_id, id DESC); ANALYZE dead_letter;"
docker exec meeting-notes-postgres-1 psql -U mn -d perf_lab -f /tmp/q3.sql          # 优化后
```

**判据**：`docs/sql/q3-task-list.sql` 的 3a 段 `Execution Time` 从 ~6 ms 级降到 ~1 ms 级，且
3d 段从 ~1000 ms 级降到 ~10 ms 级；`Buffers: shared hit` 显著下降（3370 → 175）。

## 2. Q1 多表聚合（`docs/sql/q1-daily-aggregate.sql`）

口径：最近 30 天，按「天 × AI 档位」统计任务数、成功数、失败数、平均时长，并 LEFT JOIN
分享链接的「条数 + 访问次数」聚合。要点：

- 分享用**预聚合子查询**再 JOIN（避免 `task × share_link` 行爆炸后 `count(*)` 失真）；
- 成功/失败用 `count(*) FILTER (WHERE …)` 一次扫描拆两列；
- 结果 `LIMIT 60`（30 天 × 最多 2 个档位），`ORDER BY day DESC` 走增量排序。

实测（perf_lab，5 万任务 / 2 万分享）：`Execution Time: 31.105 ms`，计划含
`HashAggregate`（分享预聚合 18,000 组）→ `GroupAggregate`（按天 + 档位）→ `Incremental Sort`。

## 3. Q2 窗口函数（`docs/sql/q2-window-ranking.sql`）

口径：每个账号按 `created_at DESC, id DESC` 取最近 5 条，并给出 `row_number`、账号内总任务数、
与上一条的间隔小时数（`lag`）。要点：

- 窗口在 CTE 里一次算完，外层只过滤 `rn <= 5`（避免"先过滤再排名"的语义错误）；
- 三个窗口函数共用同一个 `PARTITION BY user_id ORDER BY created_at DESC, id DESC`，
  所以只排一次序（计划里 `Sort` 只出现一次，`WindowAgg` 两次复用）。

实测：`Execution Time: 44.565 ms`（47,758 行参与窗口）。

## 4. Q3 慢查询优化（`docs/sql/q3-task-list.sql`）

查询形状来自真实端点 `TaskQueryService#list`：`WHERE user_id = ? AND deleted_at IS NULL ORDER BY id DESC LIMIT 21`，
且**每行**再取一条死信原因（`COALESCE((SELECT d.reason FROM dead_letter d WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), NULL)`）。

| 段 | 优化前 | 优化后 | 变化 | 说明 |
|---|---|---|---|---|
| 3a 列表第一页 | 6.576 ms（buffers 3370） | **1.128 ms**（buffers 175） | **5.8×** / 缓冲 19× 少 | 死信子查询从 `Seq Scan 10,000 行 × 21` 变成 `Index Scan` |
| 3b 同条件 COUNT | 3.616 ms | 5.474 ms | 无实质差异（噪声） | 两版都走 `Index Only Scan`，V19 不针对它 |
| 3c 次账号列表 | 0.087 ms | 0.136 ms | 无实质差异（噪声） | 行占比小，`pkey` 倒扫本就够 |
| 3d 死信子查询 ×5,000 | **1051.394 ms** | **6.693 ms** | **157×** | 主证据：`dead_letter` 只缺 `task_id` 索引 |

### 决策记录

- **采纳**：`V19__dead_letter_task_index.sql` —— `CREATE INDEX ix_dead_letter_task_id_desc ON dead_letter (task_id, id DESC)`。
  理由：死信表此前只有主键索引，列表每行都按 `task_id` 过滤 —— 行数一多就是 N 次全表扫。
- **评估后不采纳**：`task (user_id, id DESC) WHERE deleted_at IS NULL`。实测 3a 走 `pkey` 倒扫已经够快
  （单用户自托管时 1 号账号占多数），3c 只有 0.087 → 0.067 ms 的收益，**不值得**多维护一个索引 + 每条写入的维护成本。
  这条记在这里，避免以后有人"顺手再加"。

## 5. 局限（如实写）

1. **库是 PostgreSQL 16，不是 MySQL**：SQL 方言（`FILTER`、`ILIKE`、`@>`、`::date`）不通用；面试被问 MySQL 时要能说清差异，别把 PG 经验说成 MySQL 经验。
2. **数据是合成的**：`perf_lab` 50,000 行以模拟规模，不代表真实业务分布；产品库当前只有 **184 个任务**，这个量级下本查询无论加不加上面的索引都是"几毫秒"——**索引的价值只在行数增长后体现**。
3. 计时取单次 `EXPLAIN ANALYZE`，未做多次取中位数；3b/3c 的 ±2 ms 波动就是这个原因，故不宣称收益。
4. 未测并发（P5 才测 QPS/P95）。
