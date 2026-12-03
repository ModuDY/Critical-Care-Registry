"""抓取重症医学领域文献，导出为可直接导入的 CSV（方案 A 的离线数据源）。

为什么用 Europe PMC 而不是 OpenAlex / PubMed：
  · OpenAlex 免费额度是「全网按 IP 共享 $0.10/天」，批量抓几十次就见底；
  · PubMed E-utilities 的 esummary 不返回被引次数，引用数要另找来源；
  · Europe PMC 一次请求同时给 citedByCount、完整 authorList（含机构）、
    卷期页、语种，且无需 API key —— 本仓库 scripts/lit_search_epmc*.py
    已经在用它，字段口径与既有文献核对脚本一致。

输出契约见 docs/文献检索模块-实现计划.md §5.3：
  UTF-8 带 BOM（Windows 上 Excel 直接双击不乱码）、固定 20 列表头。
"""

import csv
import hashlib
import json
import re
import time
import urllib.parse
import urllib.request
from datetime import date

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
EPMC = "https://www.ebi.ac.uk/europepmc/webservices/rest/search"

# 主题按「本平台实际会用到」组织，不是按学科分类硬凑。
# 每个主题两种抓法：CITED desc 拿奠基性高被引，P_PDATE_D desc 拿最新进展
# —— 这样「引用次数排序」和「最新程度排序」两个 tab 里都有真实结果可看，
#    否则新文献引用数必然为 0，一点「按最新」全是 0 引用，用户会以为坏了。
TOPICS = {
    "sepsis": '(TITLE_ABS:"sepsis" OR TITLE_ABS:"septic shock")',
    "sofa": '(TITLE_ABS:"SOFA" OR TITLE_ABS:"Sequential Organ Failure Assessment") AND TITLE_ABS:"score"',
    "aki": 'TITLE_ABS:"acute kidney injury" AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"ICU" OR TITLE_ABS:"critically ill")',
    "ards": '(TITLE_ABS:"ARDS" OR TITLE_ABS:"acute respiratory distress syndrome") AND (TITLE_ABS:"mechanical ventilation" OR TITLE_ABS:"ventilation")',
    "delirium": '(TITLE_ABS:"delirium" OR TITLE_ABS:"ICU" AND TITLE_ABS:"consciousness") AND TITLE_ABS:"intensive care"',
    "nutrition": '(TITLE_ABS:"nutrition" OR TITLE_ABS:"enteral" OR TITLE_ABS:"feeding") AND (TITLE_ABS:"critically ill" OR TITLE_ABS:"ICU")',
    "database": '(TITLE_ABS:"database" OR TITLE_ABS:"registry" OR TITLE_ABS:"electronic health record") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critically ill") AND (TITLE_ABS:"data quality" OR TITLE_ABS:"cohort" OR TITLE_ABS:"multicenter")',
    "covid": '(TITLE_ABS:"COVID-19" OR TITLE_ABS:"SARS-CoV-2") AND (TITLE_ABS:"critically ill" OR TITLE_ABS:"intensive care" OR TITLE_ABS:"ICU")',
}

# 动物医学 / 兽医的排除条件。
# 为什么必须有：上一轮抓回来的 594 条里混进了《An intrauterine grass awn
# foreign body in a dog》这类兽医病例报告 —— 因为 "sepsis" 在兽医文献里
# 是常用词，而 OR 分支只要命中一个词就入选。这种噪声对临床研究者的伤害
# 不是「多了一条」，而是「这个库看着不专业」，一旦被质疑一次，整库的可信度
# 都要重估。故在查询层排除，而不是导入后再人工挑。
VET_EXCLUDE = ('NOT (TITLE_ABS:"dog" OR TITLE_ABS:"dogs" OR TITLE_ABS:"canine" '
               'OR TITLE_ABS:"feline" OR TITLE_ABS:"cat" OR TITLE_ABS:"cats" '
               'OR TITLE_ABS:"equine" OR TITLE_ABS:"bovine" OR TITLE_ABS:"porcine" '
               'OR TITLE_ABS:"veterinary" OR TITLE_ABS:"mouse" OR TITLE_ABS:"mice" '
               'OR TITLE_ABS:"murine" OR TITLE_ABS:"rat" OR TITLE_ABS:"rats" '
               'OR TITLE_ABS:"rabbit" OR TITLE_ABS:"swine" OR TITLE_ABS:"piglet")')

