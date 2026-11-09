"""Round-4 改用 Europe PMC REST（OpenAlex 被持续 429 限流）。
Europe PMC 覆盖 MEDLINE/PubMed + PMC 全文 + 预印本，返回 DOI/PMID/期刊/卷期页/作者/摘要，可直接核验。
"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
EPMC = "https://www.ebi.ac.uk/europepmc/webservices/rest/search"

QUERIES = {
    # ---------- D10 新框架（最高优先） ----------
    "T1": '(TITLE_ABS:"cohort window" OR TITLE_ABS:"observation window" OR TITLE_ABS:"study period") AND (TITLE_ABS:"between-center" OR TITLE_ABS:"between-centre" OR TITLE_ABS:"between hospitals" OR TITLE_ABS:"centre variation" OR TITLE_ABS:"center variation") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:ICU)',
    "T2": 'TITLE_ABS:"immortal time" AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:ICU)',
    "T3": '(TITLE_ABS:"retrospective" AND (TITLE_ABS:"data extraction" OR TITLE_ABS:"start date" OR TITLE_ABS:"data cut-off" OR TITLE_ABS:"data cutoff") AND (TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care"))',
    "T4": '(TITLE_ABS:"between-center variation" OR TITLE_ABS:"between-hospital variation" OR TITLE_ABS:"center effect" OR TITLE_ABS:"centre effect") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care")',
    "T5": '(TITLE_ABS:"case mix" OR TITLE_ABS:"case-mix") AND (TITLE_ABS:decomposition OR TITLE_ABS:attribution OR TITLE_ABS:"explained variance") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:hospital)',
    "T6": '(TITLE_ABS:MIMIC OR TITLE_ABS:eICU OR TITLE_ABS:"Critical Care Database") AND (TITLE_ABS:reproducibility OR TITLE_ABS:replication OR TITLE_ABS:harmonization OR TITLE_ABS:"data quality")',
    "T7": '(TITLE_ABS:"RECORD statement" OR TITLE_ABS:"RECORD extension") AND TITLE_ABS:reporting',
    "T8": '(TITLE_ABS:"artefact" OR TITLE_ABS:"artifact" OR TITLE_ABS:"spurious") AND (TITLE_ABS:"incidence" OR TITLE_ABS:"prevalence") AND (TITLE_ABS:"database" OR TITLE_ABS:"registry") AND (TITLE_ABS:"variation" OR TITLE_ABS:"comparability")',
    "T9": '(TITLE_ABS:sepsis AND TITLE_ABS:incidence) AND (TITLE_ABS:"definition" OR TITLE_ABS:"ascertainment" OR TITLE_ABS:"case definition") AND (TITLE_ABS:variation OR TITLE_ABS:comparability OR TITLE_ABS:heterogeneity)',
    "T10": '(TITLE_ABS:"data availability" OR TITLE_ABS:"data completeness" OR TITLE_ABS:"missingness") AND (TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care")',
    "T11": '(TITLE_ABS:"multicenter" OR TITLE_ABS:"multicentre") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"electronic medical record") AND (TITLE_ABS:"heterogeneity" OR TITLE_ABS:"center differences") AND (TITLE_ABS:"incidence" OR TITLE_ABS:"outcome")',
    "T12": '(TITLE_ABS:"historical" AND (TITLE_ABS:"cohort" OR TITLE_ABS:"data") AND (TITLE_ABS:"contamination" OR TITLE_ABS:"legacy" OR TITLE_ABS:"migration")) AND (TITLE_ABS:"database" OR TITLE_ABS:"EHR" OR TITLE_ABS:"electronic health record")',
    "T13": '(TITLE_ABS:"cohort definition" OR TITLE_ABS:"cohort identification" OR TITLE_ABS:"cohort construction") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"database") AND (TITLE_ABS:"bias" OR TITLE_ABS:"validity" OR TITLE_ABS:"reproducibility")',
    "T14": '(TITLE_ABS:"transportability" OR TITLE_ABS:"external validity") AND (TITLE_ABS:"risk prediction" OR TITLE_ABS:"model") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care") AND (TITLE_ABS:"performance degradation" OR TITLE_ABS:"distribution shift" OR TITLE_ABS:"case mix")',
    # ---------- D1b ----------
    "U1": '(TITLE_ABS:"SOFA" OR TITLE_ABS:"sequential organ failure assessment") AND (TITLE_ABS:"missing" OR TITLE_ABS:"incomplete" OR TITLE_ABS:"completeness" OR TITLE_ABS:"availability") AND (TITLE_ABS:"component" OR TITLE_ABS:"variable" OR TITLE_ABS:"data")',
    "U2": '(TITLE_ABS:"organ failure score" OR TITLE_ABS:"organ dysfunction score" OR TITLE_ABS:"severity score") AND (TITLE_ABS:"missing data" OR TITLE_ABS:"data availability") AND (TITLE_ABS:"underreport" OR TITLE_ABS:"reporting")',
    "U3": '(TITLE_ABS:"missing not at random" OR TITLE_ABS:"informative missingness" OR TITLE_ABS:"non-random missingness") AND (TITLE_ABS:"severity" OR TITLE_ABS:"score") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:"hospital")',
    "U4": '(TITLE_ABS:"derived variable" OR TITLE_ABS:"derived variables" OR TITLE_ABS:"computed variable") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"database") AND (TITLE_ABS:"error" OR TITLE_ABS:"validation" OR TITLE_ABS:"reproducibility")',
    "U5": '(TITLE_ABS:"APACHE" AND (TITLE_ABS:"missing" OR TITLE_ABS:"incomplete" OR TITLE_ABS:"derivation")) AND (TITLE_ABS:"score")',
    "U6": '(TITLE_ABS:"score comparability" OR TITLE_ABS:"measurement equivalence" OR TITLE_ABS:"scores are not comparable" OR TITLE_ABS:"comparability of severity")',
    "U7": '(TITLE_ABS:"threshold" AND TITLE_ABS:"SOFA" AND (TITLE_ABS:"sensitivity" OR TITLE_ABS:"variation" OR TITLE_ABS:"impact"))',
    "U8": '(TITLE_ABS:"missing as zero" OR TITLE_ABS:"missing equals zero" OR TITLE_ABS:"zero imputation" OR TITLE_ABS:"assumed normal") AND (TITLE_ABS:"score" OR TITLE_ABS:"organ")',
    # ---------- D2 新风险 ----------
    "V1": '(TITLE_ABS:"Richmond Agitation" OR TITLE_ABS:"RASS") AND (TITLE_ABS:"documentation" OR TITLE_ABS:"documented" OR TITLE_ABS:"recording" OR TITLE_ABS:"recorded") AND (TITLE_ABS:"variation" OR TITLE_ABS:"rate" OR TITLE_ABS:"frequency" OR TITLE_ABS:"discrepancy")',
    "V2": '(TITLE_ABS:sedation AND TITLE_ABS:assessment AND (TITLE_ABS:"not documented" OR TITLE_ABS:"non-documentation" OR TITLE_ABS:"under-documentation" OR TITLE_ABS:"missed")) AND (TITLE_ABS:"intensive care" OR TITLE_ABS:ICU)',
    "V3": '(TITLE_ABS:"delirium" AND (TITLE_ABS:"assessment" OR TITLE_ABS:"screening") AND (TITLE_ABS:"rate" OR TITLE_ABS:"compliance" OR TITLE_ABS:"frequency")) AND (TITLE_ABS:"intensive care" OR TITLE_ABS:ICU) AND (TITLE_ABS:"electronic" OR TITLE_ABS:"record" OR TITLE_ABS:"audit")',
    "V4": '(TITLE_ABS:"CAM-ICU" OR TITLE_ABS:"Confusion Assessment Method") AND (TITLE_ABS:"documented" OR TITLE_ABS:"missing" OR TITLE_ABS:"completed") AND (TITLE_ABS:"cohort" OR TITLE_ABS:"record")',
    # ---------- D7 ----------
    "W1": '(TITLE_ABS:"continuous renal replacement" OR TITLE_ABS:CRRT OR TITLE_ABS:"renal replacement therapy") AND (TITLE_ABS:"prescribed" OR TITLE_ABS:"prescription" OR TITLE_ABS:"target") AND (TITLE_ABS:"delivered" OR TITLE_ABS:"delivery" OR TITLE_ABS:"actual") AND (TITLE_ABS:"dose" OR TITLE_ABS:"intensity")',
    "W2": '(TITLE_ABS:CRRT OR TITLE_ABS:"continuous renal replacement") AND (TITLE_ABS:effluent OR TITLE_ABS:"dialysate flow" OR TITLE_ABS:"blood flow") AND (TITLE_ABS:"practice" OR TITLE_ABS:"variation" OR TITLE_ABS:"observational")',
    "W3": '(TITLE_ABS:CRRT OR TITLE_ABS:"continuous renal replacement") AND (TITLE_ABS:"downtime" OR TITLE_ABS:"interruption" OR TITLE_ABS:"circuit life" OR TITLE_ABS:"filter life")',
    # ---------- 两条红线 ----------
    "X1": '(TITLE_ABS:"SOFA" AND (TITLE_ABS:"cohort" AND (TITLE_ABS:"selection" OR TITLE_ABS:"inclusion" OR TITLE_ABS:"eligibility")) AND (TITLE_ABS:"missing" OR TITLE_ABS:"completeness" OR TITLE_ABS:"incomplete"))',
    "X2": '(TITLE_ABS:"APACHE II" OR TITLE_ABS:"APACHE 2") AND (TITLE_ABS:"age points" OR TITLE_ABS:"age" ) AND (TITLE_ABS:"missing" OR TITLE_ABS:"incomplete" OR TITLE_ABS:"minimum score")',
    "X3": '(TITLE_ABS:"scoring system" OR TITLE_ABS:"severity score") AND (TITLE_ABS:"missing data" OR TITLE_ABS:"missing values") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care") AND (TITLE_ABS:"imputation" OR TITLE_ABS:"how to handle" OR TITLE_ABS:"approach")',
    "X4": '(TITLE_ABS:"Sepsis-3" OR TITLE_ABS:"sepsis definition") AND (TITLE_ABS:"variation" OR TITLE_ABS:"heterogeneity" OR TITLE_ABS:"implementation") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"EHR" OR TITLE_ABS:database)',
    # ---------- D3 降级（仅作 D5 失效实例） ----------
    "Y1": '(TITLE_ABS:"fluid balance" OR TITLE_ABS:"fluid accumulation") AND (TITLE_ABS:"day 1" OR TITLE_ABS:"first day" OR TITLE_ABS:"first 24" OR TITLE_ABS:"admission") AND (TITLE_ABS:"acute kidney injury" OR TITLE_ABS:AKI)',
    "Y2": '(TITLE_ABS:"fluid balance" AND (TITLE_ABS:"hourly" OR TITLE_ABS:"time-varying" OR TITLE_ABS:"trajectory") AND (TITLE_ABS:"cumulative" OR TITLE_ABS:"accumulated"))',
    # ---------- D5 补强（最低报告集是否已被抢发） ----------
    "Z1": '(TITLE_ABS:"minimum reporting" OR TITLE_ABS:"minimum reporting set" OR TITLE_ABS:"reporting standard" OR TITLE_ABS:"reporting guideline") AND (TITLE_ABS:"algorithm" OR TITLE_ABS:"derived" OR TITLE_ABS:"phenotype") AND (TITLE_ABS:"electronic health record" OR TITLE_ABS:"routinely collected")',
    "Z2": '(TITLE_ABS:"computable phenotype" OR TITLE_ABS:"electronic phenotype" OR TITLE_ABS:"EHR phenotype") AND (TITLE_ABS:"reproducibility" OR TITLE_ABS:"portability" OR TITLE_ABS:"validation" OR TITLE_ABS:"reporting")',
    "Z3": '(TITLE_ABS:"code repository" OR TITLE_ABS:"version control" OR TITLE_ABS:"algorithm version" OR TITLE_ABS:"provenance") AND (TITLE_ABS:"clinical research" OR TITLE_ABS:"electronic health record" OR TITLE_ABS:"cohort")',
    "Z4": '(TITLE_ABS:"common data model" OR TITLE_ABS:"OMOP" OR TITLE_ABS:"i2b2" OR TITLE_ABS:"FHIR") AND (TITLE_ABS:"intensive care" OR TITLE_ABS:"critical care" OR TITLE_ABS:"ICU")',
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
    fails = []
    for k, q in QUERIES.items():
        if k in store and store[k].get("hits"):
            continue
        ok = False
        for attempt in range(3):
            try:
                store[k] = {"engine": "europepmc", "query": q, "hits": epmc(q)}
                ok = True
                break
            except Exception as e:
                print(f"  retry {k} #{attempt}: {e}", flush=True)
                time.sleep(8)
        if not ok:
            fails.append(k)
        print(f"{k} {'OK' if ok else 'FAIL'}: {len(store.get(k, {}).get('hits', []))} hits", flush=True)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(2)
    print("FAILS:", fails, flush=True)


if __name__ == "__main__":
    main()
