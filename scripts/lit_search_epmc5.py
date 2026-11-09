"""Round-5: D10 的精确攻坚（高精度、低召回，故意用窄检索式）。
目的：不是"找到对手"，而是**证明空白**——每一条查询都直接针对"D10 的主张"的某个组成词，
若全部只返回无关结果，即为"未检索到"的合法依据。
"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
EPMC = "https://www.ebi.ac.uk/europepmc/webservices/rest/search"

QUERIES = {
    # 1) 直接命中：把"观察窗/纳入窗"当作中心间差异的解释项
    "D1": '(TITLE_ABS:"observation period" OR TITLE_ABS:"study period" OR TITLE_ABS:"eligibility window" OR TITLE_ABS:"inclusion window") AND (TITLE_ABS:"explained" OR TITLE_ABS:"attributable" OR TITLE_ABS:"decomposition" OR TITLE_ABS:"contribution") AND (TITLE_ABS:"between-hospital" OR TITLE_ABS:"between-center" OR TITLE_ABS:"between-centre" OR TITLE_ABS:"across hospitals")',
    # 2) 分子/分母错配
    "D2": '(TITLE_ABS:"numerator" AND TITLE_ABS:"denominator") AND (TITLE_ABS:"bias" OR TITLE_ABS:"misclassification") AND (TITLE_ABS:"incidence" OR TITLE_ABS:"rate") AND (TITLE_ABS:"hospital" OR TITLE_ABS:"center" OR TITLE_ABS:"centre")',
    # 3) 数据可得性作为一阶混杂（不是病例组合）
    "D3": '(TITLE_ABS:"data availability" OR TITLE_ABS:"data ascertainment" OR TITLE_ABS:"data capture") AND (TITLE_ABS:"confounder" OR TITLE_ABS:"confounding" OR TITLE_ABS:"bias") AND (TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre" OR TITLE_ABS:"multi-site") AND (TITLE_ABS:"comparison" OR TITLE_ABS:"benchmark")',
    # 4) 编码实践变异（这条一定有人做，用来证明"差异归因"已有传统，但都归到编码/病例组合）
    "D4": '(TITLE_ABS:"coding practice" OR TITLE_ABS:"coding practices" OR TITLE_ABS:"code assignment") AND (TITLE_ABS:"variation" OR TITLE_ABS:"differential") AND (TITLE_ABS:"hospital" OR TITLE_ABS:"center") AND (TITLE_ABS:"incidence" OR TITLE_ABS:"prevalence" OR TITLE_ABS:"sepsis")',
    # 5) 各中心贡献时段不同（协作网/注册库）
    "D5": '(TITLE_ABS:"registry" OR TITLE_ABS:"collaborative" OR TITLE_ABS:"consortium") AND (TITLE_ABS:"sites" OR TITLE_ABS:"centers" OR TITLE_ABS:"centres") AND (TITLE_ABS:"different periods" OR TITLE_ABS:"unequal periods" OR TITLE_ABS:"varying periods" OR TITLE_ABS:"staggered entry")',
    # 6) 回顾性库的"数据起点"报告缺失
    "D6": '(TITLE_ABS:"data collection period" OR TITLE_ABS:"data collection window" OR TITLE_ABS:"accrual period") AND (TITLE_ABS:"reporting" OR TITLE_ABS:"reported") AND (TITLE_ABS:"observational" OR TITLE_ABS:"retrospective") AND (TITLE_ABS:"quality" OR TITLE_ABS:"completeness")',
    # 7) 反事实重算 / 可复算归因（方法学）
    "D7": '(TITLE_ABS:"reanalysis" OR TITLE_ABS:"recomputation" OR TITLE_ABS:"re-computation") AND (TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre") AND (TITLE_ABS:"variation" OR TITLE_ABS:"discrepancy") AND (TITLE_ABS:"database" OR TITLE_ABS:"registry")',
    # 8) "伪零结果"
    "D8": '(TITLE_ABS:"null result" OR TITLE_ABS:"no difference" OR TITLE_ABS:"absence of difference") AND (TITLE_ABS:"multicenter" OR TITLE_ABS:"between-center" OR TITLE_ABS:"across hospitals") AND (TITLE_ABS:"artifact" OR TITLE_ABS:"artefact" OR TITLE_ABS:"data quality" OR TITLE_ABS:"explanation")',
    # 9) ICU 特有的"入科时间/转科"造成的时间窗错位
    "D9": '(TITLE_ABS:"ICU admission time" OR TITLE_ABS:"time of admission" OR TITLE_ABS:"after-hours admission") AND (TITLE_ABS:"cohort" OR TITLE_ABS:"inclusion") AND (TITLE_ABS:"bias" OR TITLE_ABS:"selection") AND (TITLE_ABS:"database" OR TITLE_ABS:"retrospective")',
    # 10) 分母口径三选（我们 v1 的原框架，用来证明这条路已被占）
    "D10": '(TITLE_ABS:"denominator" AND TITLE_ABS:"incidence") AND (TITLE_ABS:"choice" OR TITLE_ABS:"impact" OR TITLE_ABS:"sensitivity") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:"ICU")',
    # 11) 病例组合调整 vs 数据质量：谁被当作解释项
    "D11": '(TITLE_ABS:"case-mix adjustment" OR TITLE_ABS:"risk adjustment" OR TITLE_ABS:"casemix") AND (TITLE_ABS:"data quality" OR TITLE_ABS:"ascertainment") AND (TITLE_ABS:"benchmarking" OR TITLE_ABS:"comparison" OR TITLE_ABS:"profiling")',
    # 12) MIMIC/eICU 类库被反复证明"同一问题不同论文不同答案"
    "D12": '(TITLE_ABS:MIMIC OR TITLE_ABS:"eICU" OR TITLE_ABS:"public critical care database") AND (TITLE_ABS:"discrepanc" OR TITLE_ABS:"inconsisten" OR TITLE_ABS:"disagree" OR TITLE_ABS:"conflicting")',
}


def epmc(q, n=20):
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
        key = "R5_" + k
        if key in store and store[key].get("hits"):
            continue
        try:
            store[key] = {"engine": "europepmc", "query": q, "hits": epmc(q)}
            print(f"{key} OK: {len(store[key]['hits'])}", flush=True)
            for h in store[key]["hits"][:6]:
                print(f"    [{h['pmid']}] {h['year']} {h['journal'][:32]}: {(h['title'] or '')[:95]}", flush=True)
        except Exception as e:
            print(f"{key} FAIL: {e}", flush=True)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(2)


if __name__ == "__main__":
    main()
