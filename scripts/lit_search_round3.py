"""Round-3: sharpened searches for D5/D6/D8 and non-clinical selling points."""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}

QUERIES = {
    # D6 core: how ventilation episodes/duration are derived from EHR
    "S1": "ventilator free days definition variation critical care trials outcome reporting",
    "S2": "derived ventilator parameters from electronic health record validity tidal volume PEEP extraction",
    "S3": "reproducibility of mechanical ventilation duration derived from charted ventilator settings",
    # D5: strongest competitors — dataset critique, derived-variable error
    "S4": "critical care dataset derived variable errors validation discrepancies recomputation",
    "S5": "reuse of routinely collected ICU data pitfalls derived variable definition ambiguity",
    "S6": "benchmarking data quality of sepsis cohorts open access ICU databases",
    # D8
    "S7": "catheter days per 1000 patient days China intensive care unit surveillance device utilization",
    "S8": "urinary catheter indwelling duration inappropriate use ICU point prevalence",
    # D2
    "S9": "CAM-ICU documented rate missed assessment ICU cohort electronic record prevalence of assessment",
    "S10": "sedation assessment every shift adherence to protocol mechanically ventilated documentation rate",
    # Chinese domestic DB / 信创
    "S11": "domestic database management system hospital information system migration clinical research China",
    "S12": "Dameng database hospital application",
    # D4 gap quantification
    "S13": "quantify underrecognition oliguric acute kidney injury when urine output not measured",
    # D1 中文同类
    "S14": "SOFA score electronic medical record automatic calculation consistency China intensive care",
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
    for k, q in QUERIES.items():
        if k in store and store[k].get("hits"):
            continue
        for attempt in range(3):
            try:
                store[k] = {"engine": "openalex", "query": q, "hits": oa(q)}
                print(f"[ok] {k}: {len(store[k]['hits'])}")
                break
            except Exception as e:
                print(f"[try{attempt}] {k}: {e}")
                time.sleep(2)
        else:
            store[k] = {"engine": "openalex", "query": q, "hits": [], "error": "failed"}
        time.sleep(0.9)
    json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
