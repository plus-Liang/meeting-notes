# 跨库验证：同一组 3 条复杂 SQL 在 PostgreSQL 16 与 MySQL 8 上跑通并对照（P2 补强）

> 背景：`docs/sql-optimization.md` 原来只有 **PostgreSQL** 证据，而目标岗位里 **MySQL 占合并口径 38%**
> （`freq-report2.md` §4 L123）。本次用**同一份确定性数据**在 MySQL 8 上等价改写并跑通 3 条查询，
> 与 PostgreSQL 侧做 **结果一致性 + 执行计划 + 耗时** 三方对照。
> 结论先说：**3 条查询两边结果完全一致（MD5 指纹相同）**，索引收益两边同向且幅度同量级。

## 0. 环境与数据（同一份数据，两个引擎）

| 项 | PostgreSQL | MySQL |
|---|---|---|
| 版本 | 16（`meeting-notes-postgres-1`） | **8.0.37**（`mn-mysql` 容器） |
| 库 | `crosscheck`（隔离库，**不碰产品库 `meetingnotes`**） | `mn_cross` |
| 字符集/排序 | 默认（UTF-8） | `utf8mb4` / `utf8mb4_0900_ai_ci` |
| 数据 | `task` 50,000 / `task_result` 50,000 / `dead_letter` 10,000 / `share_link` 20,000 | 完全相同的同一份 CSV |
| 数据集指纹 | `md5(四个 CSV 拼接) = e71df9e1b4d79cf5ab108a39b765867a`（两边同一文件） | 同左 |

数据由 `docs/sql/cross-db/gen-dataset.py` 生成（固定基准时间 2026-12-01T00:00:00Z，可复跑）：
**同一份 CSV 分别 `COPY` 进 PG、`LOAD DATA` 进 MySQL**，所以两边是逐字节相同的数据，不是"各造一份"。

## 1. 结果一致性校验（最关键的一张表）

用"指纹版"查询（只输出整数/字符串、NULL 统一写 `'NULL'`、按**显式数值键**排序）对结果做 MD5：

| 查询 | PostgreSQL 指纹 | MySQL 8 指纹 | 一致 |
|---|---|---|---|
| Q1 多表聚合（30 天 × AI 档位） | `da2c165cc58ba5476f7082cd589126dc` | `da2c165cc58ba5476f7082cd589126dc` | ✅ |
| Q2 窗口函数（每账号最近 5 条） | `44d4389d8704f8e3a6f5a0ac7910e50a` | `44d4389d8704f8e3a6f5a0ac7910e50a` | ✅ |
| Q3 keyset + 死信子查询 | `0021b09cf7fa590cf9d9d67cec5b4fd0` | `0021b09cf7fa590cf9d9d67cec5b4fd0` | ✅ |

> **第一次对不上，是排序规则（collation）的坑**：`string_agg(... ORDER BY line)` 与
> `GROUP_CONCAT(... ORDER BY line)` 都按字符串排序，但 PG 的默认 collation 与 MySQL 的
> `utf8mb4_0900_ai_ci` 对 `'1|10|…'` 与 `'1|2|…'` 的顺序不同 → 同样 100 行、同样 2131 字节，
> MD5 却不同。**修法**：指纹排序改用显式数值键（Q1 按日期+档位、Q2 按 user_id+rn、Q3 按 id DESC），
> 两边就完全一致了。这条本身就是一个值得记住的**跨库等价性陷阱**（结果集相同 ≠ 行序相同）。

## 2. 耗时对照（服务端计时，各 5 次取中位数）

PG 用 `EXPLAIN (ANALYZE, BUFFERS)` 的 `Execution Time`；MySQL 用 `SET profiling=1; …; SHOW PROFILES;` 的 `Duration`
（`EXPLAIN ANALYZE` 在 MySQL 8 只给算子 actual time，不给总时长，故改用 profiling 取服务端总耗时）。

