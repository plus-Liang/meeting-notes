#!/usr/bin/env python3
"""按"转写产品"口径出质量报告（2026-12-18 换口径后）。

三条口径（不做待办评测了）：
1. 转写准确率：用实测工具 `tools/asr-meeting-cer.py` 定期复跑（本脚本只打印命令，不代跑）；
2. 要点质量：抽样最近 N 份材料，把 summary/keypoints 摊开给人看（"有没有胡说、有没有漏主干"）；
3. 出稿时延：从 task.created_at → updated_at（DONE 任务的近似完成时间）算 p50/p95。

只读：只发 SELECT，不写库、不改任何表。

用法：
  python tools/quality-report.py --limit 10 --out D:\\cache\\temp\\quality-20261218.md
"""
from __future__ import annotations

import argparse
import json
import os
import statistics
import subprocess
import sys

KEEP_KEYS = ("summary", "keypoints", "keywords", "transcript_punctuated", "ai_tier")


def run_psql(container: str, user: str, db: str, sql: str) -> str:
    completed = subprocess.run(
        ["docker", "exec", container, "psql", "-U", user, "-d", db, "-t", "-A", "-F", "\t", "-c", sql],
        capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60,
    )
    if completed.returncode != 0:
        tail = (completed.stderr or "").strip().splitlines()[-1:] or [""]
        raise SystemExit(f"psql 失败：{tail[0][:200]}")
    return completed.stdout


def latency_rows(container: str, user: str, db: str) -> list[tuple[str, float, float]]:
    sql = (
        "SELECT id, "
        "EXTRACT(EPOCH FROM (updated_at - created_at))::numeric(10,1), "
        "COALESCE(duration_sec, 0) "
        "FROM task WHERE status='DONE' AND deleted_at IS NULL "
        "ORDER BY id DESC LIMIT 50;"
    )
    rows: list[tuple[str, float, float]] = []
    for line in run_psql(container, user, db, sql).splitlines():
        parts = [p.strip() for p in line.split("\t")]
        if len(parts) < 3:
            continue
        try:
            rows.append((parts[0], float(parts[1] or 0), float(parts[2] or 0)))
        except ValueError:
            continue
    return rows


def sample_tasks(
    container: str, user: str, db: str, limit: int, ids: list[int] | None = None
) -> list[dict]:
    # --ids 指定样本时按给定顺序返回；否则取最新 N 份
    if ids:
        in_list = ",".join(str(int(value)) for value in ids)
        where = f"t.id IN ({in_list})"
        ordering = f"ORDER BY array_position(ARRAY[{in_list}]::bigint[], t.id)"
    else:
        where = "t.status='DONE' AND t.deleted_at IS NULL"
        ordering = f"ORDER BY t.id DESC LIMIT {int(limit)}"
    sql = (
        "SELECT t.id, t.scene, COALESCE(t.duration_sec,0), "
        "COALESCE(r.summary,''), COALESCE(r.keywords::text,'[]'), "
        "COALESCE(r.keypoints::text,'[]'), COALESCE(r.ai_tier,''), "
        "COALESCE(r.transcript_punctuated, r.transcript, '') "
        "FROM task t LEFT JOIN task_result r ON r.task_id = t.id "
        f"WHERE {where} "
        f"{ordering};"
    )
    out: list[dict] = []
    for line in run_psql(container, user, db, sql).splitlines():
        parts = line.split("\t")
        if len(parts) < 8:
            continue
        def parsed(raw: str):
            try:
                return json.loads(raw)
            except ValueError:
                return []
        out.append({
            "id": parts[0], "scene": parts[1], "duration_sec": parts[2],
            "summary": parts[3], "keywords": parsed(parts[4]),
            "keypoints": parsed(parts[5]), "ai_tier": parts[6],
            "transcript": parts[7],
        })
    return out


def fmt_duration(seconds: float) -> str:
    seconds = float(seconds or 0)
    if seconds >= 120:
        return f"{seconds / 60:.0f} 分钟"
    return f"{seconds:.0f} 秒"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="转写产品质量报告（只读）")
    parser.add_argument("--limit", type=int, default=10, help="抽样份数")
    parser.add_argument("--ids", default="", help="指定样本 id，逗号分隔（优先于 --limit；按给定顺序）")
    parser.add_argument("--out", default="", help="报告写到哪里（缺省只打印）")
    parser.add_argument("--db-container", default=os.environ.get("EVAL_DB_CONTAINER", "meeting-notes-postgres-1"))
    parser.add_argument("--db-user", default=os.environ.get("EVAL_DB_USER", "mn"))
    parser.add_argument("--db-name", default=os.environ.get("EVAL_DB_NAME", "meetingnotes"))
    args = parser.parse_args(argv)

    ids = [int(part) for part in args.ids.replace("，", ",").split(",") if part.strip().isdigit()]
    rows = latency_rows(args.db_container, args.db_user, args.db_name)
    samples = sample_tasks(args.db_container, args.db_user, args.db_name, args.limit, ids or None)

    lat = sorted(row[1] for row in rows)
    p50 = statistics.median(lat) if lat else 0.0
    p95 = lat[min(len(lat) - 1, int(len(lat) * 0.95))] if lat else 0.0

    lines = ["# 转写产品质量报告", "",
             "> 口径：转写准确率 / 要点质量（人工看）/ 出稿时延。不再统计「待办」类指标。", ""]
    lines += ["## 1. 出稿时延（最近 50 个 DONE 任务，created_at → updated_at）", "",
              f"- 样本：{len(rows)} 个", f"- p50：**{p50:.1f}s**", f"- p95：**{p95:.1f}s**",
              "- 注意：`updated_at` 也会被后续编辑刷新，这里是近似值。", ""]
    if rows:
        avg_audio = statistics.mean(row[2] for row in rows if row[2] > 0) if any(r[2] > 0 for r in rows) else 0
        lines += [f"- 平均音频时长：{fmt_duration(avg_audio)}", ""]

    lines += ["## 2. 要点抽样（人工看：有没有胡说、有没有漏主干）", ""]
    for item in samples:
        lines += [f"### 任务 {item['id']}（{item['scene']}，{fmt_duration(item['duration_sec'])}，{item['ai_tier']}）", "",
                  f"**摘要**：{item['summary'] or '（空）'}", "", "**要点**："]
        kps = item["keypoints"] or []
        if not kps:
            lines.append("- （没有要点）")
        for kp in kps:
            if isinstance(kp, dict):
                lines.append(f"- {kp.get('title') or ''}：{kp.get('detail') or ''}")
            else:
                lines.append(f"- {kp}")
        lines += ["", f"**关键词**：{'、'.join(map(str, item['keywords'] or [])) or '（无）'}", ""]
        snippet = (item["transcript"] or "")[:300]
        lines += [f"<details><summary>原文开头 300 字</summary>", "", snippet, "", "</details>", ""]

    lines += ["## 3. 转写准确率（定期复跑）", "",
              "```powershell",
              "python D:\\new\\tools\\asr-meeting-cer.py --help   # 会议域 CER（AISHELL-4 真实语料）",
              "```", "",
              "口径：CER = 删+替+插 / 参考字数；干净近场约 12%，会议室远场约 60%，对外只承诺前者。", ""]

    text = "\n".join(lines)
    print(text)
    if args.out:
        os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
        with open(args.out, "w", encoding="utf-8") as fh:
            fh.write(text)
        print(f"\n写下：{args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
