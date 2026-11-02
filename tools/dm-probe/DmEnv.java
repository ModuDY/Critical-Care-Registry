import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * 探针连接参数统一入口。
 *
 * <p>源码里绝不硬编码院内地址与口令。原因不是洁癖：本仓库要推送到 GitHub，
 * 一旦凭据进入提交历史，即使后来删掉文件，历史里仍然能翻出来，只能改写历史才能清除。
 *
 * <p>取值优先级：JVM 参数（-Ddm.url=...） &gt; 环境变量 &gt; dm-probe.local.properties（已 gitignore）。
 *
 * <p><b>生产库闸门：</b>本类默认<b>拒绝</b>连接院内生产库，必须显式放行。
 * 起因是一次真实误伤——探针在 A 院把「研究库」和「业务库」当成两个实例，
 * 实际同一个 MariaDB 上，一次 156 万行装载直接把负载压到临床科室。
 * 事后判断「哪些探针会写生产」靠自觉不可靠：{@code DmEnv} 是所有探针的唯一入口，
 * 闸门放这里才拦得住新增的探针。
 *
 * <p>放行方式（缺一不可省略）：
 * <pre>
 *   java -Dallow.prod=true -cp ... SomeProbe A
 *   或 set CCR_ALLOW_PROD=1
 * </pre>
 * 连本机副本（{@code localhost / 127.0.0.1}）不需要放行——那不是生产库。
 */
public final class DmEnv {

    private static final Properties LOCAL = load();

    /** 显式放行开关：JVM 参数名 */
    private static final String ALLOW_PROD_PROP = "allow.prod";

    /** 显式放行开关：环境变量名 */
    private static final String ALLOW_PROD_ENV = "CCR_ALLOW_PROD";

    private static Properties load() {
        Properties p = new Properties();
        // 相对当前工作目录，即 tools/dm-probe 下
        Path f = Paths.get("dm-probe.local.properties");
        if (Files.exists(f)) {
            try (InputStream in = Files.newInputStream(f)) {
                p.load(in);
            } catch (IOException e) {
                // 读不到不致命：真正缺参数时会在 get() 里给出明确报错
            }
        }
        return p;
    }

    private static String get(String key) {
        String v = System.getProperty(key);
        if (v != null && !v.isBlank()) {
            return v;
        }
        v = System.getenv(key.replace('.', '_').toUpperCase());
        if (v != null && !v.isBlank()) {
            return v;
        }
        v = LOCAL.getProperty(key);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException(
                    "缺少连接参数 " + key + "。请设置环境变量 "
                    + key.replace('.', '_').toUpperCase()
                    + "，或在 tools/dm-probe/dm-probe.local.properties 中配置（参考 .example 文件）");
        }
        return v;
    }

    /**
     * 取连接串，并过生产库闸门。
     *
     * @param key 配置键名，用于报错时指明是哪一项被拦下
     */
    private static String prodUrl(String key) {
        String url = get(key);
        if (isLocal(url) || isAllowed()) {
            return url;
        }
        throw new IllegalStateException(
                "拒绝连接院内生产库：" + key + " 指向非本机实例。\n"
                + "  这是刻意的保护，不是配置错误。历史教训：探针曾把 A 院 156 万行装载\n"
                + "  压在生产实例上，影响了临床科室正常工作。\n"
                + "  若确实需要（已协调院方、且确认在夜间窗口），显式放行：\n"
                + "      java -Dallow.prod=true -cp ... <Probe>\n"
                + "    或设环境变量 CCR_ALLOW_PROD=1\n"
                + "  更推荐的做法：先拿研究子集副本恢复到本机，改 " + key
                + " 指向 localhost——那样可以自由重跑而不打扰院方。");
    }

    /** 本机副本/容器内实例，不算生产库 */
    private static boolean isLocal(String url) {
        String u = url.toLowerCase();
        return u.contains("localhost") || u.contains("127.0.0.1") || u.contains("0.0.0.0")
                // 容器网段与 Docker 服务名，通常是我们自己起的副本
                || u.contains("host.docker.internal") || u.contains(":3306/tcp");
    }

    /** 是否已显式放行生产库 */
    private static boolean isAllowed() {
        String prop = System.getProperty(ALLOW_PROD_PROP);
        if (prop != null && !prop.isBlank()) {
            return "true".equalsIgnoreCase(prop.trim()) || "1".equals(prop.trim());
        }
        String env = System.getenv(ALLOW_PROD_ENV);
        return env != null && !env.isBlank()
                && ("1".equals(env.trim()) || "true".equalsIgnoreCase(env.trim()));
    }

    /** 达梦（ICU / 医生库）连接串 */
    public static String dmUrl()  { return prodUrl("dm.url"); }
    public static String dmUser() { return get("dm.user"); }
    public static String dmPwd()  { return get("dm.pwd"); }

    /** MariaDB（A 院）连接串 */
    public static String myUrl()  { return prodUrl("my.url"); }
    public static String myUser() { return get("my.user"); }
    public static String myPwd()  { return get("my.pwd"); }

    private DmEnv() { }
}
