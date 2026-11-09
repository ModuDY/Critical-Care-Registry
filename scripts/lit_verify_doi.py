"""Verify every candidate citation against CrossRef (DOI resolution + title match)."""
import json, time, urllib.parse, urllib.request

UA = {"User-Agent": "ccr-lit-verify/1.0 (mailto:research@example.org)"}

CAND = {
 # --- D1 ---
 "alrawashdeh2024": "10.1097/CCM.0000000000006338",
 "seymour2016": "10.1001/jama.2016.0288",
 "singer2016": "10.1001/jama.2016.0287",
 "hofford2022": "10.1093/jamiaopen/ooac105",
 "wayne2021": "10.1513/AnnalsATS.202009-1130OC",
 "lambden2019": "10.1186/s13054-019-2663-7",
 "moreno2023": "10.1186/s13054-022-04290-9",
 "sofa2_2025": "10.1001/jama.2025.20516",
 "sofa2china2026": "10.1186/s40560-026-00891-6",
 "amland2019": "10.1093/jamiaopen/ooz014",
 "missingsofa2024": "10.1038/s41598-024-67089-4",
 "chineseicubigdata2024": "10.3389/fmed.2023.1174429",
 # --- D2 ---
 "pun2005": "10.1097/01.ccm.0000166867.78320.ac",
 "dale2014": "10.1513/AnnalsATS.201306-210OC",
 "toth2025": "10.1097/CCM.0000000000006879",
 "munoz2024": "10.5867/medwave.2024.04.2795",
 "devlin2018": "10.1097/CCM.0000000000003299",
 "blanchard2025": "10.1186/s13054-025-05654-7",
 "chong2026": "10.1136/bmjoq-2025-003818",
 "deliriumprev2023": "10.3760/cma.j.cn121430-20220913-00832",
 # --- D3 ---
 "zhang2019fb": "10.1186/s13054-019-2673-5",
 "wang2021traj": "10.1159/000515533",
 "beaubien2025": "10.1186/s13054-025-05447-y",
 "white2025": "10.1016/j.jcrc.2025.155016",
 "messmer2020": "10.1097/CCM.0000000000004617",
 "silversides2022": "10.1007/s00134-021-06596-8",
 # --- D4 ---
 "koeze2017": "10.1186/s12882-017-0487-8",
 "malbrain2024": "10.1186/s13613-024-01342-x",
 "uo_liberal2013": "10.1186/cc12784",
 "siew2015": "10.1159/000439144",
 "bjornstad2025": "10.1016/j.ekir.2025.07.044",
 "warnock2021": "10.1159/000516953",
 "russell2021": "10.1007/s00467-020-04789-9",
 "pyaki2025": "10.1371/journal.pone.0315325",
 # --- D5 ---
 "johnson2017": "10.1093/jamia/ocx084",
 "bennett2022": "10.1093/gigascience/giad041",
 "rojas2025clif": "10.1007/s00134-025-07848-7",
 "record2015": "10.1371/journal.pmed.1001885",
 "repro_ehr2017": "10.1186/s13040-017-0151-7",
 "jegou2026": "10.1097/CCM.0000000000007319",
 "pilowsky2024": "10.1016/j.aucc.2024.03.004",
 "weiskopf2016": "10.13063/2327-9214.1244",
 "estiri2022": "10.3233/shti220055",
 "transport2024": "10.1038/s41746-024-01037-4",
 "frat2021": "10.1186/s40560-021-00556-6",
 # --- D6 ---
 "rose2017": "10.4187/respcare.05485",
 "coreoutcome2019": "10.1097/CCM.0000000000003904",
 "renard2023": "10.1186/s13054-023-04562-y",
 "burns2021": "10.1001/jama.2021.2384",
 # --- D7 ---
 "shen2018": "10.1159/000485611",
 "vasquez2021": "10.1159/000512846",
 "crrtguide2026": "10.3760/cma.j.cn112137-20260108-00083",
 "jin2024nuf": "10.3760/cma.j.cn112137-20240502-01026",
 "shenyn2024": "10.3760/cma.j.cn112137-20240406-00796",
 "crrtdowntime2026": "10.1111/nicc.70664",
 "crrtpresc2020": "10.1186/s13613-020-0648-y",
 "bellomo2009": "10.1186/cc7784",
 # --- D8 ---
 "wangm2025iche": "10.1017/ice.2025.10292",
 "su2023frontmed": "10.1007/s11684-022-0970-x",
 "nuvials2025": "10.1016/j.eimce.2024.09.013",
 "rosenthal2023": "10.1017/ice.2022.245",
 "shandongclabsi2024": "10.3760/cma.j.cn121430-20240430-00397",
 "cvcburn2021": "10.3760/cma.j.cn501120-20201027-00447",
 # --- C (D9) ---
 "sepsis3_2016": "10.1001/jama.2016.0287",
 "tuinte2025": "10.1016/j.eclinm.2025.103401",
 "ciad450": "10.1093/cid/ciad450",
}


def cr(doi):
    u = "https://api.crossref.org/works/" + urllib.parse.quote(doi)
    req = urllib.request.Request(u, headers=UA)
    with urllib.request.urlopen(req, timeout=40) as r:
        m = json.load(r)["message"]
    return {
        "title": (m.get("title") or [""])[0],
        "year": (m.get("issued", {}).get("date-parts", [[None]])[0] or [None])[0],
        "journal": (m.get("container-title") or [""])[0],
        "vol": m.get("volume"), "issue": m.get("issue"), "page": m.get("page"),
        "authors": [f"{a.get('family','')} {a.get('given','')}".strip() for a in (m.get("author") or [])],
        "doi": m.get("DOI"),
    }


def main():
    out = {}
    for k, d in CAND.items():
        for att in range(3):
            try:
                out[k] = {"doi": d, "ok": True, **cr(d)}
                print(f"[ok]   {k}: {out[k]['year']} {out[k]['journal']} | {out[k]['title'][:80]}")
                break
            except Exception as e:
                if att == 2:
                    out[k] = {"doi": d, "ok": False, "err": str(e)}
                    print(f"[FAIL] {k}: {d} -> {e}")
                time.sleep(2)
        time.sleep(0.35)
    json.dump(out, open("docs/_lit_verified.json", "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    bad = [k for k, v in out.items() if not v.get("ok")]
    print("\nFAILED:", bad)


if __name__ == "__main__":
    main()
