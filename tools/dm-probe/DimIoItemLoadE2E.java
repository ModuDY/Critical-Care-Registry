import com.ccr.core.DimItemDictionaryLoader;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 出入量字典真库同步验证（源 config_io_item 读各院、写研究库 dim_item 的 io 模块）。
 *
 * <p>只读源库 {@code config_io_item}，只写研究库 {@code dim_item} 的 {@code io} 模块；
 * 检验/血气/观测字典必须保持不变。
 *
 * <p>重点验证三件事：
 * <ol>
 *   <li>{@code io_type='d'} 的描述项被跳过，不进维度（源 753 项里 11 项）；</li>
 *   <li>{@code io_type} 如实落列（i=入量 / o=出量），前缀不可靠时方向靠它；</li>
 *   <li>幂等：重跑后行数不变、第二次无新增。</li>
 * </ol>
 *
 * <p>注意：源字典在<b>各院自己的</b> ICU 库，dim_item 在研究库。
 * A 院两库同实例（同连接），B 院源是 DM8、研究库是 MariaDB——跨实例同步。
 */
public class DimIoItemLoadE2E {

    private static final String TGT_DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        try (PrintWriter out = new PrintWriter(
                new File("dim-io-item-load-e2e.txt"), StandardCharsets.UTF_8)) {

            // A 院：源与研究库同实例
            site(out, "A 院 (源=zing_icu_db_prod / MariaDB)",
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(),
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), "zing_icu_db_prod");
            // B 院：源=DM8（schema zing_icu_db_prod，实测确认），研究库=A 院 MariaDB（跨实例）
            site(out, "B 院 (源=DM8 / 目标=MariaDB)",
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(),
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), "zing_icu_db_prod");
        }
        System.out.println("已写入 dim-io-item-load-e2e.txt");
    }

    private static void site(PrintWriter out, String label,
                             String srcUrl, String srcUser, String srcPwd,
                             String tgtUrl, String tgtUser, String tgtPwd,
                             String srcDb) throws Exception {
        out.println("########## " + label);
        out.println("  同步前 dim_item 各模块：" + moduleCounts(tgtUrl, tgtUser, tgtPwd));

        DimItemDictionaryLoader loader = new DimItemDictionaryLoader(
                () -> new DriverManagerDataSource(srcUrl, srcUser, srcPwd),
                () -> new DriverManagerDataSource(tgtUrl, tgtUser, tgtPwd),
                srcDb, TGT_DB, "io");

        DimItemDictionaryLoader.Result first = loader.load();
        out.println("  首次：源=" + first.sourceCount() + " 新增=" + first.insertedCount()
                + " 更新=" + first.updatedCount() + " 平衡=" + first.balanced());

        DimItemDictionaryLoader.Result second = loader.load();
        out.println("  重跑：源=" + second.sourceCount() + " 新增=" + second.insertedCount()
                + " 更新=" + second.updatedCount() + " 平衡=" + second.balanced()
                + "（重跑应 0 新增）");

        out.println("  同步后 io 模块 io_type 分布：" + ioTypeDist(tgtUrl, tgtUser, tgtPwd));
        out.println("  关键项核对：" + keyItems(tgtUrl, tgtUser, tgtPwd));
        out.println("  其它模块不受影响：" + moduleCounts(tgtUrl, tgtUser, tgtPwd));
        out.println();
    }

    private static String moduleCounts(String url, String user, String pwd) throws Exception {
        String sql = "SELECT source_module, COUNT(*) AS n FROM " + TGT_DB + ".dim_item"
                + " GROUP BY source_module ORDER BY source_module";
        return join(url, user, pwd, sql);
    }

    private static String ioTypeDist(String url, String user, String pwd) throws Exception {
        String sql = "SELECT COALESCE(io_type,'(null)') AS v, COUNT(*) AS n FROM " + TGT_DB
                + ".dim_item WHERE source_module='io' GROUP BY io_type ORDER BY v";
        return join(url, user, pwd, sql);
    }

    /** 尿量 ii_nl 必须是 o，入量静滴必须是 i —— 前缀(ii_)不可靠的关键证据。 */
    private static String keyItems(String url, String user, String pwd) throws Exception {
        String sql = "SELECT item_code, io_type FROM " + TGT_DB + ".dim_item"
                + " WHERE source_module='io' AND item_code IN ('ii_nl','ii_cll','ii_mg_jmsy')"
                + " ORDER BY item_code";
        return join(url, user, pwd, sql);
    }

    private static String join(String url, String user, String pwd, String sql) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) {
                        sb.append("=");
                    }
                    sb.append(rs.getString(i));
                }
            }
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
