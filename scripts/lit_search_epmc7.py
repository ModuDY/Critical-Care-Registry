"""Round-7: 最后三条红线级核查 + 两个需要"证明空白"的精确检索。
R7a APACHE II 缺项退化为年龄分
R7b "整项恒缺 / 从未测量"（结构性缺失）是否有人写过
R7c 队列窗/入组窗 作为一阶解释项（再试一次，换词）
R7d 镇静评估记录率跨单元跨度
R7e 中国 ICU 多中心数据库 数据质量/口径
"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
EPMC = "https://www.ebi.ac.uk/europepmc/webservices/rest/search"

QUERIES = {
    "R7a": '(TITLE_ABS:"APACHE" AND TITLE_ABS:"age points") OR (TITLE_ABS:"APACHE II" AND (TITLE_ABS:"derivation" OR TITLE_ABS:"recalculated" OR TITLE_ABS:"recalculated score"))',
    "R7b": '(TITLE_ABS:"never measured" OR TITLE_ABS:"not measured at all" OR TITLE_ABS:"structurally missing" OR TITLE_ABS:"item-level missing" OR TITLE_ABS:"whole variable missing" OR TITLE_ABS:"variable entirely missing")',
    "R7c": '(TITLE_ABS:"cohort entry" OR TITLE_ABS:"cohort entry date" OR TITLE_ABS:"enrolment period" OR TITLE_ABS:"enrollment period") AND (TITLE_ABS:"bias" OR TITLE_ABS:"distortion" OR TITLE_ABS:"artifact" OR TITLE_ABS:"artefact") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"database" OR TITLE_ABS:"registry")',
    "R7d": '(TITLE_ABS:"sedation" OR TITLE_ABS:"agitation") AND (TITLE_ABS:"assessment" OR TITLE_ABS:"scale") AND (TITLE_ABS:"proportion of" OR TITLE_ABS:"documented in") AND (TITLE_ABS:"patients" OR TITLE_ABS:"shifts" OR TITLE_ABS:"assessments") AND (TITLE_ABS:"ICU" OR TITLE_ABS:"intensive care")',
    "R7e": '(TITLE_ABS:"China" OR TITLE_ABS:"Chinese") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"ICU" OR TITLE_ABS:"critical care") AND (TITLE_ABS:"database" OR TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre") AND (TITLE_ABS:"data quality" OR TITLE_ABS:"standardization" OR TITLE_ABS:"harmonization")',
    # D10 核心再试：把"窗"当暴露
    "R7f": '(TITLE_ABS:"observation period") AND (TITLE_ABS:"incidence" OR TITLE_ABS:"prevalence" OR TITLE_ABS:"rate") AND (TITLE_ABS:"hospital" OR TITLE_ABS:"centre" OR TITLE_ABS:"center") AND (TITLE_ABS:"comparison" OR TITLE_ABS:"differ")',
    # D1b 核心再试：分布台阶
    "R7g": '(TITLE_ABS:"sum of" AND TITLE_ABS:"available") AND (TITLE_ABS:"score") AND (TITLE_ABS:"missing" OR TITLE_ABS:"incomplete")',
    # 无因果/描述性：STROBE 对"分母与来源人群"的要求
    "R7h": '(TITLE_ABS:"STROBE") AND (TITLE_ABS:"denominator" OR TITLE_ABS:"source population" OR TITLE_ABS:"eligibility")',
}


def epmc(q, n=25):
    url = EPMC + "?" + urllib.parse.urlencode({
        "query": q, "format": "json", "pageSize": n, "resultType": "core", "sort": "CITED desc"})
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=55) as r:
        d = json.load(r)
    out = []
    for w in d.get("resultList", {}).get("result", []):
        out.append({
            "pmid": w.get("pmid") or "", "doi": (w.get("doi") or "").lower(),
            "title": w.get("title"), "year": w.get("pubYear"),
            "journal": (w.get("journalInfo") or {}).get("journal", {}).get("title") or w.get("journalTitle") or "",
            "cites": w.get("citedByCount"),
            "volume": (w.get("journalInfo") or {}).get("volume"), "issue": (w.get("journalInfo") or {}).get("issue"),
            "pages": w.get("pageInfo"), "authors": (w.get("authorString") or "")[:180],
            "abstract": (w.get("abstractText") or "")[:900]})
    return out


def main():
    p = "docs/_lit_search_raw.json"
    store = json.load(open(p, encoding="utf-8"))
    for k, q in QUERIES.items():
        if k in store and store[k].get("hits"):
            continue
        ok = False
        for attempt in range(4):
            try:
                store[k] = {"engine": "europepmc", "query": q, "hits": epmc(q)}
                ok = True
                break
            except Exception as e:
                print(f"  retry {k} #{attempt}: {e}", flush=True)
                time.sleep(6)
        if not ok:
            print(f"{k} FAIL", flush=True)
            continue
        print(f"\n=== {k} OK: {len(store[k]['hits'])}", flush=True)
        for h in store[k]["hits"][:10]:
            print(f"    [{h['pmid']}] {h['year']} {h['journal'][:32]}: {(h['title'] or '')[:95]}", flush=True)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(2)


if __name__ == "__main__":
    main()
