"""Round-2 Chinese-journal searches (sharper topic terms)."""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}
BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"

CN = ('("Zhonghua Wei Zhong Bing Ji Jiu Yi Xue"[jour] OR "Zhonghua Yi Xue Za Zhi"[jour] '
      'OR "Zhonghua Nei Ke Za Zhi"[jour] OR "Zhonghua Jie He He Hu Xi Za Zhi"[jour] '
      'OR "Zhonghua Hu Li Za Zhi"[jour] OR "Zhonghua Shao Shang Za Zhi"[jour] '
      'OR "Zhongguo Wei Zhong Bing Ji Jiu Yi Xue"[jour])')

T = {
    "C1": "SOFA AND (score OR score) AND (electronic OR automatic OR calculation)",
    "C2": "acute kidney injury AND (creatinine OR urine output) AND (incidence OR staging OR KDIGO)",
    "C3": "fluid balance AND (acute kidney injury OR prognosis OR outcome)",
    "C4": "continuous renal replacement therapy AND (dose OR prescription OR intensity OR effluent)",
    "C5": "mechanical ventilation AND (duration OR ventilator-free days)",
    "C6": "catheter AND (utilization OR device days OR indwelling time)",
    "C7": "delirium AND (assessment OR CAM-ICU OR screening) AND (sedation OR RASS)",
    "C8": "critical care database AND (data quality OR data mining OR database construction)",
    "C9": "sepsis AND (definition OR criteria) AND (suspected infection OR incidence)",
}


def es(term, n=12):
    u = BASE + "esearch.fcgi?" + urllib.parse.urlencode(
        {"db": "pubmed", "term": term, "retmax": n, "retmode": "json", "sort": "relevance"})
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=45) as r:
        return json.load(r)["esearchresult"].get("idlist", [])


def su(ids):
    if not ids:
        return []
    u = BASE + "esummary.fcgi?" + urllib.parse.urlencode({"db": "pubmed", "id": ",".join(ids), "retmode": "json"})
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=45) as r:
        s = json.load(r)["result"]
    out = []
    for pid in ids:
        it = s.get(pid, {})
        if not it.get("title"):
            continue
        out.append({"pmid": pid, "title": it.get("title"), "year": (it.get("pubdate") or "")[:4],
                    "journal": it.get("source"), "vol": it.get("volume"), "issue": it.get("issue"),
                    "pages": it.get("pages"), "authors": ", ".join(a["name"] for a in it.get("authors", [])[:2]),
                    "doi": next((x["value"] for x in it.get("articleids", []) if x["idtype"] == "doi"), "")})
    return out


def main():
    p = "docs/_lit_cn_raw.json"
    store = json.load(open(p, encoding="utf-8")) if False else {}
    try:
        store = json.load(open(p, encoding="utf-8"))
    except Exception:
        pass
    for k, t in T.items():
        term = f"({t}) AND {CN}"
        try:
            store[k] = {"term": term, "hits": su(es(term))}
            print(f"[ok] {k}: {len(store[k]['hits'])}")
            for h in store[k]["hits"]:
                print(f"   - {h['year']} {h['journal']} {h['vol']}({h['issue']}):{h['pages']} PMID {h['pmid']} | {h['title'][:130]}")
        except Exception as e:
            print(f"[err] {k}: {e}")
            store[k] = {"term": term, "hits": [], "error": str(e)}
        time.sleep(0.9)
    json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
