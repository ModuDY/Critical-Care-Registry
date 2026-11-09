"""Round-2 targeted searches (refined vocabulary)."""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit-review/1.0 (mailto:research@example.org)"}

QUERIES = {
    # D5: portability / common data model / cross-site phenotype
    "R1": "common data model portability phenotype algorithm across sites validation",
    "R2": "OMOP common data model mapping electronic health record transformation reproducibility",
    "R3": "reporting guideline routinely collected health data RECORD STROBE extension",
    "R4": "data quality framework critical care registry completeness validation dimensions",
    "R5": "implementation science clinical decision rule transportability performance degradation",
    # D1: definition/measurement sensitivity driving cohort size
    "R6": "impact of definition choice on sepsis incidence estimates administrative claims versus clinical",
    "R7": "measurement of organ dysfunction depends on data availability missing data SOFA",
    # D6: ventilation duration definition
    "R8": "heterogeneity in definition of ventilator-free days duration of mechanical ventilation systematic review",
    "R9": "identifying invasive mechanical ventilation episodes from electronic health records algorithm validation",
    # D7: CRRT
    "R10": "CRRT prescribed versus delivered dose effluent volume practice variation multicenter",
    "R11": "continuous renal replacement therapy interruptions circuit downtime associated factors",
    # D8: device utilization
    "R12": "indwelling device days device utilization ratio benchmarking ICU international",
    # D2: assessment documentation compliance at scale / EHR
    "R13": "documentation compliance delirium screening rate sedation scale use electronic health record audit",
    "R14": "frequency of sedation and delirium assessments mechanically ventilated patients observational",
    # D4/D3: creatinine-only KDIGO quantification of missed cases
    "R15": "proportion of acute kidney injury missed when urine output criteria not applied critically ill",
    # D9
    "R16": "suspected infection definition antibiotics culture timing sepsis surveillance variation cohort",
}


def openalex(q, n=8):
    url = "https://api.openalex.org/works?" + urllib.parse.urlencode({
        "search": q, "per_page": n,
        "select": "id,doi,title,publication_year,cited_by_count,primary_location,abstract_inverted_index",
    })
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=40) as r:
        d = json.load(r)
    out = []
    for w in d.get("results", []):
        src = (w.get("primary_location") or {}).get("source") or {}
        out.append({"title": w.get("title"), "year": w.get("publication_year"),
                    "doi": (w.get("doi") or "").replace("https://doi.org/", ""),
                    "cites": w.get("cited_by_count"), "venue": src.get("display_name"),
                    "abstract": _r(w.get("abstract_inverted_index"))})
    return out


def _r(inv, maxlen=340):
    if not inv:
        return ""
    pos = {}
    for word, idxs in inv.items():
        for i in idxs:
            pos[i] = word
    return " ".join(pos[i] for i in sorted(pos))[:maxlen]


def main():
    p = "docs/_lit_search_raw.json"
    store = json.load(open(p, encoding="utf-8"))
    for k, q in QUERIES.items():
        if k in store and store[k].get("hits"):
            continue
        for attempt in range(3):
            try:
                store[k] = {"engine": "openalex", "query": q, "hits": openalex(q)}
                print(f"[ok] {k}: {len(store[k]['hits'])}  {q}")
                break
            except Exception as e:
                print(f"[try{attempt}] {k}: {e}")
                time.sleep(3)
        else:
            store[k] = {"engine": "openalex", "query": q, "hits": [], "error": "failed"}
        time.sleep(1.1)
    json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
