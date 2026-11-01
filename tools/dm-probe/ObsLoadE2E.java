import com.ccr.core.FactObservationLoader;
import com.ccr.etl.Reconciliation;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;

/**
 * 真机验证 fact_observation 装载链路。
 *
 * <p>用独立批号跑一次真实装载，跑完可按批号清理。
 * 关键看两件事：单批耗时是否在窗口内、第一批对账是否闭合。
 */
public final class ObsLoadE2E {
    public static void main(String[] a) throws Exception {
        String batch = a.length > 0 ? a[0] : "obs-e2e-probe";

        HikariConfig hc = new HikariConfig();
        // 连接串从本地配置读（该文件已 gitignore），不硬编码内网地址与口令
        hc.setJdbcUrl(DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000"));
        hc.setUsername(DmEnv.myUser());
        hc.setPassword(DmEnv.myPwd());
        hc.setMaximumPoolSize(8);
        DataSource ds = new HikariDataSource(hc);

        StringBuilder out = new StringBuilder();
        out.append("批号=").append(batch).append("\n");

        long t0 = System.currentTimeMillis();
        FactObservationLoader loader = new FactObservationLoader(
                () -> ds, "zing_ccr_db_prod", true);
        Reconciliation rec = loader.load(batch);
        long ms = System.currentTimeMillis() - t0;

        out.append("耗时=").append(ms).append(" ms\n\n")
           .append("sourceTotal=").append(rec.sourceValidCount()).append("\n")
           .append("loaded=").append(rec.loadedCount()).append("\n")
           .append("filtered=").append(rec.filteredCount()).append("\n")
           .append("quarantined=").append(rec.quarantinedCount()).append("\n")
           .append("balanced=").append(rec.balanced()).append("\n");

        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("obs-load-e2e.txt"), out.toString());
        System.out.println(out);
        ((HikariDataSource) ds).close();
    }
}