# 每个主题每种排序抓多少条。
# 40 而不是 200：pageSize 越大，单次响应越重（resultType=core 含摘要与
# 完整作者列表，40 条已近 1MB），越容易在公共网关上被截断。
PER_QUERY = 40
# 只要近 12 年：更早的文献元数据质量差（缺 DOI/摘要），且对当前研究参考价值低
YEAR_FROM = 2012

FIELDS = [
    "lit_code", "title", "abstract_text", "journal_name", "pub_year", "pub_date",
    "volume", "issue", "pages", "doi", "pmid", "cited_by_count", "author_count",
    "institution_count", "first_author", "authors_text", "keywords", "language",
    "source_name", "snapshot_date",
]

TAG_RE = re.compile(r"<[^>]+>")


def clean(s):
    """去 HTML 标签、压空白。摘要里常见 <h4> 与 &lt; 实体，直接入库会污染检索。"""
    if not s:
        return ""
    s = TAG_RE.sub(" ", str(s))
    s = (s.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
          .replace("&quot;", '"').replace("&#39;", "'"))
    return re.sub(r"\s+", " ", s).strip()


def norm_doi(doi):
    """DOI 规范化：去掉 https://doi.org/ 前缀并转小写。

    这是 lit_code 的核心。不规范化的话，同一篇文献从 EPMC 拿到
    '10.1007/S00134-021-06506-Y'、从 OpenAlex 拿到
    'https://doi.org/10.1007/s00134-021-06506-y'，会变成两个 code、
    库里出现两条重复记录，而两条各自有独立的点击量。
    """
    if not doi:
        return ""
    d = str(doi).strip().lower()
    for p in ("https://doi.org/", "http://doi.org/", "https://dx.doi.org/",
              "http://dx.doi.org/", "doi.org/", "doi:"):
        if d.startswith(p):
            d = d[len(p):]
    return d.strip().rstrip(".")


def make_code(doi, pmid, title, year):
    if doi:
        return norm_doi(doi)
    if pmid:
        return "pmid:" + str(pmid)
    # 两者都没有：标题+年份哈希。不稳定但可复现，重导时会命中同一条，
    # 不会每次导入都新增一行。
    h = hashlib.sha1((clean(title).lower() + "|" + str(year or "")).encode("utf-8"))
    return "sha1:" + h.hexdigest()[:32]


def epmc(query, sort, n, tries=5):
    """带退避的重试。

    为什么必须重试：EPMC 是公共接口，批量抓时 502/500 与「连接被对端关闭」
    是常态，不是异常情况。上一版没重试，17 次请求挂掉 14 次，只拿到 40 条
    —— 那种结果看起来像「接口不好用」，实际是「没有重试」。
    """
    last = None
    for i in range(tries):
        url = EPMC + "?" + urllib.parse.urlencode({
            "query": query, "format": "json", "pageSize": n,
            "resultType": "core", "sort": sort,
        })
        req = urllib.request.Request(url, headers=UA)
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                return json.load(r)
        except Exception as e:
            last = e
            # 退避 2/4/8/16 秒：公共接口的 5xx 多数是瞬时过载，等一会儿就好；
            # 立刻重试只会让对端更挤
            wait = 2 ** (i + 1)
            print("      重试 %d/%d（%s），等 %ds" % (i + 1, tries, str(e)[:60], wait))
            time.sleep(wait)
    raise last


