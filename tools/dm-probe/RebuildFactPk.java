import java.sql.*;

/**
 * 重建 fact_observation 与 fact_lab，使主键包含 load_batch。
 *
 * <p>两表当前都是 0 行（已核实），因此可直接重建，无数据迁移风险。
 */
public final class RebuildFactPk {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";

    public static void main(String[] a) throws Exception {
        String file = java.nio.file.Files.readString(
                java.nio.file.Paths.get("../../deploy/sql/mysql/005_p2_facts.sql"));
        StringBuilder out = new StringBuilder();

        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            for (String target : new String[]{"fact_observation", "fact_lab"}) {
                // 先确认仍为 0 行，避免误删
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM zing_ccr_db_prod." + target)) {
                    long n = rs.next() ? rs.getLong(1) : -1;
                    if (n != 0) {
                        out.append("[跳过] ").append(target)
                           .append(" 有 ").append(n).append(" 行，不做重建\n");
                        continue;
                    }
                }
                st.execute("DROP TABLE zing_ccr_db_prod." + target);

                // 从 DDL 文件里摘出这张表的 CREATE 语句
                String create = extract(file, target);
                if (create == null) {
                    out.append("[失败] DDL 文件里找不到 ").append(target).append("\n");
                    continue;
                }
                st.execute(create);
                out.append("[重建] ").append(target).append(" 主键已含 load_batch\n");
            }

            // 核对主键列
            for (String target : new String[]{"fact_observation", "fact_lab"}) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE"
                        + " WHERE TABLE_SCHEMA='zing_ccr_db_prod' AND TABLE_NAME='"
                        + target + "' AND CONSTRAINT_NAME='PRIMARY'"
                        + " ORDER BY ORDINAL_POSITION")) {
                    StringBuilder cols = new StringBuilder();
                    while (rs.next()) {
                        cols.append(rs.getString(1)).append(' ');
                    }
                    out.append("\n").append(target).append(" 主键: ")
                       .append(cols.toString().trim());
                }
            }
        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        }

        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("rebuild-fact-pk.txt"), out.toString());
        System.out.println(out);
    }

    /** 从 DDL 文件中摘出指定表的 CREATE TABLE 语句（到分号为止） */
    private static String extract(String file, String table) {
        String key = "CREATE TABLE zing_ccr_db_prod." + table;
        int start = file.indexOf(key);
        if (start < 0) {
            return null;
        }
        // 从 CREATE 到其后第一个分号（跳过注释行里的分号）
        StringBuilder sb = new StringBuilder();
        for (String line : file.substring(start).split("\n")) {
            String t = line.strip();
            if (t.startsWith("--")) {
                continue;
            }
            sb.append(line).append('\n');
            if (t.endsWith(";")) {
                break;
            }
        }
        String s = sb.toString().trim();
        return s.endsWith(";") ? s.substring(0, s.length() - 1) : s;
    }
}
