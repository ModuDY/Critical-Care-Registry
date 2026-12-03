"""导入前的数据自检。判据见 README-导入说明 §6。

为什么要有这一步：CSV 是人工经手过的（可能补了中文文献、改过错行），
而导入程序对「lit_code 重复」是 upsert、不报错——重复的那条会静默覆盖前一条，
页面上看不出任何异常，只是少了几篇。这类缺陷只能靠导入前的一次独立检查发现。
"""

import csv
import sys
from collections import Counter

SRC = sys.argv[1] if len(sys.argv) > 1 else "dist/literature/ccr_literature_seed.csv"

REQUIRED = ["lit_code", "title", "pub_date", "snapshot_date"]
EXPECT_COLS = [
    "lit_code", "title", "abstract_text", "journal_name", "pub_year", "pub_date",
    "volume", "issue", "pages", "doi", "pmid", "cited_by_count", "author_count",
    "institution_count", "first_author", "authors_text", "keywords", "language",
    "source_name", "snapshot_date",
]

fails = []


def chk(name, ok, detail=""):
    print("  [%s] %s%s" % ("OK  " if ok else "FAIL", name, ("  — " + detail) if detail else ""))
    if not ok:
        fails.append(name)


def main():
    with open(SRC, encoding="utf-8-sig") as f:
        rd = csv.DictReader(f)
        cols = rd.fieldnames or []
        rows = list(rd)

    print("文件：%s" % SRC)
    print("条数：%d\n" % len(rows))

    print("== 结构 ==")
    chk("表头 20 列且顺序正确", cols == EXPECT_COLS,
        "" if cols == EXPECT_COLS else "实际: %s" % cols)
    chk("必填列齐全", all(c in cols for c in REQUIRED))

    print("\n== 完整性 ==")
    for c in REQUIRED:
        miss = sum(1 for r in rows if not (r.get(c) or "").strip())
        chk("%s 无缺失" % c, miss == 0, "%d 条为空" % miss if miss else "")

    print("\n== 唯一性（重复会让导入静默覆盖）==")
    codes = Counter((r.get("lit_code") or "").strip() for r in rows)
    dup_code = [k for k, v in codes.items() if v > 1]
    chk("lit_code 唯一", not dup_code,
        "重复: %s" % dup_code[:5] if dup_code else "")

    dois = Counter((r.get("doi") or "").strip().lower() for r in rows if (r.get("doi") or "").strip())
    dup_doi = [k for k, v in dois.items() if v > 1]
    chk("doi 唯一", not dup_doi, "重复: %s" % dup_doi[:5] if dup_doi else "")

    # lit_code 与 doi 的一致性：有 DOI 时 code 应等于小写 DOI。
    # 不一致说明上游没规范化，会在导入时产生「同一篇两个 code」。
    bad = 0
    for r in rows:
        d = (r.get("doi") or "").strip().lower()
        c = (r.get("lit_code") or "").strip().lower()
        if d and c != d:
            bad += 1
    chk("有 DOI 的行 lit_code 等于小写 DOI", bad == 0, "%d 条不一致" % bad if bad else "")

    print("\n== 四个排序维度是否有梯度 ==")
    def nums(col):
        out = []
        for r in rows:
            v = (r.get(col) or "").strip()
            if v.lstrip("-").isdigit():
                out.append(int(v))
        return out

    cited = nums("cited_by_count")
    auth = nums("author_count")
    years = nums("pub_year")
    chk("引用次数有梯度", len(set(cited)) > 3,
        "range %d~%d, 0 值 %d 条" % (min(cited), max(cited), cited.count(0)) if cited else "")
    chk("作者数有梯度", len(set(auth)) > 3,
        "range %d~%d" % (min(auth), max(auth)) if auth else "")
    chk("年份跨度 >= 3 年", len(set(years)) >= 3,
        "range %d~%d" % (min(years), max(years)) if years else "")

    print("\n== 快照日期（引用数的可信前提）==")
    snaps = Counter((r.get("snapshot_date") or "").strip() for r in rows)
    chk("snapshot_date 全部一致", len(snaps) == 1, str(dict(snaps)) if len(snaps) > 1 else "")

    print("\n" + ("全部通过，可以导入。" if not fails
                  else "有 %d 项未通过：%s" % (len(fails), ", ".join(fails))))
    sys.exit(0 if not fails else 1)


if __name__ == "__main__":
    main()
