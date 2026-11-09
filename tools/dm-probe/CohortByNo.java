import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.ResearchQueryService;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterParser;

import java.util.List;
import java.util.Map;

/**
 * 只读探针：用医生手上的号去查队列，看能不能查到人。
 *
 * <p>走的是线上同一条路径（{@link ResearchQueryService#cohort}），不是自己拼 SQL——
 * 上一版的关键词只比对内部代理键，症状就是「查询成功、结果 0 条」，
 * 自己拼 SQL 验不出这种错。
 */
public class CohortByNo {

    public static void main(String[] args) {
        try {
            DataSourceProperties props = new DataSourceProperties();
            props.getResearch().setUrl(DmEnv.myUrl());
            props.getResearch().setUsername(DmEnv.myUser());
            props.getResearch().setPassword(DmEnv.myPwd());
            ResearchQueryService svc =
                    new ResearchQueryService(new DataSourceRegistry(props), props);

            // 三种医生可能输入的号：病案号、住院流水号、ICU 停留号
            String[] inputs = {"300268404", "200796877", "000921214d"};
            for (String q : inputs) {
                CohortFilter f = CohortFilterParser.parse(
                        "{\"keyword\":\"" + q + "\"}");
                Map<String, Object> r = svc.cohort(f, 5, null);
                Object total = r.get("total");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rows = (List<Map<String, Object>>) r.get("rows");
                say("=== keyword=" + q + "   命中 " + total + " 条");
                if (rows != null) {
                    for (Map<String, Object> row : rows) {
                        say("    " + row.get("patientId") + " | " + row.get("ward")
                                + " | 入 " + row.get("inDepart")
                                + " | 出 " + row.get("outDepart")
                                + " | 停留 " + row.get("losDays") + " 天");
                    }
                }
            }

            say("\n=== 对照：随便一个不存在的号");
            Map<String, Object> none = svc.cohort(
                    CohortFilterParser.parse("{\"keyword\":\"999999999\"}"), 5, null);
            say("    命中 " + none.get("total") + " 条（应为 0）");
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
