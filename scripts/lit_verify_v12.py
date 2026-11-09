"""v1.2 新增条目的 DOI/元数据核验：
不用 Europe PMC 的 doi 字段（已知会把参考文献 DOI 错填成自身 DOI），
而是用 **标题** 去 CrossRef query.bibliographic 匹配，再取回权威 biblio。
"""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-research-lit/1.0 (mailto:research@example.org)"}

# (key, pmid, 期刊提示, 年份, 标题)
ITEMS = [
    ("brinton2022", "34726477", "Journal of Comparative Effectiveness Research", 2022,
     "Missing data methods for intensive care unit SOFA scores in electronic health records studies: results from a Monte Carlo simulation"),
    ("schneck2021", "33760709", "Annals of the American Thoracic Society", 2021,
     "A Comparative Analysis of the Respiratory Subscore of the Sequential Organ Failure Assessment Scoring System"),
    ("braasch2022", "35076318", "Surgical Infections", 2022,
     "Availability of Multiple Organ Failure Score Components in Surgical Patients"),
    ("meyereschbach2026", "42900705", "Journal of the American Medical Informatics Association", 2026,
     "Variability in automated sepsis case detection: a systematic analysis of implementation methods in clinical data repositories"),
    ("cohen2024", "38253623", "Scientific Reports", 2024,
     "Subtle variation in sepsis-III definitions markedly influences predictive performance within and across methods"),
    ("yu2021", "33591014", "Critical Care Medicine", 2021,
     "Comparison of Sepsis Definitions as Automated Criteria"),
    ("rhee2019", "30431493", "Critical Care Medicine", 2019,
     "Variation in Identifying Sepsis and Organ Dysfunction Using Administrative Versus Electronic Clinical Data and Impact on Hospital Outcome Comparisons"),
    ("thompson2018", "30354572", "Circulation: Cardiovascular Quality and Outcomes", 2018,
     "Impact of Missing Stroke Severity Data on the Accuracy of Hospital Ischemic Stroke Mortality Profiling"),
    ("vail2021", "33761299", "American Journal of Respiratory and Critical Care Medicine", 2021,
     "Attention to Immortal Time Bias in Critical Care Research"),
    ("benchimol2015", "26440803", "PLOS Medicine", 2015,
     "The REporting of studies Conducted using Observational Routinely-collected health Data (RECORD) statement"),
    ("huijben2020", "32100061", "Intensive Care Medicine", 2020,
     "Changing care pathways and between-center practice variations in intensive care for traumatic brain injury across Europe: a CENTER-TBI analysis"),
    ("teotia2024", "38621640", "Journal of Biomedical Informatics", 2024,
     "Variation in monitoring: Glucose measurement in the ICU as a case study to preempt spurious correlations"),
    ("reineck2014", "24394628", "Critical Care Medicine", 2014,
     "Hospital factors associated with discharge bias in ICU performance measurement"),
    ("terry2015", "26613043", "Journal of Intensive Care", 2015,
     "Prospective evaluation of inappropriate unable-to-assess CAM-ICU documentations of critically ill adult patients"),
    ("rewa2017", "27730284", "Intensive Care Medicine", 2017,
     "Quality indicators of continuous renal replacement therapy (CRRT) care in critically ill patients: a systematic review"),
    ("gillies2020", "32795506", "Journal of Biomedical Informatics", 2020,
     "Demonstrating the consequences of learning missingness patterns in early warning systems for preventative health care: A novel simulation and solution"),
    ("soja2008", "18297270", "Intensive Care Medicine", 2008,
     "Implementation, reliability testing, and compliance monitoring of the Confusion Assessment Method for the Intensive Care Unit in trauma patients"),
    ("page2009", "19203391", "Critical Care", 2009,
     "Routine delirium monitoring in a UK critical care unit"),
    ("wlodzimirow2012", "23078781", "Critical Care", 2012,
     "A comparison of RIFLE with and without urine output criteria for acute kidney injury in critically ill patients"),
    ("holt2012", "21994091", "British Journal of Surgery", 2012,
     "Multicentre study of the quality of a large administrative data set and implications for comparing death rates"),
    ("johnson2018mimic", "29036464", "Journal of the American Medical Informatics Association", 2018,
     "The MIMIC Code Repository: enabling reproducibility in critical care research"),
    ("raffa2022", "35354159", "Critical Care Medicine", 2022,
     "The Global Open Source Severity of Illness Score (GOSSIS)"),
    ("wang2023rcd", "37081410", "BMC Medical Research Methodology", 2023,
     "Data source profile reporting by studies that use routinely collected health data to explore the effects of drug treatment"),
    ("vail2021b", "20335718", "Critical Care Medicine", 2010,
     "Immortal time bias in critical care"),
    ("dendale2006", "", "Critical Care", 2006,
     "A comparison of admission and worst 24-hour Acute Physiology and Chronic Health Evaluation II scores"),
]

OUT = "docs/_lit_clean2.json"


def get(url, tries=4):
    for t in range(tries):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=50) as r:
                return json.load(r)
        except Exception as e:
            print(f"   retry #{t}: {e}", flush=True)
            time.sleep(5)
    return None


def norm(s):
    return "".join(c.lower() for c in (s or "") if c.isalnum())


def main():
    try:
        store = json.load(open(OUT, encoding="utf-8"))
    except Exception:
        store = {}
    for key, pmid, jr, yr, title in ITEMS:
        if key in store and store[key].get("doi"):
            continue
        url = "https://api.crossref.org/works?" + urllib.parse.urlencode({
            "query.bibliographic": title, "rows": 5,
            "select": "DOI,title,author,container-title,volume,issue,page,issued,type,published"})
        d = get(url)
        if not d:
            print(f"{key} FAILED query", flush=True)
            continue
        best, bestscore = None, 0
        for it in d["message"]["items"]:
            t = (it.get("title") or [""])[0]
            score = 0
            if norm(t) == norm(title):
                score = 3
            elif norm(title)[:60] in norm(t) or norm(t)[:60] in norm(title):
                score = 2
            elif set(norm(title).split()) & set(norm(t).split()):
                score = 1
            if score > bestscore:
                best, bestscore = it, score
        if not best:
            print(f"{key} NO MATCH", flush=True)
            continue
        rec = {
            "key": key, "pmid": pmid, "doi": best["DOI"].lower(),
            "title": (best.get("title") or [""])[0],
            "journal": (best.get("container-title") or [""])[0],
            "volume": best.get("volume") or "", "issue": best.get("issue") or "",
            "pages": best.get("page") or "",
            "year": str((best.get("issued") or {}).get("date-parts", [[""]])[0][0]),
            "authors": [{"family": a.get("family", ""), "given": a.get("given", "")}
                        for a in (best.get("author") or []) if a.get("family")],
            "match": bestscore,
        }
        store[key] = rec
        flag = "" if bestscore >= 2 else "  <<< WEAK MATCH, 需人工确认"
        print(f"{key} m={bestscore} {rec['doi']} | {rec['journal'][:34]} {rec['volume']}({rec['issue']}):{rec['pages']} {rec['year']}{flag}", flush=True)
        json.dump(store, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        time.sleep(1.2)


if __name__ == "__main__":
    main()