| 查询 | PG 前 | PG 后 | PG 收益 | MySQL 前 | MySQL 后 | MySQL 收益 |
|---|---|---|---|---|---|---|
| Q3a 列表页（keyset + 每行死信子查询） | **6.42 ms** | **0.60 ms** | **10.8×** | **57.6 ms** | **0.68 ms** | **85×** |
| Q3d 死信子查询 ×5,000（放大） | **931.2 ms** | **5.31 ms** | **175×** | **9,770 ms** | **15.9 ms** | **615×** |
| Q1 多表聚合（仅对照，不涉及本次索引） | 33.9 ms | — | — | 43.7 ms | — | — |
| Q2 窗口函数（仅对照） | 25.8 ms | — | — | 23.2 ms | — | — |

"前/后"= 加不加 V19 等价索引 `dead_letter(task_id, id DESC)`。原始计时数组见
`D:\new\artifacts\P2-sql\crossdb\{pg,mysql}-server-timings.json`。

**读数注意（不美化）**：
1. 同一个查询形状下 MySQL 的**优化器行为**与 PG 不同：Q3d 无索引时 MySQL 9.77 s、PG 0.93 s（差 10 倍）；
   加索引后 MySQL 15.9 ms、PG 5.31 ms（仍差 3 倍）。这是执行器/缓存实现差异，不是我们的 SQL 写得不一样。
2. Q3a 的绝对耗时都很小（亚毫秒～几十毫秒），**在 50k 行这个量级上"收益倍数"比"绝对毫秒"更有意义**；
   生产库（184 个任务）上两者都是"几毫秒"，索引价值只在行数增长后体现（同 `docs/sql-optimization.md` §5 的局限）。
3. 计时为单机容器、单次执行取中位数，未压并发（压测见 `docs/perf-report.md`）。

## 3. 执行计划关键节点对照（Q3a / Q3d）

| 场景 | PostgreSQL 16 | MySQL 8.0 |
|---|---|---|
| Q3a 优化前 | `Index Scan Backward using task_pkey` + 每行 `Seq Scan on dead_letter (rows=0, loops=21)` | `Limit` ← `Filter(deleted_at is null)` ← `Table scan on task`；相关子查询每行 `Table scan on dead_letter` |
| Q3a 优化后 | 同上主表路径 + `Index Scan using ix_dead_letter_task_id_desc (loops=21)` | `Index lookup on t using ix_task_deleted (user_id=1, deleted_at=NULL) (reverse)` + `Index lookup on d using ix_dead_letter_task_id_desc (task_id=t.id)` |
| Q3d 优化前 | `Seq Scan on dead_letter d2 (loops=5000)` | `Table scan on dead_letter`（5000 次） |
| Q3d 优化后 | `Index Scan using ix_dead_letter_task_id_desc (loops=5000)` | `Covering index scan on dead_letter using ix_dead_letter_task_id_desc` |

两边的主查询都用了 `(user_id, deleted_at)` 逆向/正向扫描——**PG 走 `ix_task_deleted`，MySQL 也走
`ix_task_deleted`（同名索引）**，说明这条索引策略是跨库成立的，不是 PG 专属技巧。

## 4. 方言差异表（改写时逐条踩到的）

| # | PostgreSQL 写法 | MySQL 8 等价写法 | 备注 |
|---|---|---|---|
| 1 | `count(*) FILTER (WHERE …)` | `SUM(CASE WHEN … THEN 1 ELSE 0 END)` | MySQL 无 `FILTER` 子句 |
| 2 | `t.created_at::date` | `DATE(t.created_at)` | `::` 是 PG 专有 |
| 3 | `string_agg(line, E'\n' ORDER BY …)` | `GROUP_CONCAT(line ORDER BY … SEPARATOR '\n')` | 需 `group_concat_max_len` 调大（默认 1024，会静默截断） |
| 4 | `extract(epoch FROM (a - b))` | `TIMESTAMPDIFF(SECOND, b, a)` | 参数顺序相反，且 MySQL 返回整数秒（非小数） |
| 5 | `timestamptz` 字面量 | `DATETIME` 字面量 | 本数据是 UTC 墙钟时间；若生产有 TZ 语义要显式 `CONVERT_TZ` |
| 6 | 命名窗口 `WINDOW w AS (…)` | 同左 | 8.0 也支持，无需改写 |
| 7 | `ONLY_FULL_GROUP_BY`（PG 是"非分组列"检查） | `sql_mode=ONLY_FULL_GROUP_BY`（默认开） | 两边都要求"先聚合、外层再拼串"，所以把指纹查询写成两层子查询 |
| 8 | 默认 collation 的字符串排序 | `utf8mb4_0900_ai_ci` | **结果集相同但行序可能不同**，指纹/对账必须显式数值排序键 |

