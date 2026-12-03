"""把导出的 CSV 转成幂等种子 SQL（两条方言各一份）。

为什么除了 CSV 还要这份：CSV 走页面导入，适合正常使用；
但现场首次铺底、或运维习惯用 DbInit --exec 时，一份可直接执行的 SQL
更快，且不依赖前端是否已部署。

必须绕开的一个坑：tools/db-init/DbSeedIdempotentTest.java 禁止种子脚本
出现 `INSERT INTO ... VALUES (...)` 裸插入（重跑必撞唯一键，门禁直接拦）。
所以这里的每条都是 `INSERT ... SELECT ... WHERE NOT EXISTS`，且**一行一条
语句**——多行 VALUES 里只要有一行已存在，整条就失败，前面那些也进不去。
"""

import csv
import os
import re

SRC = "dist/literature/ccr_literature_seed.csv"
OUT_DIR = "dist/literature"

# ---------------------------------------------------------------
# search_text 拼接预算。必须与 LiteratureService 里的常量逐项相同：
#   BUDGET_TITLE=400  BUDGET_ABSTRACT=900  BUDGET_AUTHORS=300
#   BUDGET_KEYWORDS=200  BUDGET_JOURNAL=100
# 为什么必须一致：search_text 是模糊检索唯一扫的列。若两边拼法不同，
# 「从 CSV 导入」与「走种子脚本灌库」的同一批文献，检索结果会不一样 ——
# 而这种差异在页面上看不出来，只表现为「有几篇怎么搜都搜不到」。
# ---------------------------------------------------------------
BUDGET_TITLE = 400
BUDGET_ABSTRACT = 900
BUDGET_AUTHORS = 300
BUDGET_KEYWORDS = 200
BUDGET_JOURNAL = 100

# 与 Java 侧 appendPart 的 replaceAll("[\\p{Punct}&&[^%._\\-/]]+", " ") 同义：
# 标点换成空格（不是删除），保证词边界。Python 的 \p{Punct} 可用 regex 不支持，
# 故用「中英文标点集合」显式列举 —— 覆盖面只需与文献标题的真实字符集相当。
_PUNCT = re.compile(
    r"[,;:!?\"'“”‘’（）()\[\]【】<>《》{}、。，；：！？…—·~`@#$^&*+=|\\]+")


def _append_part(parts, raw, max_len):
    if raw is None:
        return
    t = str(raw).strip()
    if not t:
        return
    t = t[:max_len]          # 字符级截断，不按字节（会把汉字切成半个）
    t = _PUNCT.sub(" ", t)
    t = re.sub(r"\s+", " ", t).strip().lower()
    if t:
        parts.append(t)


def build_search_text(r):
    """按 LiteratureService.buildSearchText 的同一顺序与预算拼接。"""
    parts = []
    _append_part(parts, r.get("lit_code"), 80)
    _append_part(parts, r.get("title"), BUDGET_TITLE)
    _append_part(parts, r.get("abstract_text"), BUDGET_ABSTRACT)
    _append_part(parts, r.get("authors_text"), BUDGET_AUTHORS)
    _append_part(parts, r.get("keywords"), BUDGET_KEYWORDS)
    _append_part(parts, r.get("journal_name"), BUDGET_JOURNAL)
    return " ".join(parts)


def q(s):
    """SQL 单引号转义。文献标题里带撇号极常见（作者姓名、缩写）。"""
    if s is None:
        return "NULL"
    s = str(s).strip()
    if not s:
        return "NULL"
    return "'" + s.replace("'", "''") + "'"


def n(s, default="NULL"):
    s = str(s or "").strip()
    return s if s and s.lstrip("-").isdigit() else default


