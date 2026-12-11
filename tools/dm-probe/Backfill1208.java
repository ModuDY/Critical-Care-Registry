import com.ccr.config.DataSourceProperties;
import com.ccr.config.DiagnosisProperties;
import com.ccr.core.CoreDimLoader;
import com.ccr.core.DeidentificationProperties;
import com.ccr.core.FactBloodgasLoader;
import com.ccr.core.FactDiagnosisLoader;
import com.ccr.core.FactInputLoader;
import com.ccr.core.FactLabLoader;
import com.ccr.core.FactMedicationLoader;
import com.ccr.core.FactObservationLoader;
import com.ccr.core.FactObservationRevisionLoader;
import com.ccr.core.FactOutputLoader;
import com.ccr.core.FactScoreLoader;
import com.ccr.core.HmacHasher;
import com.ccr.derived.DerivedApache2Loader;
import com.ccr.derived.DerivedFluidLoader;
import com.ccr.derived.DerivedKdigoLoader;
import com.ccr.derived.DerivedSofaLoader;
import com.ccr.etl.Reconciliation;

import javax.sql.DataSource;
import java.io.FileInputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * 补跑指定批次的下游层（core → fact → derived）。
 *
 * <p><b>为什么必须补</b>：20261208 批 STG 层 8 个任务已 success
 * （stg_patient_info 落 4,197 行），但 24 个下游任务在次日 01:00 被
 * {@code skipStaleBatch} 整批置 skipped，于是 dim_stay 只剩 12-09 批的 8 行 ——
 * 页面「表里数据很多、队列只有 8 个患者」就是这么来的。
 *
 * <p><b>为什么不走 job_etl_task</b>：走队列会<b>自我抵消</b> ——
 * 把任务重置成 ready 后，下一次 tick 的 {@code skipStaleBatch} 会立刻
 * 按「早于当前批」重新置 skipped。这个缺陷单独修，补数据不能等它。
 *
 * <p><b>安全性</b>：这些 Loader 只读写科研库（{@code zing_ccr_db_prod}）的
 * STG 表，<b>不访问源库</b>（已逐条核对 SQL，全部 {@code FROM <db>.stg_*}）。
 * 故白天补跑不会给临床业务系统带来压力。
 *
 * <p><b>幂等</b>：事实层先 {@code DELETE ... WHERE load_batch = ?} 再插入；
 * dim 三层按业务键判重，已存在即跳过。重跑不会产生重复行。
 *
 * <p>用法：{@code java Backfill1208 [batch] [--dry] [--only=core,fact,derived]}
 */
public class Backfill1208 {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        String batch = args.length > 0 && !args[0].startsWith("--") ? args[0] : "20261208";
        boolean dry = java.util.Arrays.asList(args).contains("--dry");
        String only = "";
        for (String a : args) {
            if (a.startsWith("--only=")) {
                only = a.substring("--only=".length());
            }
        }

        Class.forName("dm.jdbc.driver.DmDriver");
        String url = DmEnv.dmUrl();
        url = url.contains("schema=")
                ? url.replaceAll("schema=[^&]*", "schema=" + DB)
                : url + (url.contains("?") ? "&" : "?") + "schema=" + DB;

        DataSource ds = new SingleConnDataSource(url, DmEnv.dmUser(), DmEnv.dmPwd());
        Supplier<DataSource> sup = () -> ds;

        // 密钥必须与线上一致，否则新算出的 patient_hash 与既有行对不上，
        // 同一个病人会变成两个人（dim_patient 会多出一整套）
        DeidentificationProperties deid = new DeidentificationProperties();
        deid.setHmacKey(readDeidKey());
        HmacHasher hasher = new HmacHasher(deid);

        // 肌酐编码：B 院是 100210（见 config/application.b-dm.yml 的 lis-sofa-codes[2]）
        String creatinineCode = "100210";