## 5. 明确"不适用/不可移植"的优化（不要照搬）

1. **部分索引（partial index）不可移植**：PG 能写 `CREATE INDEX … WHERE deleted_at IS NULL`，
   MySQL 8 **不支持部分索引**。本项目的 V19 只用了普通复合索引 `dead_letter(task_id, id DESC)`，所以跨库成立；
   而之前**评估过但未采纳**的 `task(user_id, id DESC) WHERE deleted_at IS NULL` 在 MySQL 上无法等价建立，
   只能退化为全表索引（多维护 `deleted_at`，写放大更贵）。
2. **`jsonb` 包含查询**：PG 的 `labels @> '["x"]'::jsonb`，MySQL 要写 `JSON_CONTAINS(labels, '"x"')`；
   两边都能用，但**索引策略不同**（PG 可 GIN，MySQL 需生成列 + 索引）。本次 3 条 SQL 未用到，故未展开。
3. **`ILIKE`**：PG 独有；MySQL 用 `LOWER(col) LIKE LOWER(?)` 或 `utf8mb4_0900_ai_ci` 大小写不敏感比较。
4. **`EXPLAIN (ANALYZE, BUFFERS)` 的 BUFFERS 指标**：MySQL 无对应列；MySQL 的等价物是
   `performance_schema` / `SHOW STATUS LIKE 'Handler_read%'`，本报告未展开。
5. **执行计划格式**：PG 是树形文本 + `Execution Time`；MySQL 8.0.18+ 有 `EXPLAIN ANALYZE`（树形、无总时长），
   总耗时要靠 `profiling`/`performance_schema`。

## 6. 对简历/面试口径的意义（能说什么、不能说什么）

**能说**：
- "在 MySQL 8.0.37 与 PostgreSQL 16 上跑通同一组 3 条复杂查询（多表聚合 / 窗口函数 / keyset+相关子查询），
  用 MD5 指纹校验结果集一致；给死信子查询加 `(task_id, id DESC)` 索引后，PG 提升 175×、MySQL 提升 615×。"
- "清楚两边方言差异：FILTER→条件聚合、`::date`→DATE、`string_agg`→GROUP_CONCAT、epoch→TIMESTAMPDIFF，
  以及 MySQL 无部分索引这类不可移植优化。"

**不能说**：
- ❌ "生产环境用 MySQL"（本项目生产库是 PostgreSQL 16）；
- ❌ "亿级/百万级数据 MySQL 调优"（本次是 50,000 行合成数据）；
- ❌ "MySQL 慢查询优化做了分区/读写分离"（没做，也没在方案里）。

## 7. 复跑（命令级）

```powershell
# 0) 前置：MySQL 8 容器
docker run -d --name mn-mysql -e MYSQL_ROOT_PASSWORD=rootpw -e MYSQL_DATABASE=mn_cross `
  -p 3307:3306 swr.cn-north-4.myhuaweicloud.com/ddn-k8s/docker.io/mysql:8.0

# 1) 生成同一份数据（固定基准时间，可复现）
python docs\sql\cross-db\gen-dataset.py --out D:\temp\crossdb       # 期望：dataset_fingerprint=e71df9e1…

# 2) 建两端 schema（PG 在 crosscheck 库，MySQL 在 mn_cross 库），并按 §1 拷 CSV 加载
#    （完整命令见 docs/sql/cross-db/README.md）

# 3) 跑对照查询
docker exec meeting-notes-postgres-1 psql -U mn -d crosscheck -f /tmp/pg-queries.sql
docker exec mn-mysql bash -lc "mysql -uroot -prootpw mn_cross -t < /tmp/mysql-queries.sql"

# 判据：三条指纹相同（da2c165c… / 44d4389d… / 0021b09c…）；Q3 前后耗时按 §2 同向大幅下降
```

**通过判据**：① 三条 MD5 指纹两边相同；② 加索引后 Q3a/Q3d 两边都显著下降（本机：PG 10.8×/175×、
MySQL 85×/615×）；③ 数据集指纹一致（`e71df9e1b4d79cf5ab108a39b765867a`）。
