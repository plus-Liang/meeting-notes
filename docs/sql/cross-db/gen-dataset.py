# -*- coding: utf-8 -*-
"""Deterministic synthetic dataset for the PostgreSQL <-> MySQL 8 cross-DB check.

Same rows, same values, byte-identical CSV for both engines:
  task 50,000 / task_result 50,000 / dead_letter 10,000 / share_link 20,000
Base timestamp is FIXED (2026-12-01T00:00:00Z) so the dataset is reproducible.
Output: <out>/task.csv, task_result.csv, dead_letter.csv, share_link.csv

Usage: python docs/sql/cross-db/gen-dataset.py --out D:\\temp\\crossdb
"""
import argparse
import csv
import hashlib
import io
import json
import os
from datetime import datetime, timedelta, timezone

BASE = datetime(2026, 12, 1, 0, 0, 0, tzinfo=timezone.utc)
N_TASK = 50_000
N_DEAD = 10_000
N_SHARE = 20_000
TRANSCRIPT = "这是一段用于性能对比的合成转写文本，不含真实数据。" * 8
TODO = '[{"text": "待办 A", "owner": "甲"}, {"text": "待办 B", "owner": "乙"}]'
KEYWORDS = '["合成", "性能", "EXPLAIN"]'


def ts(dt):
    return dt.strftime("%Y-%m-%d %H:%M:%S")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    task_status = ["DONE", "DONE", "DONE", "DONE", "DEAD", "RUNNING", "PENDING", "RETRYING"]
    src_types = ["UPLOAD", "FETCH", "PASTE", "RECORD"]
    ai_tiers = ["CLOUD", "LOCAL", "EXTRACTIVE"]
    templates = ["meeting", "course", "interview", "podcast", "shortvideo"]

    def opened(name):
        fh = io.open(os.path.join(a.out, name), "w", encoding="utf-8", newline="")
        return fh, csv.writer(fh, lineterminator="\n")

    t, tw = opened("task.csv")
    for g in range(1, N_TASK + 1):
        user_id = 1 if g <= 45_000 else 2 + (g % 19)
        created = BASE - timedelta(days=g % 180, seconds=g % 86_400)
        deleted = (BASE - timedelta(days=g % 7)) if g % 20 == 0 else None
        tw.writerow([
            g, user_id, src_types[g % 4],
            "https://example.com/lecture/%d" % g if g <= 45_000 else "https://example.com/other/%d" % g,
            "perfhash-%d" % g,
            600 + (g % 3600), 1024 * (100 + (g % 900)),
            task_status[g % 8], g % 3,
            "ASR_TIMEOUT" if g % 8 == 4 else "",
            ts(created), ts(created), ts(deleted) if deleted else "",
            "[]", 0,
        ])
    t.close()

    r, rw = opened("task_result.csv")
    for g in range(1, N_TASK + 1):
        created = BASE - timedelta(days=g % 180, seconds=g % 86_400)
        rw.writerow([
            g, TRANSCRIPT, "合成摘要：用于 EXPLAIN 对比，不承载业务含义。",
            TODO, KEYWORDS, "{}", ai_tiers[g % 3], templates[g % 5], ts(created),
        ])
    r.close()

    d, dw = opened("dead_letter.csv")
    for g in range(1, N_DEAD + 1):
        created = BASE - timedelta(days=g % 30)
        dw.writerow([
            g, 1 + (g % 45_000), "合成失败原因 #%d" % g,
            json.dumps({"attempt": g % 4, "stage": "asr"}, ensure_ascii=False), ts(created),
        ])
    d.close()

    s, sw = opened("share_link.csv")
    for g in range(1, N_SHARE + 1):
        created = BASE - timedelta(days=g % 180)
        revoked = (BASE - timedelta(days=g % 5)) if g % 10 == 0 else None
        sw.writerow([
            g, 1 + (g % 45_000), 1, hashlib.md5(("token-%d" % g).encode()).hexdigest(),
            ts(BASE + timedelta(days=g % 30)),
            ts(revoked) if revoked else "",
            ts(created), g % 50,
            ts(BASE - timedelta(days=g % 20)),
        ])
    s.close()

    fp = hashlib.md5()
    for name in ("task.csv", "task_result.csv", "dead_letter.csv", "share_link.csv"):
        p = os.path.join(a.out, name)
        fp.update(open(p, "rb").read())
        print("%-18s %8.1f KB" % (name, os.path.getsize(p) / 1024.0))
    print("dataset_fingerprint=" + fp.hexdigest())


if __name__ == "__main__":
    main()
