"""BibTeX generation v2 - from clean CrossRef metadata (family/given separated)."""
import json, re

C = json.load(open("docs/_lit_clean.json", encoding="utf-8"))

CN = json.load(open("docs/_lit_cn_meta.json", encoding="utf-8")) if False else {
 "he2023delirium": {
   "authors": [("He","D."),("Zhang","Q."),("Zhou","X."),("Zhong","J.")],
   "title": "Prevalence, risk factors and characteristics of delirium in intensive care unit patients: a prospective observational study",
   "journal": "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue", "year": 2023, "volume": "35", "issue": "6",
   "page": "638-642", "doi": "10.3760/cma.j.cn121430-20220913-00832", "pmid": "37366132"},
 "crrtfluid2026": {
   "authors": [("","Critical Care Medicine Branch of China International Exchange and Promotion Association for Medical and Health Care"),("","Chinese Cooperation Group of Critical Care Blood Purification")],
   "title": "Chinese clinical practice guideline on prescription fluids application for continuous renal replacement therapy (2026 edition)",
   "journal": "Zhonghua Yi Xue Za Zhi", "year": 2026, "volume": "106", "issue": "15",
   "page": "1409-1424", "doi": "10.3760/cma.j.cn112137-20260108-00083", "pmid": "41986118"},
 "jin2024nuf": {
   "authors": [("Jin","L."),("Zhang","L.")],
   "title": "Attention should be paid to the application of net ultrafiltration rate in continuous renal replacement therapy for critically ill patients",
   "journal": "Zhonghua Yi Xue Za Zhi", "year": 2024, "volume": "104", "issue": "44",
   "page": "4033-4037", "doi": "10.3760/cma.j.cn112137-20240502-01026", "pmid": "39573951"},
 "shenyn2024": {
   "authors": [("Shen","Y. N."),("Wu","B. Y."),("Liu","K."),("Xu","W.")],
   "title": "Association between early net ultrafiltration rate and outcomes in patients with cardiac surgery-associated acute kidney injury receiving continuous renal replacement therapy",
   "journal": "Zhonghua Yi Xue Za Zhi", "year": 2024, "volume": "104", "issue": "44",
   "page": "4057-4064", "doi": "10.3760/cma.j.cn112137-20240406-00796", "pmid": "39573953"},
 "shen2024clabsi": {
   "authors": [("Shen","Y."),("Tai","Z."),("Bai","X."),("Song","X.")],
   "title": "Prevention and control status of central line-associated bloodstream infection in intensive care unit in Shandong province: a cross-sectional survey analysis",
   "journal": "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue", "year": 2024, "volume": "36", "issue": "12",
   "page": "1315-1320", "doi": "10.3760/cma.j.cn121430-20240430-00397", "pmid": "39780679"},
 "chen2021cvcburn": {
   "authors": [("Chen","L. J."),("Liu","L. L."),("Sun","L. L."),("Chen","N. N.")],
   "title": "Scoping review on prevention of central venous catheter-related bloodstream infection in burn patients",
   "journal": "Zhonghua Shao Shang Za Zhi", "year": 2021, "volume": "37", "issue": "10",
   "page": "970-977", "doi": "10.3760/cma.j.cn501120-20201027-00447", "pmid": "34689467"},
}


def au_str(items):
    parts = []
    for a in items:
        if isinstance(a, dict):
            fam, giv = (a.get("family") or "").strip(), (a.get("given") or "").strip()
        else:
            fam, giv = (a[0] or "").strip(), (a[1] or "").strip()
        if fam:
            parts.append(f"{fam}, {giv}".rstrip().rstrip(","))
        else:
            parts.append("{" + giv + "}")
    return " and ".join(parts) if len(parts) <= 6 else parts[0] + " and others"


def entry(key, m, chinese=False):
    fields = [f"  author       = {{{au_str(m['authors'])}}}",
              f"  title        = {{{' '.join(m['title'].split()).rstrip('.')}}}",
              f"  journal      = {{{' '.join(m['journal'].split())}}}",
              f"  year         = {{{m['year']}}}"]
    if m.get("volume"):
        fields.append(f"  volume       = {{{m['volume']}}}")
    if m.get("issue"):
        fields.append(f"  number       = {{{m['issue']}}}")
    pg = str(m.get("page") or "").strip()
    if pg and pg.lower() != "none":
        fields.append(f"  pages        = {{{pg.replace('-', '--') if '--' not in pg else pg}}}")
    if m.get("doi"):
        fields.append(f"  doi          = {{{m['doi']}}}")
    if m.get("pmid"):
        fields.append(f"  pmid         = {{{m['pmid']}}}")
    if chinese:
        fields.append("  language     = {chinese}")
    return "@article{" + key + ",\n" + ",\n".join(fields) + "\n}\n"


ORDER = [
 "singer2016","seymour2016","lambden2019","moreno2023","sofa2_2025","sofa2china2026",
 "alrawashdeh2024","wayne2021","hofford2022","amland2019","missingsofa2024","chineseicubigdata2024",
 "devlin2018","pun2005","dale2014","toth2025","munoz2024","blanchard2025","chong2026","he2023delirium",
 "messmer2020","zhang2019fb","wang2021traj","white2025","beaubien2025","silversides2022",
 "koeze2017","uo_liberal2013","malbrain2024","siew2015","warnock2021","bjornstad2025","russell2021","pyaki2025",
 "johnson2017","bennett2022","rojas2025clif","record2015","repro_ehr2017","weiskopf2016","estiri2022",
 "pilowsky2024","jegou2026","transport2024","frat2021",
 "rose2017","coreoutcome2019","renard2023","burns2021",
 "shen2018","vasquez2021","crrtpresc2020","bellomo2009","crrtdowntime2026",
 "crrtfluid2026","jin2024nuf","shenyn2024",
 "wangm2025iche","su2023frontmed","rosenthal2023","nuvials2025","shen2024clabsi","chen2021cvcburn",
 "tuinte2025","ciad450",
]

out, missing = [], []
for k in ORDER:
    if k in C:
        out.append(entry(k, C[k]))
    elif k in CN:
        out.append(entry(k, CN[k], chinese=True))
    else:
        missing.append(k)

open("docs/_lit_bib.bib", "w", encoding="utf-8").write("\n".join(out) + ("\n" + "\n".join(f"% MISSING: {m}" for m in missing) if missing else ""))
print("entries:", len(out), "missing:", missing)