        try (PrintWriter out = new PrintWriter(System.out, true, StandardCharsets.UTF_8)) {
            out.println("补跑批次 = " + batch + (dry ? "   [DRY]" : ""));
            out.println("前置：stg_patient_info 本批 "
                    + scalar(ds, "SELECT COUNT(*) FROM " + DB + ".stg_patient_info"
                    + " WHERE load_batch = '" + batch + "'") + " 行");
            out.println("现状：dim_stay 全表 "
                    + scalar(ds, "SELECT COUNT(*) FROM " + DB + ".dim_stay") + " 行\n");

            Map<String, String> results = new LinkedHashMap<>();

            boolean doCore = only.isEmpty() || only.contains("core");
            boolean doFact = only.isEmpty() || only.contains("fact");
            boolean doDerived = only.isEmpty() || only.contains("derived");

            if (doCore) {
                out.println("########## 1. CORE 维表");
                if (dry) {
                    out.println("  [DRY] 跳过");
                } else {
                    call(out, results, "etl_core_dims",
                            () -> new CoreDimLoader(sup, DB, hasher).load(batch));
                }
                out.println("  → dim_stay 现有 "
                        + scalar(ds, "SELECT COUNT(*) FROM " + DB + ".dim_stay") + " 行\n");
            }

            if (doFact) {
                out.println("########## 2. FACT 事实层");
                if (dry) {
                    out.println("  [DRY] 跳过");
                } else {
                    call(out, results, "etl_fact_diagnosis",
                            () -> new FactDiagnosisLoader(sup, DB, false,
                                    new DiagnosisProperties()).load(batch));
                    call(out, results, "etl_fact_score",
                            () -> new FactScoreLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_bloodgas",
                            () -> new FactBloodgasLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_input",
                            () -> new FactInputLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_output",
                            () -> new FactOutputLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_medication",
                            () -> new FactMedicationLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_lab",
                            () -> new FactLabLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_observation",
                            () -> new FactObservationLoader(sup, DB, false).load(batch));
                    call(out, results, "etl_fact_observation_revision",
                            () -> new FactObservationRevisionLoader(sup, DB, DB, false).load(batch));
                }
                out.println();
            }

            if (doDerived) {
                out.println("########## 3. DERIVED 派生层");
                if (dry) {
                    out.println("  [DRY] 跳过");
                } else {
                    call(out, results, "etl_derived_sofa",
                            () -> new DerivedSofaLoader(sup, DB).load(batch));
                    call(out, results, "etl_derived_kdigo",
                            () -> new DerivedKdigoLoader(sup, DB, creatinineCode).load(batch));
                    call(out, results, "etl_derived_apache2",
                            () -> new DerivedApache2Loader(sup, DB, creatinineCode).load(batch));
                    call(out, results, "etl_derived_fluid",
                            () -> new DerivedFluidLoader(sup, DB).load(batch));
                }
                out.println();
            }

            out.println("########## 汇总");
            int bad = 0;
            for (Map.Entry<String, String> e : results.entrySet()) {
                out.println("  " + e.getKey() + "  " + e.getValue());
                if (e.getValue().startsWith("❌")) {
                    bad++;
                }
            }
            out.println("\n失败 " + bad + " 个");

            out.println("\n########## 补跑后各层行数");
            for (String t : new String[]{"dim_patient", "dim_encounter", "dim_stay",
                    "fact_diagnosis", "fact_score", "fact_bloodgas", "fact_lab",
                    "fact_observation", "derived_sofa", "derived_kdigo",
                    "derived_apache2", "derived_fluid"}) {
                out.println("  " + pad(t) + scalar(ds, "SELECT COUNT(*) FROM " + DB + "." + t));
            }
            out.println("  " + pad("dim_stay 去重患者") + scalar(ds,
                    "SELECT COUNT(DISTINCT patient_id) FROM " + DB + ".dim_stay"
                            + " WHERE del_flag = '0'"));
        }
    }

    @FunctionalInterface
    private interface LoadCall {
        Reconciliation load() throws Exception;
    }

    private static void call(PrintWriter out, Map<String, String> results,
                             String name, LoadCall c) {
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = c.load();
            long sec = (System.currentTimeMillis() - t0) / 1000;
            String mark = rec.balanced() ? "OK  " : "WARN";
            out.println("  " + mark + " " + pad(name) + " 源=" + rec.sourceValidCount()
                    + " 入仓=" + rec.loadedCount()
                    + " 过滤=" + rec.filteredCount()
                    + " 隔离=" + rec.quarantinedCount()
                    + "  " + sec + " s");
            for (String r : rec.reasons()) {
                out.println("        · " + r);
            }
            results.put(name, mark + " 入仓 " + rec.loadedCount() + "  " + sec + " s"
                    + (rec.balanced() ? "" : "（未平：" + rec.describeImbalance() + "）"));
        } catch (Exception e) {
            String s = e.getMessage() == null ? e.toString() : e.getMessage();
            s = s.replaceAll("\\s+", " ").trim();
            if (s.length() > 220) {
                s = s.substring(0, 220);
            }
            out.println("  ❌ " + pad(name) + s);
            results.put(name, "❌ " + s);
        }
    }

    private static String pad(String s) {
        return s.length() >= 34 ? s + " " : s + " ".repeat(34 - s.length());
    }

    private static long scalar(DataSource ds, String sql) throws Exception {
        try (Connection c = ds.getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }

    /** 与线上同一把密钥：从 conf/ccr.env 读，绝不硬编码 */
    private static String readDeidKey() throws Exception {
        String env = System.getenv("CCR_DEID_KEY");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream("d:/work/ResearchDataBase/conf/ccr.env")) {
            p.load(in);
        }
        String k = p.getProperty("CCR_DEID_KEY");
        if (k == null || k.isBlank()) {
            throw new IllegalStateException("conf/ccr.env 里没有 CCR_DEID_KEY");
        }
        return k.trim();
    }
}
