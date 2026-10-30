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
 */
public final class DmEnv {

    private static final Properties LOCAL = load();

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

    /** 达梦（ICU / 医生库）连接串 */
    public static String dmUrl()  { return get("dm.url"); }
    public static String dmUser() { return get("dm.user"); }
    public static String dmPwd()  { return get("dm.pwd"); }

    /** MariaDB（A 院）连接串 */
    public static String myUrl()  { return get("my.url"); }
    public static String myUser() { return get("my.user"); }
    public static String myPwd()  { return get("my.pwd"); }

    private DmEnv() { }
}
