import java.sql.*;

/**
 * 验证两个 DDL 文件里的建表语句能否真正执行。
 *
 * <p>主键加上 load_batch 后长度增加，分区表还会校验「主键必须包含分区列」。
 * 只在临时库里建、测完即删，不动生产表。
 */
public final class VerifyPkDdl {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";

    public static void main(String[] a) throws Exception {
        String file = java.nio.file.Files.readString(
                java.nio.file.Paths.get("../../deploy/sql/mysql/005_p2_facts.sql"));
        StringBuilder out = new StringBuilder();

        // 建一个临时库，避免碰生产
        String tmpDb = "zing_verify_pk_tmp";
        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + tmpDb);
            st.execute("CREATE DATABASE " + tmpDb);
            out.append("临时库已建: ").append(tmpDb).append("\n\n");

            // 把文件里的 schema 名替换成临时库，逐条 CREATE TABLE 执行
            String adapted = file.replace("zing_ccr_db_prod", tmpDb);
            String[] stmts = splitStatements(adapted);
            for (String s : stmts) {
                String oneLine = s.replaceAll("\\s+", " ").trim();
                String head = oneLine.substring(0, Math.min(60, oneLine.length()));
                try {
                    st.execute(s);
                    out.append("[OK] ").append(head).append("...\n");
                } catch (SQLException e) {
                    out.append("[FAIL] ").append(head).append("...\n")
                       .append("        ").append(e.getMessage()).append("\n");
                }
            }
            st.execute("DROP DATABASE IF EXISTS " + tmpDb);
            out.append("\n临时库已删除");
        } catch (SQLException e) {
            out.append("连接或建库失败: ").append(e.getMessage());
        }

        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("verify-pk-ddl.txt"), out.toString());
        System.out.println(out);
    }

    /** 按分号切分，但要忽略注释行里的分号 */
    private static String[] splitStatements(String sql) {
        StringBuilder cur = new StringBuilder();
        java.util.List<String> list = new java.util.ArrayList<>();
        for (String line : sql.split("\n")) {
            String t = line.strip();
            if (t.startsWith("--") || t.isEmpty()) {
                continue;
            }
            cur.append(line).append('\n');
            if (t.endsWith(";")) {
                String s = cur.toString().trim();
                s = s.substring(0, s.length() - 1).trim();
                if (!s.isEmpty()) {
                    list.add(s);
                }
                cur.setLength(0);
            }
        }
        return list.toArray(new String[0]);
    }
}
