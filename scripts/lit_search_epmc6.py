"""Round-6: 补跑失败项 + D2 RASS 跨度专项 + D7 强度专项 + D5 报告集专项。"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
EPMC = "https://www.ebi.ac.uk/europepmc/webservices/rest/search"

QUERIES = {
    # 补跑（上轮超时）
    "R5_D6": '(TITLE_ABS:"data collection period" OR TITLE_ABS:"data collection window" OR TITLE_ABS:"accrual period") AND (TITLE_ABS:"reporting" OR TITLE_ABS:"reported") AND (TITLE_ABS:"observational" OR TITLE_ABS:"retrospective") AND (TITLE_ABS:"quality" OR TITLE_ABS:"completeness")',
    "R5_D10": '(TITLE_ABS:"denominator" AND TITLE_ABS:"incidence") AND (TITLE_ABS:"choice" OR TITLE_ABS:"impact" OR TITLE_ABS:"sensitivity") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:"ICU")',
    "R5_D12": '(TITLE_ABS:MIMIC OR TITLE_ABS:"eICU" OR TITLE_ABS:"public critical care database") AND (TITLE_ABS:"discrepanc" OR TITLE_ABS:"inconsisten" OR TITLE_ABS:"disagree" OR TITLE_ABS:"conflicting")',
    # D2 专项：镇静量表记录率的跨单元跨度
    "D2a": '(TITLE_ABS:"sedation scale" OR TITLE_ABS:"sedation assessment" OR TITLE_ABS:"Richmond Agitation") AND (TITLE_ABS:"variation" OR TITLE_ABS:"variability" OR TITLE_ABS:"between units" OR TITLE_ABS:"across units" OR TITLE_ABS:"between ICUs") AND (TITLE_ABS:"documentation" OR TITLE_ABS:"recording" OR TITLE_ABS:"use")',
    "D2b": '(TITLE_ABS:"documentation" OR TITLE_ABS:"charting" OR TITLE_ABS:"recording") AND (TITLE_ABS:"sedation" OR TITLE_ABS:"agitation") AND (TITLE_ABS:"missed" OR TITLE_ABS:"omitted" OR TITLE_ABS:"absent" OR TITLE_ABS:"not recorded") AND (TITLE_ABS:"mechanical ventilation" OR TITLE_ABS:"ventilated")',
    "D2c": '(TITLE_ABS:"pain" AND TITLE_ABS:"sedation" AND TITLE_ABS:"delirium") AND (TITLE_ABS:"assessment" OR TITLE_ABS:"monitoring") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"EHR") AND (TITLE_ABS:"cohort" OR TITLE_ABS:"large")',
    # D7 专项
    "D7a": '(TITLE_ABS:"CRRT" OR TITLE_ABS:"continuous renal replacement") AND (TITLE_ABS:"prescribed dose" OR TITLE_ABS:"dose prescription" OR TITLE_ABS:"target dose" OR TITLE_ABS:"delivered dose") AND (TITLE_ABS:"observational" OR TITLE_ABS:"cohort" OR TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre")',
    "D7b": '(TITLE_ABS:"renal replacement therapy" OR TITLE_ABS:"CRRT") AND (TITLE_ABS:"practice variation" OR TITLE_ABS:"variation in practice" OR TITLE_ABS:"international survey" OR TITLE_ABS:"practice patterns")',
    # D5 专项：派生指标报告集
    "D5a": '(TITLE_ABS:"minimum dataset" OR TITLE_ABS:"minimum data set" OR TITLE_ABS:"core outcome set" OR TITLE_ABS:"reporting items") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"routinely collected" OR TITLE_ABS:"registry") AND (TITLE_ABS:"variable" OR TITLE_ABS:"definition")',
    "D5b": '(TITLE_ABS:"algorithm" OR TITLE_ABS:"phenotype" OR TITLE_ABS:"derived") AND (TITLE_ABS:"version" OR TITLE_ABS:"versioning" OR TITLE_ABS:"provenance") AND (TITLE_ABS:"reproducibility" OR TITLE_ABS:"transparency") AND (TITLE_ABS:"clinical" OR TITLE_ABS:"health")',
    "D5c": '(TITLE_ABS:"silent" OR TITLE_ABS:"hidden" OR TITLE_ABS:"undetected") AND (TITLE_ABS:"data quality" OR TITLE_ABS:"error") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"clinical data warehouse" OR TITLE_ABS:"secondary use")',
    # D1b 专项：缺失与分布形态
    "D1b_a": '(TITLE_ABS:"score distribution" OR TITLE_ABS:"distribution shift") AND (TITLE_ABS:"severity" OR TITLE_ABS:"organ failure" OR TITLE_ABS:"SOFA") AND (TITLE_ABS:"missing" OR TITLE_ABS:"incomplete" OR TITLE_ABS:"completeness")',
    "D1b_b": '(TITLE_ABS:"informative missingness" OR TITLE_ABS:"missingness pattern" OR TITLE_ABS:"patterns of missingness") AND (TITLE_ABS:"critically ill" OR TITLE_ABS:"intensive care" OR TITLE_ABS:"ICU")',
    # D10 专项：医院间比较中的"数据可得性"归因
    "D10a": '(TITLE_ABS:"hospital comparison" OR TITLE_ABS:"hospital profiling" OR TITLE_ABS:"benchmarking") AND (TITLE_ABS:"data quality" OR TITLE_ABS:"ascertainment" OR TITLE_ABS:"measurement") AND (TITLE_ABS:"bias" OR TITLE_ABS:"distortion" OR TITLE_ABS:"confounding")',
    "D10b": '(TITLE_ABS:"reliability adjustment" OR TITLE_ABS:"hierarchical" OR TITLE_ABS:"median odds ratio") AND (TITLE_ABS:"hospital" OR TITLE_ABS:"center" OR TITLE_ABS:"centre") AND (TITLE_ABS:"variation" OR TITLE_ABS:"comparison") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:"outcome")',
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
        key = "R6_" + k
        if key in store and store[key].get("hits"):
            continue
        ok = False
        for attempt in range(4):
            try:
                store[key] = {"engine": "europepmc", "query": q, "hits": epmc(q)}
                ok = True
                break
            except Exception as e:
                print(f"  retry {k} #{attempt}: {e}", flush=True)
                time.sleep(6)
        if not ok:
            print(f"{key} FAIL", flush=True)
            continue
        print(f"{key} OK: {len(store[key]['hits'])}", flush=True)
        for h in store[key]["hits"][:7]:
            print(f"    [{h['pmid']}] {h['year']} {h['journal'][:30]}: {(h['title'] or '')[:92]}", flush=True)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(2)


if __name__ == "__main__":
    main()
