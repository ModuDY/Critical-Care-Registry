"""Chinese-language / Chinese-journal coverage check via PubMed E-utilities.

Many Chinese critical-care journals are indexed in MEDLINE with romanised titles:
  Zhonghua Wei Zhong Bing Ji Jiu Yi Xue      = 中华危重病急救医学
  Zhonghua Jie He He Hu Xi Za Zhi            = 中华结核和呼吸杂志
  Zhonghua Yi Xue Za Zhi                     = 中华医学杂志
  Zhonghua Shao Shang Za Zhi                 = 中华烧伤杂志
  Zhonghua Nei Ke Za Zhi                     = 中华内科杂志
  Zhonghua Hu Li Za Zhi                      = 中华护理杂志 (partially indexed)
  Chinese Critical Care Medicine (same as first)
  Journal of Critical Care Medicine (China)
"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit-review/1.0 (mailto:research@example.org)"}
BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"

CN_JOURNALS = [
    '"Zhonghua Wei Zhong Bing Ji Jiu Yi Xue"[jour]',
    '"Zhonghua Jie He He Hu Xi Za Zhi"[jour]',
    '"Zhonghua Yi Xue Za Zhi"[jour]',
    '"Zhonghua Nei Ke Za Zhi"[jour]',
    '"Zhonghua Shao Shang Za Zhi"[jour]',
    '"Zhonghua Hu Li Za Zhi"[jour]',
]

TOPICS = {
    "CN_D1": "SOFA sepsis cohort definition",
    "CN_D2": "sedation delirium assessment RASS CAM-ICU",
    "CN_D3": "fluid balance acute kidney injury",
    "CN_D4": "KDIGO acute kidney injury creatinine urine output",
    "CN_D5": "critical care database data quality",
    "CN_D6": "mechanical ventilation duration",
    "CN_D7": "continuous renal replacement therapy dose",
    "CN_D8": "catheter device utilization",
}


def esearch(term, n=12):
    u = BASE + "esearch.fcgi?" + urllib.parse.urlencode(
        {"db": "pubmed", "term": term, "retmax": n, "retmode": "json", "sort": "relevance"})
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=40) as r:
        return json.load(r)["esearchresult"].get("idlist", [])


def esummary(ids):
    if not ids:
        return []
    u = BASE + "esummary.fcgi?" + urllib.parse.urlencode(
        {"db": "pubmed", "id": ",".join(ids), "retmode": "json"})
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=40) as r:
        s = json.load(r)["result"]
    out = []
    for pid in ids:
        it = s.get(pid, {})
        if not it.get("title"):
            continue
        out.append({
            "pmid": pid,
            "title": it.get("title"),
            "year": (it.get("pubdate") or "")[:4],
            "journal": it.get("source"),
            "doi": next((x["value"] for x in it.get("articleids", []) if x["idtype"] == "doi"), ""),
        })
    return out


def main():
    store = {}
    for key, topic in TOPICS.items():
        term = f"({topic}) AND (" + " OR ".join(CN_JOURNALS) + ")"
        try:
            hits = esummary(esearch(term))
            store[key] = {"term": term, "hits": hits}
            print(f"[ok] {key}: {len(hits)}")
            for h in hits:
                print("   -", h["year"], h["journal"], "|", (h["title"] or "")[:120], "|", h["pmid"], h["doi"])
        except Exception as e:
            store[key] = {"term": term, "error": str(e), "hits": []}
            print(f"[err] {key}: {e}")
        time.sleep(1)
    json.dump(store, open("docs/_lit_cn_raw.json", "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
