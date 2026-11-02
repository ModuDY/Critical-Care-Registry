/**
 * DmEnv 生产库闸门的冒烟检查。
 *
 * <p>刻意<b>不发任何 SQL</p>：只问「这个连接串会不会被放行」。
 * 这样在任何环境下都能跑，包括闸门本身应该拦住的那个环境。
 *
 * <p>用法：
 * <pre>
 *   java -cp ... ProdGateSmoke my.url     # 查 A 院侧连接串
 *   java -cp ... ProdGateSmoke dm.url     # 查 B 院侧连接串
 * </pre>
 * 期望：默认输出 {@code BLOCKED}；加 {@code -Dallow.prod=true} 后输出 {@code PASS}。
 */
public class ProdGateSmoke {

    public static void main(String[] args) {
        String key = args.length > 0 ? args[0] : "my.url";
        try {
            String url = "my.url".equals(key) ? DmEnv.myUrl() : DmEnv.dmUrl();
            System.out.println("PASS  " + key + " 已放行 -> " + mask(url));
        } catch (IllegalStateException e) {
            // 只取首行：完整说明是多行的，冒烟检查不必刷屏
            System.out.println("BLOCKED  " + e.getMessage().split("\n")[0]);
        }
    }

    /** 隐去口令，只留协议与主机，便于贴到日志里 */
    private static String mask(String url) {
        return url.replaceAll("(password=)[^;&]*", "$1***");
    }
}
