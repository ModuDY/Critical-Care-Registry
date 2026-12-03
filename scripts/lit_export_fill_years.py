"""补齐「近五年高被引」——让引用次数排序在近年文献里也有梯度。

为什么单独一个脚本：主脚本的「最新」排序必然取到当年（2026）刚发表的
零引用文献，而「高被引」排序取到的多是 2016 前后奠基性论文，于是
2022～2025 这个区间在 CSV 里几乎是空的（上一轮实测：2022 年 8 条、
2023 年 7 条、2024 年 3 条、2025 年 0 条）。

后果不是「数据少」，而是**「按引用次数排序」翻到第二页就全变成引用数 0**
—— 用户会判断这个排序坏了。

【为什么按「区间一次取」而不是「逐年取」】
逐年取要 4 倍请求（8 主题 × 4 年 = 32 次），而公共接口在批量时 5xx 频发，
32 次请求的重试链会长到几分钟。区间一次取、把 pageSize 提到 20，
8 次请求即可，被 2022 占满的风险由 pageSize 兜住（同一年的论文挤满 20 条
才会发生，而 top20 高被引跨四年的分布实测是分散的）。
"""

import csv
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from lit_export_seed import (  # noqa: E402
    FIELDS, TOPICS, VET_EXCLUDE, epmc, parse,
)

YEAR_RANGE = "[2022 TO 2025]"
PER_TOPIC = 20


def main():
    path = "dist/literature/ccr_literature_seed.csv"
    rows = {}
    if os.path.exists(path):
        with open(path, encoding="utf-8-sig") as f:
            for r in csv.DictReader(f):
                rows[r["lit_code"]] = r
    before = len(rows)
    print("已有 %d 条，补齐 2022-2025 高被引" % before, flush=True)

    for topic, q in TOPICS.items():
        query = "(%s) AND PUB_YEAR:%s AND HAS_ABSTRACT:Y AND %s" % (q, YEAR_RANGE, VET_EXCLUDE)
        try:
            d = epmc(query, "CITED desc", PER_TOPIC)
        except Exception as e:
            print("  %-9s 失败: %s" % (topic, str(e)[:60]), flush=True)
            continue
        got = (d.get("resultList") or {}).get("result") or []
        add = 0
        for rec in got:
            p = parse(rec, topic)
            if p and p["lit_code"] not in rows:
                rows[p["lit_code"]] = p
                add += 1
        print("  %-9s 命中 %-6s 取 %2d 新增 %2d（累计 %d）"
              % (topic, d.get("hitCount"), len(got), add, len(rows)), flush=True)

    out = sorted(rows.values(), key=lambda r: (-int(r["cited_by_count"]), r["title"]))
    with open(path, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS, extrasaction="ignore",
                           quoting=csv.QUOTE_ALL)
        w.writeheader()
        w.writerows(out)
    print("\n%d → %d 条" % (before, len(out)), flush=True)


if __name__ == "__main__":
    main()
