"""BibTeX generation v3 - 合并 v1 已核验条目 + v1.2 新增核验条目。"""
import json

C = json.load(open("docs/_lit_clean.json", encoding="utf-8"))
C2 = json.load(open("docs/_lit_clean2.json", encoding="utf-8"))
C3 = json.load(open("docs/_lit_clean3.json", encoding="utf-8"))

CN = {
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
 # v1.2 新增中文条目（PubMed 核验，CMA DOI 不在 CrossRef）
 "gao2024bakit": {
   "authors": [("Gao","N."),("Wang","M. P."),("Jiang","L."),("Zhu","B."),("Xi","X. M.")],
   "title": "A multicenter clinical study of critically ill patients with sepsis complicated with acute kidney injury in Beijing: incidence, clinical characteristics and outcomes",
   "journal": "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue", "year": 2024, "volume": "36", "issue": "6",
   "page": "567-573", "doi": "10.3760/cma.j.cn121430-20240210-00124", "pmid": "38991953"},
 "dong2020kdigo": {
   "authors": [("Dong","G. Y."),("Qin","J. P."),("An","Y. Z."),("Kang","Y."),("Yu","X. Y.")],
   "title": "Stratified outcomes of KDIGO serum creatinine criteria in critical ill patients: a secondary analysis of a multicenter prospective study",
   "journal": "Zhonghua Wei Zhong Bing Ji Jiu Yi Xue", "year": 2020, "volume": "32", "issue": "3",
   "page": "313-318", "doi": "10.3760/cma.j.cn121430-20200218-00192", "pmid": "32385995"},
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
        elif giv:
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
    pg = str(m.get("page") or m.get("pages") or "").strip()
    if pg and pg.lower() != "none":
        fields.append(f"  pages        = {{{pg if '--' in pg else pg.replace('-', '--')}}}")
    if m.get("doi"):
        fields.append(f"  doi          = {{{m['doi']}}}")
    if m.get("pmid"):
        fields.append(f"  pmid         = {{{m['pmid']}}}")
    if chinese:
        fields.append("  language     = {chinese}")
    return "@article{" + key + ",\n" + ",\n".join(fields) + "\n}\n"


ORDER = [
 # D1 / D1b
 "singer2016","seymour2016","lambden2019","moreno2023","sofa2_2025","sofa2china2026",
 "alrawashdeh2024","wayne2021","hofford2022","amland2019","missingsofa2024",
 "brinton2022","schneck2021","braasch2022","meyereschbach2026","cohen2024","yu2021","rhee2019","wenner2009",
 # D2
 "devlin2018","pun2005","dale2014","toth2025","munoz2024","blanchard2025","chong2026",
 "soja2008","page2009","terry2015",
 # D3
 "messmer2020","zhang2019fb","wang2021traj","white2025","beaubien2025","silversides2022",
 # D4
 "koeze2017","uo_liberal2013","malbrain2024","siew2015","warnock2021","bjornstad2025","russell2021","pyaki2025",
 "wlodzimirow2012",
 # D5
 "johnson2017","bennett2022","rojas2025clif","record2015","repro_ehr2017","weiskopf2016","estiri2022",
 "pilowsky2024","jegou2026","transport2024","frat2021","johnson2018mimic","raffa2022","wang2023rcd",
 "jin2022","tyrer2022","teotia2024","gillies2020",
 # D6
 "rose2017","coreoutcome2019","renard2023","burns2021",
 # D7
 "shen2018","vasquez2021","crrtpresc2020","bellomo2009","crrtdowntime2026","rewa2017",
 # D8
 "wangm2025iche","su2023frontmed","rosenthal2023","nuvials2025",
 # D9
 "tuinte2025","ciad450",
 # D10 / 基线
 "thompson2018","vail2021","huijben2020","reineck2014","benchimol2015",
 # 中文
 "chineseicubigdata2024","su2023consensus","he2023delirium","crrtfluid2026","jin2024nuf","shenyn2024",
 "shen2024clabsi","chen2021cvcburn","gao2024bakit","dong2020kdigo",
]

merged = {}
merged.update(C)
merged.update(C2)
merged.update(C3)

out, missing = [], []
for k in ORDER:
    if k in merged:
        out.append(entry(k, merged[k]))
    elif k in CN:
        out.append(entry(k, CN[k], chinese=True))
    else:
        missing.append(k)

open("docs/_lit_bib.bib", "w", encoding="utf-8").write(
    "\n".join(out) + ("\n" + "\n".join(f"% MISSING: {m}" for m in missing) if missing else ""))
print("entries:", len(out), "missing:", missing)
