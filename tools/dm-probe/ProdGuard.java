import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * 手工工具的「业务时段保护」——防止再次跑挂科室系统。
 *
 * <p><b>为什么必须加这一道：</b>生产调度器本身有夜间窗口闸门
 * （{@code EtlScheduler} 在窗口外直接 {@code skip}），但
 * <b>手工工具绕过了它</b>：{@code java ObsOnly A full-20261101} 想跑就跑，
 * 于是全量装载在业务时段启动了数小时。院方实例
 * {@code innodb_buffer_pool_size} 仅 128MB，而 {@code fact_observation}
 * 已数百 MB、{@code stg_observe_module_item_record} 4.6GB，
 * 持续写入把 IO 占满，直接影响到科室使用。
 *
 * <p>本类是所有手工装载/抽取工具的必经闸门，规则：
 * <ul>
 *   <li>业务时段（08:00–20:00）一律拒绝启动；</li>
 *   <li>夜间运行仍需显式加 {@code --yes} 确认，防止「忘了这是生产库」；</li>
 *   <li>拒绝时打印明确的原因与放行方式，而不是静默退出。</li>
 * </ul>
 *
 * <p><b>为什么不用环境变量放行：</b>环境变量一次设置就会长期生效，
 * 下次忘了取消就再也没有护栏。命令行参数是「这一次」的确认，
 * 每次都得重新表明意图。
 */
public final class ProdGuard {

    /** 业务时段：这段时间内禁止任何批量连库操作 */
    private static final LocalTime BUSINESS_START = LocalTime.of(8, 0);
    private static final LocalTime BUSINESS_END = LocalTime.of(20, 0);

    /**
     * 真正实现了 {@code --limit} 的工具白名单。
     *
     * <p><b>为什么必须逐个点名，而不是「有 --limit 就放行」：</b>
     * 若按参数判断，任何人给 {@code LabOnly} 加上 {@code --limit 1}
     * 就能在白天跑全量——那个工具根本不认这个参数，会静默忽略并照跑不误。
     * 护栏必须知道「谁真的会只跑一小块」，否则它就成了一个可被随手绕过的形式。
     *
     * <p>新增支持样本模式的工具时，同时改这里与
     * {@code ProdGuardCoverageTest} 的白名单用例，两处都改才算接上。
     */
    private static final java.util.Set<String> SAMPLE_CAPABLE = java.util.Set.of("ObsOnly");

    private ProdGuard() {
    }

    /**
     * 校验是否可以开始批量操作；不满足条件直接终止进程。
     *
     * @param tool  工具名，用于提示
     * @param args  命令行参数，检查是否含 {@code --yes}
     * @param heavy 是否为重度操作（全量装载/千万级表扫描）。
     *              轻度只读探针（带 LIMIT 的单表查询）允许白天跑，
     *              重度一律要求夜间窗口。
     * @return {@code true} 表示放行（当前实现只会返回 true 或直接退出）
     */
    public static boolean check(String tool, String[] args, boolean heavy) {
        boolean confirmed = false;
        for (String a : args) {
            if ("--yes".equals(a)) {
                confirmed = true;
            }
        }
        // 样本模式（--limit N，N>0）不算重度：它只处理 N 块（每块 2 万行、实测约 8 秒），
        // 不写检查点、不清理旧数据、不做全表 COUNT(*)，对源库的压力与一次普通页面查询同级。
        //
        // 【为什么必须把它从「业务时段一律拒绝」里摘出来】
        // 上一版护栏把样本模式一起拒了，而拒绝提示里又写着「白天验证请用 --limit」——
        // 于是白天永远无法验证代码，只能等到夜里，人就会去想办法绕过护栏。
        // 护栏的正确形态是「拦危险动作」而不是「拦所有动作」：
        // 留一条白天可走的小样本通道，人才不会去撬锁。
        boolean sample = isSampleMode(tool, args);

        LocalDateTime now = LocalDateTime.now();
        LocalTime t = now.toLocalTime();
        boolean inBusiness = !t.isBefore(BUSINESS_START) && t.isBefore(BUSINESS_END);

        if (heavy && inBusiness && !sample) {
            reject(tool, now, "现在是业务时段（" + BUSINESS_START.format(HHMM)
                    + "–" + BUSINESS_END.format(HHMM) + "），批量连库会拖慢科室业务系统");
        }
        if (heavy && !confirmed) {
            reject(tool, now, "重度操作需要显式确认（防止在错误的库上跑全量）");
        }
        if (heavy) {
            System.out.println("[ProdGuard] " + tool + " 已确认，开始执行（"
                    + now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "）"
                    + (sample ? "——样本模式，结果不能当作该批次装载完成的依据" : ""));
        }
        return true;
    }

    /**
     * 是否样本模式：工具在白名单里，且命令行有 {@code --limit N} 且 N 为正整数。
     *
     * <p>参数非法（缺值、非数字、<=0）时<b>判为不是样本模式</b>——
     * 让它继续走重度流程被拒，而不是把写错的参数当成「安全的样本模式」放行。
     */
    private static boolean isSampleMode(String tool, String[] args) {
        if (!SAMPLE_CAPABLE.contains(tool)) {
            return false;
        }
        for (int i = 0; i < args.length - 1; i++) {
            if (!"--limit".equals(args[i])) {
                continue;
            }
            try {
                return Integer.parseInt(args[i + 1]) > 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private static void reject(String tool, LocalDateTime now, String reason) {
        System.out.println();
        System.out.println("========================================================");
        System.out.println(" 拒绝启动：" + tool);
        System.out.println(" 原因：" + reason);
        System.out.println(" 当前时间：" + now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        System.out.println();
        System.out.println(" 本项目已确认过一次事故：全量装载在业务时段跑，");
        System.out.println(" 把院方 128MB buffer pool 的实例 IO 占满，影响科室使用。");
        System.out.println();
        System.out.println(" 正确做法：安排在 20:00–08:00 之间，并加 --yes 确认：");
        System.out.println("   java " + tool + " ... --yes");
        System.out.println();
        // 样本模式的提示只对白名单里的工具显示。
        // 【为什么必须分开】RevOnly 这类工具<b>故意不实现</b> --limit：
        // 它的幂等靠「按批先清空再插入」，只跑一部分会先删掉整批再补回一小块，
        // 数据静默变少而对账照样平衡。对它们说「用 --limit」等于教人去踩那个坑。
        if (SAMPLE_CAPABLE.contains(tool)) {
            System.out.println(" 若确需在白天验证代码，用样本模式（不走全量、不写检查点）：");
            System.out.println("   java " + tool + " <side> <batch> --limit 1 --yes");
            System.out.println("   --limit N 表示只处理 N 块（每块 2 万行，约几十秒），");
            System.out.println("   结果只用于验证映射与对账，不能当作该批次装载完成的依据。");
        } else {
            System.out.println(" 本工具没有样本模式（" + tool + " 不在白名单内）：");
            System.out.println("   它的幂等依赖「按批先清空再插入」，只跑一部分会让数据静默变少，");
            System.out.println("   而对账照样平衡。白天要验证，请改用只读 SQL 抽查。");
        }
        System.out.println("========================================================");
        System.exit(2);
    }
}
