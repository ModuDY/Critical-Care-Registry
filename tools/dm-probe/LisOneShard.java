import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMappings;

/**
 * 只抽 LIS 的<b>一片</b>，批号带正确的分片后缀。
 *
 * <p><b>为什么不直接用 LisFullLoad：</b>它一次调用跑完三片，单片 140 万行的
 * {@code INSERT ... SELECT} 在 A 院实例上要 20+ 分钟，实测连续两次都在中途
 * {@code Socket error}——而且失败时「先清理本批」已经执行，<b>把上一轮成功的
 * 140 万行删掉了一半</b>（140.4 万 → 72.4 万）。全跑失败一次就破坏一次已有数据。
 *
 * <p>所以：单片、独立运行、独立成功/失败。某片失败不影响另外两片，
 * 重跑也只重做该片。
 *
 * <p><b>关键：批号要显式带 {@code @s<i>} 后缀。</b>
 * {@code StgExtractor} 在分片映射下会自动加后缀，但本工具传的是
 * 「只含一片的映射」，{@code shardIndex} 会恒为 0，若不手工指定后缀，
 * 三片会全落在 {@code @s0} 上互相覆盖——这正是之前踩过的坑。
 *
 * <p>用法：{@code java LisOneShard <A|B> <0|1|2> [batch]}
 */
public class LisOneShard {

    public static void main(String[] args) throws Exception {
        // 生产库护栏：LIS 单片抽取也是重度操作（单片可达百万行），
        // 业务时段拒绝启动（详见 ProdGuard）
        ProdGuard.check("LisOneShard", args, true);
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        int shard = args.length > 1 ? Integer.parseInt(args[1]) : 0;
        String baseBatch = args.length > 2 ? args[2] : "lis-verify-20261101";
        boolean mysql = "A".equals(side);

        var codes = mysql ? StgMappings.LIS_SOFA_CODES : StgMappings.LIS_SOFA_CODES_B;
        if (shard < 0 || shard >= codes.size()) {
            throw new IllegalArgumentException("分片序号超出范围: " + shard + "，共 " + codes.size() + " 片");
        }
        String code = codes.get(shard);
        // 只保留这一片：传单元素列表给 lis()
        //
        // 【批号不能手工加 @s2】踩过的坑：
        // StgExtractor 用「分片映射里该元素的下标」作为 shardIndex。
        // 传单元素列表时下标恒为 0，于是批号会被它加一层 @s0。
        // 若这里先手工拼成 `base@s2`，最终落库的是 `base@s2@s0`——
        // 而 FactLabLoader 的 baseBatch() 只截到第一个 '@'（得 `base`），
        // 拼出的匹配条件 `base` 与 `base@s_` 都匹配不到 `base@s2@s0`，
        // 于是肌酐整片数据虽然抽进来了、却永远装不进 fact_lab。
        // 正确做法：一律只传基础批号，分片后缀交给 StgExtractor 统一生成。
        String batch = baseBatch;

        DataSourceProperties p = props(side, mysql);
        DataSourceRegistry reg = new DataSourceRegistry(p);
        StgExtractor ex = StgExtractor.from(p, reg);

        System.out.println("side=" + side + " 分片=" + shard + " 编码=" + code + " 批号=" + batch);
        long t0 = System.currentTimeMillis();
        try {
            Reconciliation rec = ex.extract(new EtlTask(1L,
                            "etl_stg_patient_info_lis_item", batch,
                            EtlTaskStatus.RUNNING, "lis", null, 1, null),
                    StgMappings.lis(java.util.List.of(code)));
            long sec = (System.currentTimeMillis() - t0) / 1000;
            System.out.println((rec.balanced() ? "✅" : "❌")
                    + " 源=" + rec.sourceValidCount() + " 入仓=" + rec.loadedCount()
                    + " 过滤=" + rec.filteredCount() + " 隔离=" + rec.quarantinedCount()
                    + "  " + sec + " s");
            System.out.println(rec.describeImbalance());
        } catch (Exception e) {
            long sec = (System.currentTimeMillis() - t0) / 1000;
            System.out.println("❌ " + sec + " s  " + e);
        } finally {
            reg.close();
        }
    }

    private static DataSourceProperties props(String side, boolean mysql) {
        DataSourceProperties p = new DataSourceProperties();
        p.getIcu().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getIcu().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getIcu().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        p.getIcu().setSchema("zing_icu_db_prod");
        p.getIcu().setLisSofaCodes(mysql
                ? StgMappings.LIS_SOFA_CODES : StgMappings.LIS_SOFA_CODES_B);
        p.getResearch().setUrl(mysql ? DmEnv.myUrl() : DmEnv.dmUrl());
        p.getResearch().setUsername(mysql ? DmEnv.myUser() : DmEnv.dmUser());
        p.getResearch().setPassword(mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
        return p;
    }
}
