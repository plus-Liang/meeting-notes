# cross-db：PostgreSQL 16 ↔ MySQL 8 同数据对照（复跑手册）

目的：用**同一份确定性数据**验证 3 条复杂 SQL 在两个引擎上结果一致、索引收益同向。报告见
[`docs/sql-cross-db.md`](../../sql-cross-db.md)。

## 文件

| 文件 | 作用 |
|---|---|
| `gen-dataset.py` | 生成确定性 CSV（固定基准时间 2026-12-01T00:00:00Z），打印数据集 MD5 |
| `pg-schema.sql` / `mysql-schema.sql` | 两端等价 schema（类型按方言映射：TIMESTAMPTZ→DATETIME、JSONB→JSON、BOOLEAN→TINYINT） |
| `load-pg.sql` / `load-mysql.sql` | 同一份 CSV 分别用 `COPY` / `LOAD DATA LOCAL INFILE` 加载 |
| `pg-queries.sql` / `mysql-queries.sql` | 3 条查询 ×（展示版 + 指纹版）+ Q3/Q3d 的 `EXPLAIN ANALYZE` |

## 一键复跑（Windows PowerShell，仓根执行）

```powershell
$repo = (Get-Location).Path
$csv  = 'D:\temp\crossdb'
python docs\sql\cross-db\gen-dataset.py --out $csv     # 期望：dataset_fingerprint=e71df9e1b4d79cf5ab108a39b765867a

# --- PostgreSQL 侧 ---
docker exec meeting-notes-postgres-1 psql -U mn -d postgres -c "DROP DATABASE IF EXISTS crosscheck"
docker exec meeting-notes-postgres-1 psql -U mn -d postgres -c "CREATE DATABASE crosscheck OWNER mn"
docker cp docs\sql\cross-db\pg-schema.sql meeting-notes-postgres-1:/tmp/pg-schema.sql
docker exec meeting-notes-postgres-1 psql -U mn -d crosscheck -v ON_ERROR_STOP=1 -f /tmp/pg-schema.sql
foreach ($f in 'task.csv','task_result.csv','dead_letter.csv','share_link.csv') {
  docker cp "$csv\$f" meeting-notes-postgres-1:/tmp/$f
}
docker cp docs\sql\cross-db\load-pg.sql meeting-notes-postgres-1:/tmp/load-pg.sql
docker exec meeting-notes-postgres-1 psql -U mn -d crosscheck -v ON_ERROR_STOP=1 -f /tmp/load-pg.sql

# --- MySQL 8 侧 ---
docker run -d --name mn-mysql -e MYSQL_ROOT_PASSWORD=rootpw -e MYSQL_DATABASE=mn_cross `
  -p 3307:3306 swr.cn-north-4.myhuaweicloud.com/ddn-k8s/docker.io/mysql:8.0
docker exec mn-mysql mysql -uroot -prootpw -e "SET GLOBAL local_infile=1"
docker cp docs\sql\cross-db\mysql-schema.sql mn-mysql:/tmp/mysql-schema.sql
docker exec mn-mysql bash -lc "mysql -uroot -prootpw mn_cross < /tmp/mysql-schema.sql"
foreach ($f in 'task.csv','task_result.csv','dead_letter.csv','share_link.csv') { docker cp "$csv\$f" mn-mysql:/tmp/$f }
docker cp docs\sql\cross-db\load-mysql.sql mn-mysql:/tmp/load-mysql.sql
docker exec mn-mysql bash -lc "mysql --local-infile=1 -uroot -prootpw mn_cross < /tmp/load-mysql.sql"

# --- 跑对照查询（加索引前后各跑一次）---
docker cp docs\sql\cross-db\pg-queries.sql meeting-notes-postgres-1:/tmp/pg-queries.sql
docker cp docs\sql\cross-db\mysql-queries.sql mn-mysql:/tmp/mysql-queries.sql
docker exec meeting-notes-postgres-1 psql -U mn -d crosscheck -f /tmp/pg-queries.sql
docker exec mn-mysql bash -lc "mysql -uroot -prootpw mn_cross -t < /tmp/mysql-queries.sql"
```

**判据**：三条指纹相同 —— `Q1 da2c165cc58ba5476f7082cd589126dc`、`Q2 44d4389d8704f8e3a6f5a0ac7910e50a`、
`Q3 0021b09cf7fa590cf9d9d67cec5b4fd0`；加索引（`dead_letter(task_id, id DESC)`）后 Q3a/Q3d 两边耗时大幅下降。

## 注意

- 这是**隔离库**（PG`crosscheck` / MySQL`mn_cross`），不碰产品库 `meetingnotes`；
- MySQL 容器的 root 密码仅本地实验用，不要用于任何真实环境；
- 指纹排序必须用**显式数值键**（见报告 §1），否则两个引擎的 collation 会让"同结果集不同行序"。