def build(rows, schema, with_identity):
    """生成 INSERT ... WHERE NOT EXISTS 语句。

    id 一律不写：MySQL 自增、DM8 IDENTITY 都会自己给。
    显式写 id 会在「库里已有数据」时撞主键，而 lit_code 才是业务唯一键。
    """
    out = []
    for r in rows:
        code = q(r["lit_code"])
        cond = "WHERE NOT EXISTS (SELECT 1 FROM %s.research_literature WHERE lit_code = %s)" % (
            schema, code)
        # 日期列：空值给 NULL 而不是 ''，否则 DM8/MySQL 都会报类型错
        pub_date = ("DATE '%s'" % r["pub_date"]) if r.get("pub_date") else "NULL"
        snap = ("DATE '%s'" % r["snapshot_date"]) if r.get("snapshot_date") else "NULL"
        sql = (
            "INSERT INTO {s}.research_literature (lit_code, title, abstract_text, "
            "journal_name, pub_year, pub_date, volume, issue, pages, doi, pmid, "
            "cited_by_count, author_count, institution_count, first_author, "
            "authors_text, keywords, language, source_name, snapshot_date, "
            "click_count, status, del_flag, search_text)\n"
            "SELECT {code}, {title}, {abs}, {jn}, {py}, {pd}, {vol}, {iss}, {pg}, "
            "{doi}, {pmid}, {cite}, {ac}, {ic}, {fa}, {at}, {kw}, {lang}, {src}, {snap}, "
            "0, 'active', '0', {st}\n{cond};"
        ).format(
            s=schema, code=code, title=q(r["title"]), abs=q(r["abstract_text"]),
            jn=q(r["journal_name"]), py=n(r["pub_year"]), pd=pub_date,
            vol=q(r["volume"]), iss=q(r["issue"]), pg=q(r["pages"]),
            doi=q(r["doi"]), pmid=q(r["pmid"]),
            cite=n(r["cited_by_count"], "0"), ac=n(r["author_count"], "0"),
            ic=n(r["institution_count"], "0"), fa=q(r["first_author"]),
            at=q(r["authors_text"]), kw=q(r["keywords"]), lang=q(r["language"]),
            src=q(r["source_name"]), snap=snap, cond=cond,
            st=q(build_search_text(r)))
        out.append(sql)
    return out


HEADER = """-- {dialect}：文献库种子数据（{count} 条）—— 由 scripts/lit_make_seed_sql.py 生成
--
-- 【为什么是 INSERT ... SELECT ... WHERE NOT EXISTS，不是 INSERT ... VALUES】
-- tools/db-init/DbSeedIdempotentTest.java 明确禁止种子脚本出现裸插入：
-- 重跑时裸 INSERT 必撞 lit_code 唯一键，整个脚本中止，而且是在
-- 装到一半的时候中止。本仓库 013/028/030/033/034/035 全都踩过这个坑。
--
-- 【为什么一行一条语句，不用多行 VALUES】
-- 多行 VALUES 里只要有一行已存在，整条语句失败 —— 它的回滚会带走
-- 本来可以插进去的行。一行一条则「已存在的那行跳过，其余照进」。
--
-- 【为什么 data 里没有 id 列】
-- MySQL 自增 / DM8 IDENTITY 自己给。显式写 id 会在库里已有数据时撞主键，
-- 而 lit_code 才是业务唯一键。
--
-- 【引用数是快照】
-- cited_by_count 取自抓取当日，snapshot_date 同时入库。
-- 页面必须把它与日期一起显示，否则三个月后会被当成实时值质疑。
--
-- 【执行方式】
--   DbInit --exec 040_literature.sql   （先建表）
--   DbInit --exec 041_literature_seed.sql
--   或直接在客户端里整份执行
--
-- 【本脚本不是 install.sh 的默认步骤】
-- 与 017/018/020/024 同类：随包交付但不自动执行 —— 数据该由管理员
-- 按需导入（走页面上传，或显式执行本脚本），而不是每次装机都灌一遍。

"""


def main():
    with open(SRC, encoding="utf-8-sig") as f:
        rows = [r for r in csv.DictReader(f) if r.get("lit_code") and r.get("title")]
    print("读入 %d 条" % len(rows))

    os.makedirs(OUT_DIR, exist_ok=True)
    for dialect, schema in (("mysql", "zing_ccr_db_prod"), ("dm", "zing_ccr_db_prod")):
        stmts = build(rows, schema, dialect == "dm")
        body = HEADER.format(dialect="MariaDB/MySQL" if dialect == "mysql" else "DM8",
                             count=len(rows))
        body += "\n".join(stmts) + "\n"
        p = os.path.join(OUT_DIR, "041_literature_seed.%s.sql" % dialect)
        with open(p, "w", encoding="utf-8", newline="\n") as f:
            f.write(body)
        print("  写出 %s（%d 条语句，%.1f MB）"
              % (p, len(stmts), len(body.encode("utf-8")) / 1048576))

    # 自检：确认没有裸 INSERT VALUES（会被 DbSeedIdempotentTest 拦）
    import re
    bad = 0
    for dialect in ("mysql", "dm"):
        p = os.path.join(OUT_DIR, "041_literature_seed.%s.sql" % dialect)
        sql = open(p, encoding="utf-8").read()
        if re.search(r"(?is)INSERT\s+INTO[^;]*\bVALUES\s*\(", sql):
            bad += 1
            print("  [FAIL] %s 含裸 INSERT ... VALUES" % p)
    print("裸插入自检: %s" % ("通过" if bad == 0 else "失败"))


if __name__ == "__main__":
    main()
