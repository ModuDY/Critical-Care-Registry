"""Round-4: v1.2 变更后的补充检索。
新增/改写的检索域：
  T* : D10 新框架 —— 队列时间窗未生效 / 历史数据混入 制造伪"中心间无差异"
  U* : D1b —— SOFA 完整度分层的分布台阶 / 部分 SOFA 可比性
  V* : D2 新风险 —— RASS 记录率跨院 3 倍跨度是否与病情无关
  W* : D7 —— prescribed vs delivered (D7 保留，但确认是否饱和)
  X* : 两条红线（SOFA<5/6 替代处理共识 / APACHE II 退化）
  Y* : D3 小时摊分口径（降级为 D5 失效实例，只留 2 条）
"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}

QUERIES = {
    # ---------- D10 新框架（最高优先） ----------
    "T1": "cohort window misalignment multicenter retrospective database between-center variation",
    "T2": "immortal time bias retrospective cohort database critical care",
    "T3": "historical data contamination retrospective intensive care database extraction start date",
    "T4": "measurement-level attribution between-center variation multicenter intensive care outcomes",
    "T5": "decomposition of between-center variation case mix versus data ascertainment ICU",
    "T6": "data extraction window reproducibility multicenter critical care database MIMIC eICU",
    "T7": "RECORD statement reporting data selection dates routinely collected health data",
    "T8": "center effect artefact incidence variation critical care database",
    "T9": "sensitivity of sepsis incidence estimates to observation window start date electronic health record",
    "T10": "comparability of incidence rates across centers different observation periods denominator",
    "T11": "spurious null result between-center comparison data quality ICU benchmarking",
    "T12": "counterfactual recomputation data window shift estimate bias observational study",
    "T13": "eICU-CRD MIMIC-IV multicenter database harmonization incidence differences between hospitals",
    "T14": "first ICU admission cohort definition bias retrospective database sepsis",
    # ---------- D1b ----------
    "U1": "SOFA score missing component handling partial score calculation",
    "U2": "SOFA score completeness proportion of patients all six components available",
    "U3": "missing not at random clinical severity score ICU distribution bias",
    "U4": "derived severity score distribution artefact electronic health record computation",
    "U5": "APACHE II score missing variables summation of available components",
    "U6": "comparability of severity scores across cohorts measurement equivalence ICU",
    "U7": "SOFA threshold sensitivity sepsis cohort definition misclassification",
    "U8": "missing as zero assumption organ dysfunction score sum bias cohort selection",
    # ---------- D2 新风险 ----------
    "V1": "RASS documentation rate variation between intensive care units sedation assessment recorded",
    "V2": "non-documentation bias sedation assessment intensive care record",
    "V3": "sedation assessment frequency measurement bias cohort intensive care record audit",
    "V4": "sedation depth assessment discrepancy between units recording practice",
    # ---------- D7 ----------
    "W1": "CRRT delivered dose versus prescribed dose discrepancy observational",
    "W2": "effluent volume per hour prescription practice continuous renal replacement variation",
    "W3": "continuous renal replacement downtime circuit life delivered dose shortfall",
    # ---------- 两条红线 ----------
    "X1": "SOFA score incomplete components research practice consensus sepsis cohort inclusion",
    "X2": "APACHE II score missing data total score degeneration age points",
    "X3": "handling missing data organ failure score survey research practice critical care database",
    "X4": "Sepsis-3 implementation variation electronic health record measurement",
    # ---------- D3 降级为 D5 失效实例 ----------
    "Y1": "first day cumulative fluid balance ICU admission partial day calculation bias",
    "Y2": "hourly fluid intake output charting timing nurses shift aggregated urine output",
}


def oa(q, n=9):
    url = "https://api.openalex.org/works?" + urllib.parse.urlencode({
        "search": q, "per_page": n,
        "select": "id,doi,title,publication_year,cited_by_count,primary_location,abstract_inverted_index"})
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=45) as r:
        d = json.load(r)
    out = []
    for w in d.get("results", []):
        src = (w.get("primary_location") or {}).get("source") or {}
        inv = w.get("abstract_inverted_index") or {}
        pos = {}
        for word, ii in inv.items():
            for i in ii:
                pos[i] = word
        out.append({"title": w.get("title"), "year": w.get("publication_year"),
                    "doi": (w.get("doi") or "").replace("https://doi.org/", ""),
                    "cites": w.get("cited_by_count"), "venue": src.get("display_name"),
                    "abstract": " ".join(pos[i] for i in sorted(pos))[:340]})
    return out


def main():
    p = "docs/_lit_search_raw.json"
    store = json.load(open(p, encoding="utf-8"))
    fails = []
    for k, q in QUERIES.items():
        if k in store and store[k].get("hits"):
            continue
        ok = False
        for attempt in range(4):
            try:
                store[k] = {"engine": "openalex", "query": q, "hits": oa(q)}
                ok = True
                break
            except Exception as e:
                wait = 20 * (attempt + 1)
                print(f"  retry {k} #{attempt}: {e} (sleep {wait}s)", flush=True)
                time.sleep(wait)
        if not ok:
            fails.append(k)
        print(f"{k} {'OK' if ok else 'FAIL'}: {len(store.get(k, {}).get('hits', []))} hits", flush=True)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(6)
    print("FAILS:", fails, flush=True)


if __name__ == "__main__":
    main()
