import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.stats.pack.PackConsistencyChecker;

/**
 * 用<b>生产代码</b>把刚建好的数据集读回来，确认出包侧真拿得到快照批次。
 *
 * <p>只调 {@link PackConsistencyChecker#requireDataset}——它只需要 registry 与库名，
 * 其余六个依赖传 null 即可。这比启应用轻，但走的是与出包完全相同的那条查询
 * 和同一个 {@code snapshotBatch()} 降级逻辑。
 */
public class FetchDatasetMeta {

    public static void main(String[] args) {
        // 输出走 stderr 并逐行 flush：Hikari 建池后 logback 会接管 stdout，
        // 与 System.out 的缓冲交错，实测尾部几行会丢——而丢的恰好是结论
        try {
            DataSourceProperties props = new DataSourceProperties();
            props.getResearch().setUrl(DmEnv.myUrl());
            props.getResearch().setUsername(DmEnv.myUser());
            props.getResearch().setPassword(DmEnv.myPwd());

            PackConsistencyChecker checker = new PackConsistencyChecker(
                    new DataSourceRegistry(props), props,
                    null, null, null, null, null);

            for (String code : new String[]{"DS-20261109-001", "DS-20261107-001"}) {
                say("=== " + code);
                try {
                    say("  " + checker.requireDataset(code));
                } catch (RuntimeException e) {
                    say("  拒绝：" + e.getMessage());
                }
            }
        } catch (Throwable t) {
            // 类加载层面的缺失（NoClassDefFoundError）不是 RuntimeException，
            // 不显式接住就会在重定向输出里表现成「程序什么都没说就退出了」
            t.printStackTrace();
        }
        System.err.flush();
        System.out.flush();
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}