def parse(rec, topic):
    title = clean(rec.get("title"))
    if not title:
        return None

    pmid = (rec.get("pmid") or "").strip()
    doi = norm_doi(rec.get("doi"))
    year = rec.get("pubYear")
    try:
        year = int(year) if year else None
    except (TypeError, ValueError):
        year = None

    # 出版日期：优先 firstPublicationDate，退 journalInfo.printPublicationDate
    pub_date = ""
    for cand in (rec.get("firstPublicationDate"),
                 (rec.get("journalInfo") or {}).get("printPublicationDate"),
                 (rec.get("journalInfo") or {}).get("dateOfPublication")):
        if cand and re.match(r"^\d{4}-\d{2}-\d{2}$", str(cand)):
            pub_date = str(cand)
            break
    if not pub_date and year:
        # 缺日期的回填当年 01-01。仅影响「同年内」的相对顺序，
        # 不影响「按最新」的跨年排序 —— 列表为空会让排序里出现 null 组。
        pub_date = "%d-01-01" % year

    authors = (rec.get("authorList") or {}).get("author") or []
    names = []
    collective = ""
    for a in authors:
        # 协作组署名的文献（GBD、EASL 指南、儿科 ARDS 共识……）在本字段里
        # 没有 lastName/fullName，只有一个 collectiveName。旧版只读 fullName，
        # 于是这些文献的作者数被算成 0 —— 在「按团队规模排序」里会被排到最末，
        # 而它们恰恰是署名者最多的那批（几百到上千人）。
        if a.get("collectiveName"):
            collective = clean(a["collectiveName"])
            if not names:
                names.append(collective)
            continue
        nm = (a.get("fullName") or "").strip()
        if not nm:
            nm = ((a.get("lastName") or "") + " " + (a.get("initials") or "")).strip()
        if nm:
            names.append(nm)

    # 协作组文献的真实作者名单在 investigatorList，作者数应以它为准。
    # 不读它，作者数就是「1」（只有一个协作组名），仍然失真。
    investigators = (rec.get("investigatorList") or {}).get("investigator") or []
    n_author = max(len(names), len(investigators))

    # 机构数：从作者条目里的作者单位去重。
    # 刻意**只统计不去排序**（计划 §9）：同一科室写成三种很常见，
    # 这个数字只做卡片上的信息量提示。
    inst = set()
    for a in authors:
        for af in (a.get("authorAffiliationDetailsList") or {}).get("authorAffiliation") or []:
            v = clean(af.get("affiliation"))
            if v:
                inst.add(v[:120])

    kw = []
    for k in (rec.get("keywordList") or {}).get("keyword") or []:
        v = clean(k if isinstance(k, str) else k.get("keyword") if isinstance(k, dict) else "")
        if v:
            kw.append(v)

    journal = ""
    ji = rec.get("journalInfo") or {}
    if (ji.get("journal") or {}).get("title"):
        journal = clean(ji["journal"]["title"])
    elif rec.get("journalTitle"):
        journal = clean(rec["journalTitle"])

    authors_text = ", ".join(names[:10])
    if len(names) > 10:
        authors_text += ", et al"

    return {
        "lit_code": make_code(doi, pmid, title, year),
        "title": title[:500],
        # 摘要截断 2000：卡片只显示前几行，模糊检索也够用；
        # 再多会让单行体积失控、导 1000 条时 CSV 上百 MB
        "abstract_text": clean(rec.get("abstractText"))[:2000],
        "journal_name": journal[:250],
        "pub_year": year or "",
        "pub_date": pub_date,
        "volume": clean(ji.get("volume"))[:30],
        "issue": clean(ji.get("issue"))[:30],
        "pages": clean(rec.get("pageInfo"))[:60],
        "doi": doi[:155],
        "pmid": pmid[:30],
        "cited_by_count": int(rec.get("citedByCount") or 0),
        "author_count": n_author,
        "institution_count": len(inst),
        "first_author": (names[0] if names else "")[:120],
        "authors_text": authors_text[:990],
        "keywords": "; ".join(kw)[:500],
        "language": (rec.get("language") or "")[:8],
        "source_name": "epmc",
        "snapshot_date": date.today().isoformat(),
        "_topic": topic,
    }


