"""PubMed targeted searches to obtain PMID-verifiable records for key claims."""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"

TERMS = {
    # D1
    "P1": "SOFA[tiab] AND (missing[tiab] OR incomplete[tiab] OR imputation[tiab]) AND (sepsis[tiab] OR septic[tiab])",
    "P2": '(SOFA[tiab]) AND ("data quality"[tiab] OR "electronic health record"[tiab]) AND (calculation[tiab] OR comput*[tiab])',
    "P3": '"suspected infection"[tiab] AND (definition*[tiab]) AND (variation[tiab] OR impact[tiab] OR surveillance[tiab])',
    # D2
    "P4": '(RASS[tiab] OR "Richmond Agitation") AND (CAM-ICU[tiab] OR "Confusion Assessment Method") AND (documentation[tiab] OR compliance[tiab] OR "assessment rate"[tiab])',
    "P5": '("pain"[tiab] AND " sedation"[tiab] AND delirium[tiab]) AND ("assessment"[tiab]) AND ("mechanical ventilation"[tiab]) AND (frequency[tiab] OR adherence[tiab] OR compliance[tiab])',
    # D3
    "P6": '"fluid balance"[tiab] AND (trajectory[tiab] OR trajectories[tiab]) AND ("acute kidney injury"[tiab])',
    "P7": '"cumulative fluid balance"[tiab] AND ("acute kidney injury"[tiab] OR mortality[tiab])',
    # D4
    "P8": '("urine output"[tiab]) AND ("creatinine"[tiab]) AND (KDIGO[tiab]) AND (incidence[tiab] OR misclassif*[tiab] OR "without urine")',
    "P9": '"baseline creatinine"[tiab] AND ("acute kidney injury"[tiab]) AND (definition*[tiab] OR estimation[tiab])',
    # D5
    "P10": '(reproducib*[tiab]) AND ("critical care"[tiab] OR "intensive care"[tiab]) AND (database[tiab] OR "code repository"[tiab])',
    "P11": '("computable phenotype"[tiab]) AND (reporting[tiab] OR specification[tiab] OR reproducib*[tiab])',
    "P12": '("data quality"[tiab]) AND ("intensive care"[tiab]) AND (registry[tiab] OR database[tiab]) AND (completeness[tiab] OR validation[tiab])',
    # D6
    "P13": '("duration of mechanical ventilation"[tiab]) AND (definition[tiab] OR measurement[tiab]) AND (heterogeneity[tiab] OR comparab*[tiab])',
    "P14": '("invasive mechanical ventilation"[tiab]) AND ("electronic health record"[tiab] OR "MIMIC"[tiab]) AND (algorithm[tiab] OR identify[tiab] OR episode*[tiab])',
    # D7
    "P15": '(CRRT[tiab] OR "continuous renal replacement"[tiab]) AND (dose[tiab] OR "effluent"[tiab]) AND (prescribed[tiab] OR delivered[tiab] OR practice[tiab])',
    "P16": '(CRRT[tiab] OR "continuous renal replacement"[tiab]) AND (downtime[tiab] OR interruption*[tiab] OR "circuit life"[tiab] OR "filter life"[tiab])',
    # D8
    "P17": '("device utilization"[tiab] OR "device utilisation"[tiab] OR "device days"[tiab]) AND ("intensive care"[tiab] OR ICU[tiab])',
    "P18": '("catheter"[tiab]) AND ("dwell time"[tiab] OR "indwelling time"[tiab]) AND ("intensive care"[tiab]) AND (descriptive[tiab] OR epidemiology[tiab] OR incidence[tiab])',
    # D9
    "P19": '("suspected infection"[tiab] OR "suspicion of infection"[tiab]) AND (Sepsis-3[tiab] OR "sepsis surveillance"[tiab]) AND (definition[tiab] OR criteria[tiab])',
    # MIMIC-based fluid balance / AKI (recent)
    "P20": '("MIMIC"[tiab]) AND ("fluid balance"[tiab] OR "fluid overload"[tiab]) AND ("acute kidney injury"[tiab])',
}


def esearch(term, n=10):
    u = BASE + "esearch.fcgi?" + urllib.parse.urlencode(
        {"db": "pubmed", "term": term, "retmax": n, "retmode": "json", "sort": "relevance"})
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=45) as r:
        return json.load(r)["esearchresult"].get("idlist", [])


def esummary(ids):
    if not ids:
        return []
    u = BASE + "esummary.fcgi?" + urllib.parse.urlencode(
        {"db": "pubmed", "id": ",".join(ids), "retmode": "json"})
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=45) as r:
        s = json.load(r)["result"]
    out = []
    for pid in ids:
        it = s.get(pid, {})
        if not it.get("title"):
            continue
        out.append({"pmid": pid, "title": it.get("title"), "year": (it.get("pubdate") or "")[:4],
                    "journal": it.get("source"),
                    "authors": ", ".join(a["name"] for a in it.get("authors", [])[:3]),
                    "vol": it.get("volume"), "issue": it.get("issue"), "pages": it.get("pages"),
                    "doi": next((x["value"] for x in it.get("articleids", []) if x["idtype"] == "doi"), "")})
    return out


def main():
    p = "docs/_lit_pubmed_raw.json"
    try:
        store = json.load(open(p, encoding="utf-8"))
    except Exception:
        store = {}
    for k, t in TERMS.items():
        if k in store and store[k].get("hits"):
            continue
        try:
            store[k] = {"term": t, "hits": esummary(esearch(t))}
            print(f"[ok] {k}: {len(store[k]['hits'])}")
        except Exception as e:
            print(f"[err] {k}: {e}")
            store[k] = {"term": t, "hits": [], "error": str(e)}
        time.sleep(0.9)
    json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
