import java.io.PrintWriter;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * 导出源表真实列名清单，作为**测试资源**固化下来。
 *
 * <p>存在的理由：{@code stg_*} 的列名必须与源表逐字一致（规范 §3.2「引用字段全部沿用源表写法」），
 * 但源库不是随时可达。我第一版 DDL 就凭语义猜过列名，把 {@code depart_code} 写成
 * {@code department_code}、把 {@code in_depart_time} 写成 {@code transfer_in_time}——
 * 这两个都编译得过、测试也过得去，只有真的连库建表才会暴露。
 *
 * <p>所以把列名清单落到仓库里，让 {@code StgSourceColumnTest} 在**不连库**的情况下
 * 逐列核对：DDL 里出现的每个非 STG 自有列，都必须在这份清单里。
 */
public class DumpColumnNames {

    /** 十张 STG 对应的源表 */
    static final String[][] PAIRS = {
            {"stg_observe_module_item_record", "patient_observe_module_item_record"},
            {"stg_io_module_item_record", "patient_io_module_item_record"},
            {"stg_measure_module_item_record", "patient_measure_module_item_record"},
            {"stg_crrt_module_item_record", "patient_crrt_module_item_record"},
            {"stg_ecmo_module_item_record", "patient_ecmo_module_item_record"},
            {"stg_abs_record_item", "patient_abs_record_item"},
            {"stg_patient_info_lis_item", "patient_info_lis_item"},
            {"stg_patient_info", "patient_info"},
            {"stg_advice_execute", "patient_advice_execute"},
            {"stg_tube_record", "patient_tube_record"}
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        File outFile = new File(args.length > 0 ? args[0] : "src-columns.txt");

        // 不能用 DATABASE()：本项目连接串不含库名（已实测返回 null），
        // 用它做条件会静默查出 0 列——第一版就是这样，10 张表全部"查不到"却没报错。
        // 显式写 schema 名，并在下面校验至少查到列，避免再次静默失败。
        String sql = "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = 'zing_icu_db_prod' AND TABLE_NAME = ? "
                + "ORDER BY ORDINAL_POSITION";

        try (PrintWriter out = new PrintWriter(outFile, StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(
                     DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             PreparedStatement ps = c.prepareStatement(sql)) {

            out.println("# 源库真实列名清单（自动导出，勿手改）");
            out.println("# 用途：StgSourceColumnTest 在不连库的情况下核对 STG DDL 的列名");
            out.println("# 格式：<源表名> <列名>，一行一对");
            out.println();

            for (String[] pair : PAIRS) {
                out.println("# " + pair[0] + " -> " + pair[1]);
                ps.setString(1, pair[1]);
                int n = 0;
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.println(pair[1] + " " + rs.getString(1).toLowerCase());
                        n++;
                    }
                }
                if (n == 0) {
                    // 查不到列必须当作失败，不能只打个警告继续。
                    // 第一版因为 schema 写错，10 张表全部查出 0 列，
                    // 但程序仍然正常退出并写出文件——下游测试拿到空清单，
                    // 会"全部通过"，反而把问题藏得更深。
                    throw new IllegalStateException(
                            "源表查不到列: " + pair[1] + "（schema 名或表名可能有误）");
                }
                out.println();
            }
        }
        System.out.println("done -> " + outFile.getPath());
    }
}