def main():
    rows = {}
    log = []
    for topic, q in TOPICS.items():
        # 加出版年下限与「有摘要」：无摘要的记录在模糊检索里永远命中不了摘要列，
        # 只会稀释结果集
        base = "(%s) AND PUB_YEAR:[%d TO 2026] AND HAS_ABSTRACT:Y AND %s" % (
            q, YEAR_FROM, VET_EXCLUDE)
        for sort, label in (("CITED desc", "高被引"), ("P_PDATE_D desc", "最新")):
            try:
                d = epmc(base, sort, PER_QUERY)
            except Exception as e:  # 网络抖动不该让整批白跑
                log.append("%s/%s 失败: %s" % (topic, label, e))
                print("  [失败] %s %s: %s" % (topic, label, e))
                continue
            got = (d.get("resultList") or {}).get("result") or []
            added = 0
            for rec in got:
                p = parse(rec, topic)
                if not p:
                    continue
                # 同 code 保留先到的：CITED 那轮先跑，说明它来自高被引集合
                if p["lit_code"] not in rows:
                    rows[p["lit_code"]] = p
                    added += 1
            hit = d.get("hitCount")
            print("  %-9s %-6s 命中 %-7s 取 %2d 新增 %2d（累计 %d）"
                  % (topic, label, hit, len(got), added, len(rows)))
            log.append("%s/%s hit=%s got=%d added=%d" % (topic, label, hit, len(got), added))
            time.sleep(0.6)  # 对公共 API 客气点，别把人家打限流

    out = sorted(rows.values(), key=lambda r: (-r["cited_by_count"], r["title"]))

    # 导出前再做一道人工判据的自动版：查询层的 VET_EXCLUDE 靠摘要命中，
    # 而漏网的往往是「摘要里没写动物、标题里写了」的那类。这里按标题兜一次底，
    # 并把剔除项写进日志 —— 让「剔了哪些」可核对，而不是悄悄消失。
    BAD = ("in a dog", "in dogs", "in a cat", "in cats", "canine", "feline",
           "veterinary", "murine", "in mice", "in rats", "rabbit", "bovine",
           "equine", "porcine", "swine")
    # 期刊名命中也算：仍有漏网的是「标题不含动物名、但发在兽医杂志上」。
    # 上一轮剩下一条《Radiographically guided surgical retrieval...》就属此类，
    # 标题看不出问题，期刊是《The Canadian veterinary journal》。
    BAD_JOURNAL = ("veterinary", "veterinaria", "animal science", "zoolog")
    kept, dropped = [], []
    for r in out:
        low = (r["title"] or "").lower()
        jlow = (r["journal_name"] or "").lower()
        if any(b in low for b in BAD) or any(b in jlow for b in BAD_JOURNAL):
            dropped.append(r["title"][:90])
        else:
            kept.append(r)
    out = kept
    if dropped:
        print("\n按标题剔除 %d 条（动物实验/兽医）：" % len(dropped))
        for d in dropped[:10]:
            print("  -", d)

    path = "dist/literature/ccr_literature_seed.csv"
    with open(path, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS, extrasaction="ignore",
                           quoting=csv.QUOTE_ALL)
        w.writeheader()
        for r in out:
            w.writerow(r)

    print("\n写出 %s：%d 条" % (path, len(out)))
    # 统计四个排序维度是否都有可用数据 —— 这是这批数据能不能支撑页面四 tab 的判据
    if out:
        print("引用数  范围 %d ～ %d" % (min(r["cited_by_count"] for r in out),
                                      max(r["cited_by_count"] for r in out)))
        print("年份    范围 %s ～ %s" % (min(str(r["pub_year"]) for r in out),
                                      max(str(r["pub_year"]) for r in out)))
        print("作者数  范围 %d ～ %d" % (min(r["author_count"] for r in out),
                                      max(r["author_count"] for r in out)))
        print("有DOI   %d / %d" % (sum(1 for r in out if r["doi"]), len(out)))
    with open("dist/literature/_fetch_log.txt", "w", encoding="utf-8") as f:
        f.write("\n".join(log))


if __name__ == "__main__":
    main()
