import com.ccr.core.CoreDimLoader;
import com.ccr.core.DeidentificationProperties;
import com.ccr.core.HmacHasher;
import com.ccr.etl.Reconciliation;

import java.io.PrintWriter;
import java.sql.Connection;

import javax.sql.DataSource;

/**
 * 在探针里调用真实的 {@link CoreDimLoader}，避免「探针自己写一套逻辑」。
 *
 * <p>探针若自己重写一遍分层规则，验证的就只是探针自身的正确性——
 * 被测代码与验证代码分离才有意义。这里直接构造应用的类，
 * 连的是生产实例的只读+目标库。
 */
public final class CoreDimRunner {

    private CoreDimRunner() {
    }

    public static void run(Connection unused, String url, String user, String pwd,
                           PrintWriter out) {
        try {
            DeidentificationProperties props = new DeidentificationProperties();
            // 探针用固定密钥：只验证打通，不验证密钥管理。真实环境由 CCR_DEID_KEY 注入
            props.setHmacKey("probe-only-key-0123456789abcdef0123456789abcdef");
            HmacHasher hasher = new HmacHasher(props);

            DataSource ds = new SingleConnDataSource(url, user, pwd);
            CoreDimLoader loader = new CoreDimLoader(() -> ds, "zing_ccr_db_prod", hasher);

            Reconciliation rec = loader.load(CoreDimLoadE2E.BATCH);
            out.println("  加载结果: " + rec.describeImbalance());
            out.println("  balanced = " + rec.balanced()
                    + "，source=" + rec.sourceValidCount()
                    + "，loaded=" + rec.loadedCount()
                    + "，quarantined=" + rec.quarantinedCount());
            for (String r : rec.reasons()) {
                out.println("    · " + r);
            }
        } catch (Exception e) {
            out.println("  CoreDimLoader 失败: " + CoreDimLoadE2E.one(e.toString()));
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(5, st.length); i++) {
                out.println("      at " + st[i]);
            }
        }
    }
}
