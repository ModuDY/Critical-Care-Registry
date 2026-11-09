"""取指定 PMID 的完整摘要 + 元数据（用于 v1.2 补充核验的关键条目）。"""
import json, sys, time, urllib.parse, urllib.request, re, xml.etree.ElementTree as ET

BASE = "https://eutils.ncbi.nlm.nih.gov/entrez/eutils/"
UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}

PMIDS = sys.argv[1].split(",")


def get(url, tries=4):
    for t in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=55) as r:
                return r.read()
        except Exception as e:
            print(f"  retry #{t}: {e}", flush=True)
            time.sleep(4)
    raise RuntimeError("failed")


def main():
    out = {}
    for pid in PMIDS:
        try:
            x = get(BASE + "efetch.fcgi?" + urllib.parse.urlencode({"db": "pubmed", "id": pid, "retmode": "xml"}))
            root = ET.fromstring(x)
            art = root.find(".//PubmedArticle")
            if art is None:
                print(f"{pid}: NOT FOUND", flush=True)
                continue
            ti = "".join(art.find(".//ArticleTitle").itertext())
            jr = art.findtext(".//Journal/Title") or ""
            yr = art.findtext(".//JournalIssue/PubDate/Year") or art.findtext(".//JournalIssue/PubDate/MedlineDate") or ""
            vol = art.findtext(".//JournalIssue/Volume") or ""
            iss = art.findtext(".//JournalIssue/Issue") or ""
            pg = art.findtext(".//Pagination/MedlinePgn") or ""
            doi = ""
            for aid in art.findall(".//ArticleId"):
                if aid.get("IdType") == "doi":
                    doi = aid.text or ""
            auths = []
            for a in art.findall(".//Author"):
                ln, fn = a.findtext("LastName"), a.findtext("ForeName")
                if ln:
                    auths.append(f"{ln} {fn or ''}".strip())
                elif a.findtext("CollectiveName"):
                    auths.append(a.findtext("CollectiveName"))
            abs_parts = []
            for ab in art.findall(".//Abstract/AbstractText"):
                lab = ab.get("Label")
                txt = "".join(ab.itertext())
                abs_parts.append(f"{lab}: {txt}" if lab else txt)
            out[pid] = {"pmid": pid, "title": ti, "journal": jr, "year": yr, "volume": vol,
                        "issue": iss, "pages": pg, "doi": doi, "authors": auths,
                        "abstract": " ".join(abs_parts)}
            print(f"\n=== {pid} [{yr}] {jr} {vol}({iss}):{pg}  DOI={doi}", flush=True)
            print("TITLE:", ti, flush=True)
            print("AUTH:", ", ".join(auths[:8]), flush=True)
            print("ABS:", out[pid]["abstract"][:1400], flush=True)
        except Exception as e:
            print(f"{pid} FAIL: {e}", flush=True)
        time.sleep(1)
    p = "docs/_lit_pubmed_detail.json"
    try:
        store = json.load(open(p, encoding="utf-8"))
    except Exception:
        store = {}
    store.update(out)
    json.dump(store, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
