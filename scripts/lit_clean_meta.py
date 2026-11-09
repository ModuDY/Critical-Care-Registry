"""Re-fetch clean CrossRef records (separate family/given, biblio) for BibTeX generation."""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-lit-verify/1.0 (mailto:research@example.org)"}
OLD = json.load(open("docs/_lit_verified.json", encoding="utf-8"))
DOIS = {k: v["doi"] for k, v in OLD.items() if v.get("ok")}
# plus the ones CrossRef timed out on earlier, now added manually
DOIS.setdefault("tuinte2025", "10.1016/j.eclinm.2025.103401")

CASES = {
    "sofa2_2025": "sentence",
    "weiskopf2016": "sentence",
    "estiri2022": "sentence",
}


def fetch(doi):
    u = "https://api.crossref.org/works/" + urllib.parse.quote(doi)
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=45) as r:
        m = json.load(r)["message"]
    au = []
    for a in (m.get("author") or []):
        fam = (a.get("family") or "").strip()
        giv = (a.get("given") or "").strip()
        if fam:
            au.append({"family": fam, "given": giv})
        elif a.get("name"):
            au.append({"family": "", "given": "", "literal": a["name"].strip()})
    return {
        "doi": m.get("DOI"),
        "title": " ".join((m.get("title") or [""])[0].split()),
        "journal": " ".join(((m.get("container-title") or [""])[0]).replace("&amp;", "&").split()),
        "year": (m.get("issued", {}).get("date-parts", [[None]])[0] or [None])[0],
        "volume": m.get("volume"),
        "issue": m.get("issue"),
        "page": m.get("page"),
        "authors": au,
    }


def main():
    out = {}
    try:
        out = json.load(open("docs/_lit_clean.json", encoding="utf-8"))
    except Exception:
        pass
    for k, d in DOIS.items():
        if k in out and out[k].get("authors"):
            continue
        for att in range(3):
            try:
                out[k] = fetch(d)
                print(f"[ok] {k}")
                break
            except Exception as e:
                if att == 2:
                    print(f"[FAIL] {k}: {e}")
                time.sleep(3)
        time.sleep(0.4)
    json.dump(out, open("docs/_lit_clean.json", "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("total clean:", len(out), "/", len(DOIS))


if __name__ == "__main__":
    main()
