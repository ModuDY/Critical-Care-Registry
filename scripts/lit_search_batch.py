"""Batch literature search for novelty verification (OpenAlex + PubMed).

Writes results to docs/_lit_search_raw.json for manual review.
Usage: python scripts/lit_search_batch.py [group]
"""
import json, sys, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit-review/1.0 (mailto:research@example.org)"}

QUERIES = {
    # ---------- D1 SOFA missing structure / thresholds ----------
    "D1a": ("openalex", "SOFA score missing components imputation sepsis cohort"),
    "D1b": ("openalex", "SOFA score calculation data quality electronic health record sepsis definition"),
    "D1c": ("openalex", "suspected infection sepsis cohort definition sensitivity electronic health record"),
    "D1d": ("openalex", "SOFA score threshold sepsis-3 operationalization variation cohort size"),
    # ---------- D2 sedation/pain/delirium triple assessment ----------
    "D2a": ("openalex", "RASS CAM-ICU CPOT assessment compliance documentation intensive care"),
    "D2b": ("openalex", "delirium assessment missing sedation assessment frequency ICU practice"),
    "D2c": ("openalex", "pain agitation sedation assessment triad ICU nursing documentation"),
    # ---------- D3 fluid balance trajectory ----------
    "D3a": ("openalex", "cumulative fluid balance 72 hours acute kidney injury critically ill"),
    "D3b": ("openalex", "fluid balance trajectory ICU acute kidney injury dose response"),
    "D3c": ("openalex", "fluid accumulation ICU database MIMIC acute kidney injury"),
    # ---------- D4 creatinine-only KDIGO ----------
    "D4a": ("openalex", "KDIGO creatinine criteria without urine output acute kidney injury incidence ICU"),
    "D4b": ("openalex", "urine output criteria unavailable creatinine only AKI staging misclassification"),
    "D4c": ("openalex", "baseline creatinine definition acute kidney injury ICU sensitivity"),
    # ---------- D5 platform reproducibility / derived variable credibility ----------
    "D5a": ("openalex", "reproducibility derived variables critical care database MIMIC"),
    "D5b": ("openalex", "computable phenotype reporting specification reproducibility electronic health records"),
    "D5c": ("openalex", "data quality assessment intensive care database derived indicators validity"),
    "D5d": ("openalex", "multi-vendor database portability clinical research platform migration reproducibility"),
    "D5e": ("openalex", "silent failure pipeline clinical data warehouse quality assurance audit"),
    # ---------- D6 ventilation episode definition ----------
    "D6a": ("openalex", "mechanical ventilation duration definition electronic health record measurement"),
    "D6b": ("openalex", "ventilation episode identification invasive mechanical ventilation database algorithm"),
    "D6c": ("openalex", "duration of mechanical ventilation definition heterogeneity meta-analysis"),
    # ---------- D7 CRRT prescription intensity ----------
    "D7a": ("openalex", "continuous renal replacement therapy prescription dose practice effluent flow"),
    "D7b": ("openalex", "CRRT downtime circuit life filter lifespan continuity practice"),
    "D7c": ("openalex", "CRRT delivered dose versus prescribed dose intensive care"),
    # ---------- D8 device utilization ----------
    "D8a": ("openalex", "device utilization ratio catheter days per 100 patient days intensive care"),
    "D8b": ("openalex", "central venous catheter urinary catheter dwell time ICU descriptive"),
    # ---------- D9 suspected infection alternative definition ----------
    "D9a": ("openalex", "suspected infection definition body temperature white cell sepsis electronic health record"),
}


def openalex(q, n=8):
    url = "https://api.openalex.org/works?" + urllib.parse.urlencode({
        "search": q,
        "per_page": n,
        "select": "id,doi,title,publication_year,cited_by_count,primary_location,abstract_inverted_index,type",
    })
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=40) as r:
        d = json.load(r)
    out = []
    for w in d.get("results", []):
        src = (w.get("primary_location") or {}).get("source") or {}
        out.append({
            "title": w.get("title"),
            "year": w.get("publication_year"),
            "doi": (w.get("doi") or "").replace("https://doi.org/", ""),
            "cites": w.get("cited_by_count"),
            "venue": src.get("display_name"),
            "type": w.get("type"),
            "abstract": _rebuild(w.get("abstract_inverted_index")),
        })
    return out


def _rebuild(inv, maxlen=520):
    if not inv:
        return ""
    pos = {}
    for word, idxs in inv.items():
        for i in idxs:
            pos[i] = word
    txt = " ".join(pos[i] for i in sorted(pos))
    return txt[:maxlen]


def pubmed(q, n=8):
    base = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"
    u1 = base + "esearch.fcgi?" + urllib.parse.urlencode({
        "db": "pubmed", "term": q, "retmax": n, "retmode": "json", "sort": "relevance"})
    with urllib.request.urlopen(urllib.request.Request(u1, headers=UA), timeout=40) as r:
        ids = json.load(r)["esearchresult"].get("idlist", [])
    if not ids:
        return []
    u2 = base + "esummary.fcgi?" + urllib.parse.urlencode({
        "db": "pubmed", "id": ",".join(ids), "retmode": "json"})
    with urllib.request.urlopen(urllib.request.Request(u2, headers=UA), timeout=40) as r:
        s = json.load(r)["result"]
    out = []
    for pid in ids:
        it = s.get(pid, {})
        if not it:
            continue
        out.append({
            "pmid": pid,
            "title": it.get("title"),
            "year": (it.get("pubdate") or "")[:4],
            "journal": it.get("fulljournalname"),
            "doi": next((x["value"] for x in it.get("articleids", []) if x["idtype"] == "doi"), ""),
        })
    return out


def main():
    groups = sys.argv[1:] or list(QUERIES)
    store = {}
    try:
        store = json.load(open("docs/_lit_search_raw.json", encoding="utf-8"))
    except Exception:
        pass
    for k in groups:
        eng, q = QUERIES[k]
        if k in store:
            continue
        try:
            store[k] = {"engine": eng, "query": q, "hits": openalex(q) if eng == "openalex" else pubmed(q)}
            print(f"[ok] {k}: {len(store[k]['hits'])} hits")
        except Exception as e:
            store[k] = {"engine": eng, "query": q, "error": str(e), "hits": []}
            print(f"[err] {k}: {e}")
        time.sleep(1.2)
    json.dump(store, open("docs/_lit_search_raw.json", "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
