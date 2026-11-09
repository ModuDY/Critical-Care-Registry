"""Round-4 中文专项：D1b（SOFA 完整度/分布台阶）与 D10（队列时间窗/中心间差异）在中文核心期刊的位置。"""
import json, time, urllib.parse, urllib.request

BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"
UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}

JOURNALS = [
    "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue",
    "Zhonghua Yi Xue Za Zhi",
    "Zhonghua Nei Ke Za Zhi",
    "Zhonghua Jie He He Hu Xi Za Zhi",
]

QUERIES = {
    "CN_D1b_1": f'(SOFA[tiab]) AND ("Zhonghua Wei Zhong Bing Ji Jiu Yi Xue"[jour])',
    "CN_D1b_2": f'(("SOFA"[tiab] OR "sequential organ failure"[tiab]) AND ("missing"[tiab] OR "incomplete"[tiab] OR "completeness"[tiab])) AND ({" OR ".join(f'"{j}"[jour]' for j in JOURNALS)})',
    "CN_D10_1": f'(("intensive care"[tiab] OR "ICU"[tiab] OR "critical care"[tiab]) AND ("multicenter"[tiab] OR "multicentre"[tiab] OR "multiple centers"[tiab]) AND ("data quality"[tiab] OR "database"[tiab] OR "variation"[tiab])) AND ("Zhonghua Wei Zhong Bing Ji Jiu Yi Xue"[jour])',
    "CN_D10_2": f'(("acute kidney injury"[tiab] OR "AKI"[tiab]) AND ("incidence"[tiab]) AND ("multicenter"[tiab] OR "multicentre"[tiab])) AND ({" OR ".join(f'"{j}"[jour]' for j in JOURNALS)})',
    "CN_D2_1": f'((RASS[tiab] OR "Richmond"[tiab] OR "sedation"[tiab]) AND ("assessment"[tiab] OR "documentation"[tiab])) AND ({" OR ".join(f'"{j}"[jour]' for j in JOURNALS)})',
    "CN_D7_1": f'((CRRT[tiab] OR "continuous renal replacement"[tiab]) AND ("dose"[tiab] OR "prescription"[tiab] OR "intensity"[tiab])) AND ("Zhonghua Wei Zhong Bing Ji Jiu Yi Xue"[jour])',
}


def get(url, tries=4):
    for t in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=50) as r:
                return r.read()
        except Exception as e:
            print(f"    retry #{t}: {e}", flush=True)
            time.sleep(4)
    raise RuntimeError("failed " + url)


def esearch(term, n=20):
    url = BASE + "esearch.fcgi?" + urllib.parse.urlencode({
        "db": "pubmed", "term": term, "retmax": n, "retmode": "json", "sort": "relevance"})
    return json.loads(get(url))["esearchresult"].get("idlist", [])


def esummary(pmids):
    if not pmids:
        return []
    url = BASE + "esummary.fcgi?" + urllib.parse.urlencode({"db": "pubmed", "id": ",".join(pmids), "retmode": "json"})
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
                    "journal": r.get("fulljournalname") or r.get("source"), "doi": doi,
                    "authors": [a["name"] for a in r.get("authors", [])][:4],
                    "volume": r.get("volume"), "issue": r.get("issue"), "pages": r.get("pages")})
    return out


def main():
    p = "docs/_lit_cn_raw.json"
    store = json.load(open(p, encoding="utf-8"))
    for k, q in QUERIES.items():
        try:
            hits = esummary(esearch(q))
            store[k] = {"engine": "pubmed", "query": q, "hits": hits}
            print(f"{k} OK: {len(hits)}", flush=True)
            for h in hits[:8]:
                print(f"   [{h['pmid']}] {h['year']} {h['journal']}: {h['title'][:90]}", flush=True)
        except Exception as e:
            print(f"{k} FAIL: {e}", flush=True)
        json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(1.2)


if __name__ == "__main__":
    main()
