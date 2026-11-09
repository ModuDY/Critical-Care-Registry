"""Generate BibTeX from verified CrossRef metadata + PubMed-only Chinese records."""
import json, re

V = json.load(open("docs/_lit_verified.json", encoding="utf-8"))

# PubMed-confirmed, CrossRef-404 (CMA journals often not registered) -> manual, sourced from esummary
CN = {
 "he2023delirium": {
   "authors": "He, D. and Zhang, Q. and Zhou, X. and Zhong, J.",
   "title": "Prevalence, risk factors and characteristics of delirium in intensive care unit patients: a prospective observational study",
   "journal": "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue", "year": 2023, "volume": 35, "number": 6,
   "pages": "638--642", "doi": "10.3760/cma.j.cn121430-20220913-00832", "pmid": "37366132", "lang": "chinese"},
 "crrtfluid2026": {
   "authors": "{Critical Care Medicine Branch of China International Exchange and Promotion Association for Medical and Health Care} and {Chinese Cooperation Group of Critical Care Blood Purification}",
   "title": "Chinese clinical practice guideline on prescription fluids application for continuous renal replacement therapy (2026 edition)",
   "journal": "Zhonghua Yi Xue Za Zhi", "year": 2026, "volume": 106, "number": 15,
   "pages": "1409--1424", "doi": "10.3760/cma.j.cn112137-20260108-00083", "pmid": "41986118", "lang": "chinese"},
 "jin2024nuf": {
   "authors": "Jin, L. and Zhang, L.",
   "title": "Attention should be paid to the application of net ultrafiltration rate in continuous renal replacement therapy for critically ill patients",
   "journal": "Zhonghua Yi Xue Za Zhi", "year": 2024, "volume": 104, "number": 44,
   "pages": "4033--4037", "doi": "10.3760/cma.j.cn112137-20240502-01026", "pmid": "39573951", "lang": "chinese"},
 "shenyn2024": {
   "authors": "Shen, Y. N. and Wu, B. Y. and Liu, K. and Xu, W.",
   "title": "Association between early net ultrafiltration rate and outcomes in patients with cardiac surgery-associated acute kidney injury receiving continuous renal replacement therapy",
   "journal": "Zhonghua Yi Xue Za Zhi", "year": 2024, "volume": 104, "number": 44,
   "pages": "4057--4064", "doi": "10.3760/cma.j.cn112137-20240406-00796", "pmid": "39573953", "lang": "chinese"},
 "shen2024clabsi": {
   "authors": "Shen, Y. and Tai, Z. and Bai, X. and Song, X.",
   "title": "Prevention and control status of central line-associated bloodstream infection in intensive care unit in Shandong province: a cross-sectional survey analysis",
   "journal": "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue", "year": 2024, "volume": 36, "number": 12,
   "pages": "1315--1320", "doi": "10.3760/cma.j.cn121430-20240430-00397", "pmid": "39780679", "lang": "chinese"},
 "chen2021cvcburn": {
   "authors": "Chen, L. J. and Liu, L. L. and Sun, L. L. and Chen, N. N.",
   "title": "Scoping review on prevention of central venous catheter-related bloodstream infection in burn patients",
   "journal": "Zhonghua Shao Shang Za Zhi", "year": 2021, "volume": 37, "number": 10,
   "pages": "970--977", "doi": "10.3760/cma.j.cn501120-20201027-00447", "pmid": "34689467", "lang": "chinese"},
}


def clean(s):
    return re.sub(r"\s+", " ", (s or "").replace("&amp;", "&")).strip()


def fmt_authors(names):
    out = []
    for a in names:
        a = (a or "").strip()
        if not a:
            continue
        if "," in a:  # already "Family, Given"
            out.append(a)
        else:
            parts = a.split()
            if len(parts) == 1:
                out.append(parts[0])
            else:
                out.append(parts[-1] + ", " + " ".join(parts[:-1]))
    if len(out) > 6:
        return out[0] + " and others"
    return " and ".join(out)


def entry(key, m):
    au = fmt_authors(m["authors"]) if isinstance(m["authors"], list) else m["authors"]
    t = clean(m["title"]).rstrip(".")
    fields = [f"  author       = {{{au}}}",
              f"  title        = {{{t}}}",
              f"  journal      = {{{clean(m['journal'])}}}",
              f"  year         = {{{m['year']}}}"]
    if m.get("volume"):
        fields.append(f"  volume       = {{{m['volume']}}}")
    if m.get("number") or m.get("issue"):
        fields.append(f"  number       = {{{m.get('number') or m.get('issue')}}}")
    if m.get("pages") and str(m.get("pages")).lower() not in ("none", ""):
        fields.append(f"  pages        = {{{str(m['pages']).replace('-', '--', 1) if '--' not in str(m['pages']) else m['pages']}}}")
    if m.get("doi"):
        fields.append(f"  doi          = {{{m['doi']}}}")
    if m.get("pmid"):
        fields.append(f"  pmid         = {{{m['pmid']}}}")
    if m.get("lang") == "chinese":
        fields.append("  language     = {chinese}")
    return f"@article{{{key},\n" + ",\n".join(fields) + "\n}\n"


ORDER = [
 # D1
 "singer2016", "seymour2016", "lambden2019", "moreno2023", "sofa2_2025", "sofa2china2026",
 "alrawashdeh2024", "wayne2021", "hofford2022", "amland2019", "missingsofa2024", "chineseicubigdata2024",
 # D2
 "devlin2018", "pun2005", "dale2014", "toth2025", "munoz2024", "blanchard2025", "chong2026", "he2023delirium",
 # D3
 "messmer2020", "zhang2019fb", "wang2021traj", "white2025", "beaubien2025", "silversides2022",
 # D4
 "koeze2017", "uo_liberal2013", "malbrain2024", "siew2015", "warnock2021", "bjornstad2025", "russell2021", "pyaki2025",
 # D5
 "johnson2017", "bennett2022", "rojas2025clif", "record2015", "repro_ehr2017", "weiskopf2016", "estiri2022",
 "pilowsky2024", "jegou2026", "transport2024", "frat2021",
 # D6
 "rose2017", "coreoutcome2019", "renard2023", "burns2021",
 # D7
 "shen2018", "vasquez2021", "crrtpresc2020", "bellomo2009", "crrtdowntime2026",
 "crrtfluid2026", "jin2024nuf", "shenyn2024",
 # D8
 "wangm2025iche", "su2023frontmed", "rosenthal2023", "nuvials2025", "shen2024clabsi", "chen2021cvcburn",
 # D9
 "tuinte2025", "ciad450",
]

out = []
for k in ORDER:
    if k in V and V[k].get("ok"):
        out.append(entry(k, V[k]))
    elif k in CN:
        out.append(entry(k, CN[k]))
    else:
        out.append(f"% MISSING: {k}\n")

open("docs/_lit_bib.bib", "w", encoding="utf-8").write("\n".join(out))
print(f"written {len(ORDER)} entries")
for k in ORDER:
    tag = "OK" if (k in V and V[k].get("ok")) else ("CN" if k in CN else "MISSING")
    print(f"  {k}: {tag}")
