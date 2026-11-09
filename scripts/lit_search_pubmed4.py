"""Round-4 PubMed: D10 新框架 / D1b / D2 RASS 跨度 / 两条红线。全部 [tiab] 限定。"""
import json, time, urllib.parse, urllib.request, xml.etree.ElementTree as ET

BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"

QUERIES = {
    # D10 新框架
    "PT1": '("cohort"[tiab] OR "observation period"[tiab] OR "study period"[tiab] OR "window"[tiab]) AND ("between-center"[tiab] OR "between-centre"[tiab] OR "between hospitals"[tiab] OR "center variation"[tiab] OR "centre variation"[tiab]) AND ("intensive care"[tiab] OR "critical care"[tiab] OR "ICU"[tiab])',
    "PT2": '("immortal time"[tiab]) AND ("intensive care"[tiab] OR "critical care"[tiab])',
    "PT3": '("retrospective"[tiab]) AND ("data availability"[tiab] OR "data extraction"[tiab] OR "start date"[tiab]) AND ("multicenter"[tiab] OR "multicentre"[tiab]) AND ("intensive care"[tiab] OR "critical care"[tiab] OR "ICU"[tiab])',
    "PT4": '("RECORD statement"[tiab] OR "routinely collected"[tiab]) AND ("reporting"[tiab]) AND ("data selection"[tiab] OR "data linkage"[tiab] OR "study period"[tiab])',
    "PT5": '("electronic health record"[tiab] OR "electronic medical record"[tiab]) AND ("incidence"[tiab]) AND ("observation window"[tiab] OR "study period"[tiab] OR "temporal window"[tiab]) AND ("variation"[tiab] OR "bias"[tiab])',
    "PT6": '("MIMIC"[tiab] OR "eICU"[tiab]) AND ("multicenter"[tiab] OR "multicentre"[tiab] OR "across hospitals"[tiab]) AND ("case mix"[tiab] OR "case-mix"[tiab] OR "variation"[tiab])',
    # D1b
    "PU1": '("SOFA"[tiab]) AND ("missing"[tiab] OR "incomplete"[tiab] OR "partial"[tiab]) AND ("component"[tiab] OR "variable"[tiab]) AND ("score"[tiab])',
    "PU2": '("SOFA"[tiab]) AND ("missing data"[tiab] OR "missing values"[tiab] OR "imputation"[tiab])',
    "PU3": '("APACHE"[tiab]) AND ("missing"[tiab] OR "incomplete"[tiab]) AND ("score"[tiab])',
    "PU4": '("severity of illness"[tiab] OR "severity score"[tiab]) AND ("electronic health record"[tiab] OR "EHR"[tiab]) AND ("reproducibility"[tiab] OR "comparability"[tiab] OR "variation"[tiab])',
    # D2 新风险
    "PV1": '("Richmond Agitation"[tiab] OR "RASS"[tiab]) AND ("documentation"[tiab] OR "documented"[tiab] OR "recording"[tiab] OR "recorded"[tiab]) AND ("rate"[tiab] OR "frequency"[tiab] OR "variation"[tiab])',
    "PV2": '("sedation"[tiab]) AND ("assessment"[tiab]) AND ("not documented"[tiab] OR "non-documentation"[tiab] OR "missing"[tiab]) AND ("intensive care"[tiab] OR "ICU"[tiab])',
    # D7
    "PW1": '("continuous renal replacement"[tiab] OR "CRRT"[tiab]) AND ("prescribed"[tiab] OR "prescription"[tiab]) AND ("delivered"[tiab] OR "delivery"[tiab]) AND ("dose"[tiab])',
    "PW2": '("CRRT"[tiab] OR "continuous renal replacement"[tiab]) AND ("effluent"[tiab]) AND ("practice variation"[tiab] OR "prescription practice"[tiab] OR "observational"[tiab])',
    # 两条红线
    "PX1": '("SOFA"[tiab]) AND ("all six"[tiab] OR "complete"[tiab] OR "completeness"[tiab]) AND ("cohort"[tiab]) AND ("inclusion"[tiab] OR "eligibility"[tiab] OR "selection"[tiab])',
    "PX2": '("APACHE II"[tiab] OR "APACHE 2"[tiab]) AND ("age"[tiab]) AND ("missing"[tiab] OR "points"[tiab])',
    "PX3": '("organ dysfunction score"[tiab] OR "organ failure score"[tiab]) AND ("handling"[tiab] OR "management"[tiab] OR "approach"[tiab]) AND ("missing"[tiab])',
    # D3 降级
    "PY1": '("fluid balance"[tiab]) AND ("first day"[tiab] OR "day 1"[tiab] OR "admission day"[tiab]) AND ("acute kidney injury"[tiab] OR "AKI"[tiab])',
    "PY2": '("fluid balance"[tiab]) AND ("hourly"[tiab] OR "hour-by-hour"[tiab]) AND ("cumulative"[tiab]) AND ("intensive care"[tiab] OR "ICU"[tiab])',
}

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}


def get(url, tries=4):
    for t in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=50) as r:
                return r.read()
        except Exception as e:
            print(f"    retry #{t}: {e}", flush=True)
            time.sleep(4)
    raise RuntimeError("failed " + url)


def esearch(term, n=25):
    url = BASE + "esearch.fcgi?" + urllib.parse.urlencode({
        "db": "pubmed", "term": term, "retmax": n, "retmode": "json", "sort": "relevance"})
    d = json.loads(get(url))
    return d["esearchresult"].get("idlist", [])


def esummary(pmids):
    if not pmids:
        return []
    url = BASE + "esummary.fcgi?" + urllib.parse.urlencode({
        "db": "pubmed", "id": ",".join(pmids), "retmode": "json"})
    d = json.loads(get(url))
    out = []
    for pid in pmids:
        r = d["result"].get(pid) or {}
        if not r:
            continue
        doi = ""
        for aid in r.get("articleids", []):
            if aid.get("idtype") == "doi":
                doi = aid.get("value", "")
        out.append({"pmid": pid, "title": r.get("title"), "year": (r.get("pubdate") or "")[:4],
                    "journal": r.get("fulljournalname") or r.get("source"),
                    "doi": doi, "authors": [a["name"] for a in r.get("authors", [])][:6],
                    "volume": r.get("volume"), "issue": r.get("issue"), "pages": r.get("pages")})
    return out


def main():
    p = "docs/_lit_pubmed_raw.json"
    store = json.load(open(p, encoding="utf-8"))
    fails = []
    for k, q in QUERIES.items():
        if k in store and store[k].get("hits"):
            continue
        try:
            ids = esearch(q)
            hits = esummary(ids)
            store[k] = {"engine": "pubmed", "query": q, "hits": hits}
            print(f"{k} OK: {len(hits)} hits", flush=True)
        except Exception as e:
            print(f"{k} FAIL: {e}", flush=True)
            fails.append(k)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(1.2)
    print("FAILS:", fails, flush=True)


if __name__ == "__main__":
    main()
