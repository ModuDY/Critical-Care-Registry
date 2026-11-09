import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.ResearchQueryService;
import com.ccr.web.cohort.CohortFilterParser;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 只读探针：按药名反查病人，重点验一件事——<b>队列人数会不会被给药次数放大</b>。
 *
 * <p>这是用药维度最容易错的地方：写成 JOIN 时 SQL 完全跑得通，返回的行也「看起来对」，
 * 只是每个人按给药条数重复出现。氯化钠这种高频药一个停留能开上百次，
 * 放大后「共 N 条」会变成上万，而且没有任何报错。
 */
public class DrugQuery {

    public static void main(String[] args) {
        try {
            DataSourceProperties props = new DataSourceProperties();
            props.getResearch().setUrl(DmEnv.myUrl());
            props.getResearch().setUsername(DmEnv.myUser());
            props.getResearch().setPassword(DmEnv.myPwd());
            ResearchQueryService svc =
                    new ResearchQueryService(new DataSourceRegistry(props), props);

            for (String drug : new String[]{"万古霉素", "氯化钠", "美罗培南"}) {
                Map<String, Object> r = svc.cohort(
                        CohortFilterParser.parse(
                                "{\"drugKeyword\":\"" + drug + "\"}"), 500, null);
                Object total = r.get("total");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rows = (List<Map<String, Object>>) r.get("rows");
                Set<Object> distinct = new HashSet<>();
                if (rows != null) {
                    for (Map<String, Object> row : rows) {
                        distinct.add(row.get("patientId") + "|" + row.get("inDepart"));
                    }
                }
                say("=== 用药「" + drug + "」 total=" + total
                        + "  返回行数=" + (rows == null ? 0 : rows.size())
                        + "  去重后=" + distinct.size()
                        + (rows != null && distinct.size() == rows.size()
                                ? "  ✓ 未放大" : "  ✗ 有重复（JOIN 而非 EXISTS？）"));
            }

            say("\n=== 组合条件：住院号 + 用药");
            Map<String, Object> both = svc.cohort(CohortFilterParser.parse(
                    "{\"keyword\":\"300268404\",\"drugKeyword\":\"氯化钠\"}"), 5, null);
            say("    300268404 且用过氯化钠 → " + both.get("total") + " 条");

            say("\n=== 对照：药名不命中");
            Map<String, Object> none = svc.cohort(CohortFilterParser.parse(
                    "{\"drugKeyword\":\"不存在的药xyz\"}"), 5, null);
            say("    命中 " + none.get("total") + " 条（应为 0）");

            say("\n=== 全队列基数（对照分母）");
            Map<String, Object> all = svc.cohort(
                    com.ccr.web.cohort.CohortFilter.empty(), 1, null);
            say("    不筛任何条件 → " + all.get("total") + " 条");
        } catch (Throwable t) {
            t.printStackTrace();
        }
        System.err.flush();
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}
