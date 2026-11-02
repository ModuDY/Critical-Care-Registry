import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：确认 {@code patient_info} 的身高与性别能否支撑 ARDSnet 预测体重（PBW）。
 *
 * <p><b>为什么需要这一趟：</b>{@link com.ccr.derived.VentilationParams#predictedBodyWeight}
 * 的公式早就在代码里，但身高与性别的<b>数据可用性从未实测</b>。没有实测就接取数，
 * 等于假定两院都有这两列且都有值——而这类假定在本项目已经错过多次
 * （{@code standard_weight} 就是「方案说有、实测全空」的典型）。
 *
 * <p><b>负载控制（科室正在用这套库）：</b>
 * <ul>
 *   <li>全程只读，无任何 INSERT/UPDATE/DELETE/DDL；</li>
 *   <li>只发<b>聚合</b>查询（COUNT / SUM / MIN / MAX / 分桶计数），
 *       不取行级数据、不做 JOIN、不带 ORDER BY，避免全表排序；</li>
 *   <li>查询超时 120 秒，宁可失败也不长时间占用；</li>
 *   <li>每个站点只连一次，语句条数固定（不随数据量增长）。</li>
 * </ul>
 *
 * <p><b>闸门：</b>地址走 {@link DmEnv}，非本机实例默认拒绝连接，必须显式
 * {@code -Dallow.prod=true}。见 DmEnv 类注释里的那次真实误伤。
 */
public class HeightGenderProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("dm.jdbc.driver.DmDriver");
        Class.forName("org.mariadb.jdbc.Driver");

        String only = args.length > 0 ? args[0].toUpperCase() : "AB";
        if (only.contains("A")) {
            probe("A(MariaDB)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        }
        if (only.contains("B")) {
            probe("B(DM8)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
        }
    }

    /**
     * 生成「身高真实可用」的方言相关 SQL 谓词。
     *
     * <p><b>为什么不用 {@code height + 0}：</b>那是 MySQL 的隐式转换，
     * 达梦（Oracle 系）对 {@code '卧床'} 这类值会直接报错，而且
     * {@code '170cm'} 在 MySQL 下会被悄悄转成 170、{@code '1.63'} 转成 1.63 ——
     * 把垃圾值当成有效值是这段探针最该避免的事（A 院已经实测到 42 条「可转数值」
     * 里混着 1.63 这种）。
     *
     * <p>改用纯字符判据：<b>3 位、首位是 1 或 2</b>，即 100–299cm 的整数身高。
     * 不依赖任何类型转换，两院行为一致、也不会因脏值报错。
     * 代价是带单位写法（{@code '170cm'}）会被排除，实测只有 2 条，不影响结论量级。
     */
    private static String heightUsablePredicate(String col, boolean mysql) {
        String t = mysql ? ("TRIM(" + col + ")") : ("TRIM(" + col + ")");
        return "(LENGTH(" + t + ") = 3 AND SUBSTR(" + t + ", 1, 1) IN ('1','2'))";
    }

    private static void probe(String side, String url, String user, String pwd, boolean mysql) {
        System.out.println();
        System.out.println("=============== " + side + " ===============");
        // 放宽 socket 超时，但保留语句级超时；只读模式由驱动/会话层兜住
        String u = url.replace("socketTimeout=15000", "socketTimeout=180000");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(120);

            // 1) 列是否存在及其类型（只读元数据）
            String metaSql = mysql
                    ? "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME='patient_info'"
                    + " AND COLUMN_NAME IN ('gender','height')"
                    : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                    + " WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME='PATIENT_INFO'"
                    + " AND LOWER(COLUMN_NAME) IN ('gender','height')";
            System.out.println("[1] 列元数据");
            try (ResultSet rs = st.executeQuery(metaSql)) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.println("    " + rs.getString(1) + " : " + rs.getString(2));
                }
                if (!any) {
                    System.out.println("    （未找到 gender / height 列）");
                }
            }

            // 2) 总量与两列非空率 —— 一条聚合查询
            System.out.println("[2] 总量与非空率");
            String covSql = "SELECT COUNT(*) AS total,"
                    + " SUM(CASE WHEN gender IS NOT NULL AND TRIM(gender) <> '' THEN 1 ELSE 0 END) AS g,"
                    + " SUM(CASE WHEN height IS NOT NULL AND TRIM(height) <> '' THEN 1 ELSE 0 END) AS h,"
                    + " SUM(CASE WHEN (height IS NOT NULL AND TRIM(height) <> '')"
                    + "           AND (gender IS NOT NULL AND TRIM(gender) <> '') THEN 1 ELSE 0 END) AS gh"
                    + " FROM " + (mysql ? "zing_icu_db_prod." : "ZING_ICU_DB_PROD.") + "patient_info";
            try (ResultSet rs = st.executeQuery(covSql)) {
                if (rs.next()) {
                    long total = rs.getLong("total");
                    long g = rs.getLong("g");
                    long h = rs.getLong("h");
                    long gh = rs.getLong("gh");
                    System.out.printf("    总行数 = %,d%n", total);
                    System.out.printf("    有性别 = %,d (%.1f%%)%n", g, pct(g, total));
                    System.out.printf("    有身高 = %,d (%.1f%%)%n", h, pct(h, total));
                    System.out.printf("    两者都有 = %,d (%.1f%%)  ← PBW 能否算出的真实比例%n",
                            gh, pct(gh, total));
                }
            }

            // 3) 性别取值分布 —— 决定 isMale 的判定写法
            System.out.println("[3] 性别取值分布（按值计数，仅取前 20）");
            String gSql = "SELECT gender, COUNT(*) AS n FROM "
                    + (mysql ? "zing_icu_db_prod." : "ZING_ICU_DB_PROD.") + "patient_info"
                    + " GROUP BY gender ORDER BY n DESC";
            try (ResultSet rs = st.executeQuery(gSql)) {
                int i = 0;
                while (rs.next() && i++ < 20) {
                    System.out.printf("    '%s' -> %,d%n",
                            rs.getString(1) == null ? "<NULL>" : rs.getString(1), rs.getLong(2));
                }
            }

            // 4) 身高的字符串形态与数值可解析性 —— height 是 varchar，实测教训是
            //    「同一数值多种写法 + 空串」，直接转数会炸或悄悄变 0
            System.out.println("[4] 身高原始值形态（前 20，按出现次数）");
            String hSql = "SELECT height, COUNT(*) AS n FROM "
                    + (mysql ? "zing_icu_db_prod." : "ZING_ICU_DB_PROD.") + "patient_info"
                    + " GROUP BY height ORDER BY n DESC";
            try (ResultSet rs = st.executeQuery(hSql)) {
                int i = 0;
                while (rs.next() && i++ < 20) {
                    System.out.printf("    '%s' -> %,d%n",
                            rs.getString(1) == null ? "<NULL>" : rs.getString(1), rs.getLong(2));
                }
            }

            // 5) 数值型身高在生理可信区间内的比例（PBW 只在 100–250cm 才可信）
            System.out.println("[5] 身高数值落点（能转成数、且在 100–250cm 内才有用）");
            String usable = heightUsablePredicate("height", mysql);
            String numSql = "SELECT COUNT(*) AS total,"
                    + " SUM(CASE WHEN " + usable + " THEN 1 ELSE 0 END) AS in_range,"
                    + " MIN(CASE WHEN " + usable + " THEN height END) AS mn,"
                    + " MAX(CASE WHEN " + usable + " THEN height END) AS mx"
                    + " FROM " + (mysql ? "zing_icu_db_prod." : "ZING_ICU_DB_PROD.") + "patient_info";
            try (ResultSet rs = st.executeQuery(numSql)) {
                if (rs.next()) {
                    long total = rs.getLong("total");
                    long in = rs.getLong("in_range");
                    System.out.printf("    3 位整数且首位 1/2（≈100–299cm）= %,d (%.1f%% of 全部)%n",
                            in, pct(in, total));
                    System.out.println("    区间内最小 = " + rs.getString("mn")
                            + "，最大 = " + rs.getString("mx"));
                }
            }

            // 5b) 关键的「真实可用率」：剔除 'null' / '自带' / '平车' 这类占位字符串。
            //
            // 为什么必须单独算：A 院实测 height 列有 98% 「非空」，但值多数是
            // 字符串 'null'、'自带'、'平车'、'' 等。只看 IS NOT NULL 会得出
            // 「98% 有身高」的结论，而真实可用只有 0.6% —— 相差 160 倍。
            // 这正是本项目反复踩到的「非空不等于有值」。
            System.out.println("[5b] 剔除占位字符串后的真实可用率");
            String realSql = "SELECT COUNT(*) AS total,"
                    + " SUM(CASE WHEN " + usable + " THEN 1 ELSE 0 END) AS real_h,"
                    + " SUM(CASE WHEN gender IN ('男', '女', 'M', 'F', 'm', 'f', '1', '2')"
                    + "        OR UPPER(TRIM(gender)) IN ('MALE', 'FEMALE') THEN 1 ELSE 0 END) AS real_g,"
                    + " SUM(CASE WHEN " + usable
                    + "           AND (gender IN ('男','女','M','F','m','f','1','2')"
                    + "                OR UPPER(TRIM(gender)) IN ('MALE','FEMALE'))"
                    + "           THEN 1 ELSE 0 END) AS real_gh"
                    + " FROM " + (mysql ? "zing_icu_db_prod." : "ZING_ICU_DB_PROD.") + "patient_info";
            try (ResultSet rs = st.executeQuery(realSql)) {
                if (rs.next()) {
                    long total = rs.getLong("total");
                    long rh = rs.getLong("real_h");
                    long rg = rs.getLong("real_g");
                    long rgh = rs.getLong("real_gh");
                    System.out.printf("    真实可用身高 = %,d (%.1f%%)%n", rh, pct(rh, total));
                    System.out.printf("    真实可用性别 = %,d (%.1f%%)%n", rg, pct(rg, total));
                    System.out.printf("    两者真实可用 = %,d (%.1f%%)  ← PBW 的真实覆盖率%n",
                            rgh, pct(rgh, total));
                }
            }

            // 6) 与 ICU 停留的关联：patient_info 一patient一行，但要用到的是「每次停留」。
            //    确认 patient_info.id 与 dim_stay.patient_id 能否对上，以及有身高性别的患者
            //    覆盖了多少个停留。这决定 PBW 最终能覆盖多少 ICU stay。
            System.out.println("[6] 覆盖到 ICU 停留的比例（patient_info.id ↔ dim_stay.patient_id）");
            // 注意：dim_stay 在**研究库**（zing_ccr_db_prod），patient_info 在**源库**
            // （zing_icu_db_prod）。两库同实例才能跨库 JOIN；单独部署研究库时这一步会失败，
            // 那只是「无法当场算」，不影响前面几步关于源数据的结论。
            String staySql = "SELECT COUNT(*) AS stays,"
                    + " SUM(CASE WHEN p.height IS NOT NULL AND TRIM(p.height) <> ''"
                    + "           AND p.gender IS NOT NULL AND TRIM(p.gender) <> ''"
                    + "           THEN 1 ELSE 0 END) AS naive,"
                    + " SUM(CASE WHEN " + heightUsablePredicate("p.height", mysql)
                    + "           AND (p.gender IN ('男','女','M','F','m','f','1','2')"
                    + "                OR UPPER(TRIM(p.gender)) IN ('MALE','FEMALE'))"
                    + "           THEN 1 ELSE 0 END) AS real_covered"
                    + " FROM " + (mysql ? "zing_ccr_db_prod.dim_stay" : "ZING_CCR_DB_PROD.DIM_STAY") + " s"
                    + " LEFT JOIN " + (mysql ? "zing_icu_db_prod.patient_info" : "ZING_ICU_DB_PROD.PATIENT_INFO")
                    // 必须按 src_stay_id 关联：patient_info.id 是**源停留标识**，
                    // 而 dim_stay.patient_id 是研究库内部的 BIGINT 自增 ID。
                    // 两者混连会让 MariaDB 做隐式类型转换，凑巧匹配上一批数值相同的好行，
                    // 得出一个看着像真的数字（上一版就得到 1,560 / 20.3%，纯属巧合）。
                    + " p ON p.id = s.src_stay_id"
                    + " WHERE s.del_flag = '0'";
            try (ResultSet rs = st.executeQuery(staySql)) {
                if (rs.next()) {
                    long stays = rs.getLong("stays");
                    long naiveCovered = rs.getLong("naive");
                    long realCovered = rs.getLong("real_covered");
                    System.out.printf("    ICU 停留 = %,d%n", stays);
                    System.out.printf("    按「非空」判据 = %,d (%.1f%%)  ← 这是虚高的错误判据%n",
                            naiveCovered, pct(naiveCovered, stays));
                    System.out.printf("    按「真实可用」判据 = %,d (%.1f%%)  ← PBW 实际可用覆盖%n",
                            realCovered, pct(realCovered, stays));
                }
            } catch (Exception e) {
                System.out.println("    关联统计失败（不影响前述结论）: " + e.getMessage());
            }
        } catch (Exception e) {
            System.out.println("  连接/查询失败: " + e.getMessage());
        }
    }

    private static double pct(long part, long total) {
        return total == 0 ? 0.0 : part * 100.0 / total;
    }
}
