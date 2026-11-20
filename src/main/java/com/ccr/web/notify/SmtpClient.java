package com.ccr.web.notify;

import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * 最小 SMTP 客户端：只用 JDK 的 {@link Socket}，不引任何邮件库。
 *
 * <p><b>【为什么手写而不用 JavaMail / Jakarta Mail】</b>
 * 本平台是内网离线交付，部署包里不允许出现「需要联网取」的依赖 ——
 * 而 {@code jakarta.mail} 不在现有 pom 里，加它就要新增两个 jar
 * （mail + activation）并重跑一次现场打包核对。本通道要发的邮件只有一种形态：
 * <b>纯文本、单收件人、UTF-8 正文</b>。为这一种形态引一整套 MIME 实现，
 * 换来的是更大的打包面、更多的类冲突可能，以及一份没人会读的配置项清单。
 *
 * <p>代价必须说清：本实现<b>只覆盖 RFC 5321 的一个最小子集</b> ——
 * {@code EHLO/HELO}、{@code AUTH LOGIN}、{@code MAIL FROM}、{@code RCPT TO}、
 * {@code DATA}、{@code QUIT}。没有 STARTTLS，没有管道化（PIPELINING），
 * 没有 8BITMIME 协商，没有 DKIM 签名，没有退信解析。
 *
 * <p><b>【明确不支持 STARTTLS，这是设计取舍不是遗漏】</b>
 * STARTTLS 需要在明文连接中途升级，升级失败时还要决定「继续明文发」还是
 * 「中止」——而「继续明文发」会把账号口令以 base64 明文送出去（base64 不是加密）。
 * 医院内网的中继常见三种形态：纯明文 25、隐式 TLS 465、强制 STARTTLS 587。
 * 前两种本类直接支持；<b>第三种请在 SMTP 中继上开一个隐式 TLS 端口</b>，
 * 或改用带 STARTTLS 的转发程序 —— 不要试图在这里加一个「升级失败就降级」的分支。
 * 这类降级分支平时看不出来，出事时正好把凭证明文交给了中间人。
 *
 * <p><b>【为什么正文用 8bit 而不是 base64】</b>
 * base64 会让正文里不可能出现行首的点，于是「点转义」这条实现就永远不会被执行、
 * 也就永远不会被验证 —— 而它恰恰是 SMTP 里最容易写错、写错后后果最诡异的一条：
 * 行首单独一个 {@code .} 会被对端当成 DATA 结束标记，<b>后半封信直接消失，
 * 而服务器返回 250（"已接收"）</b>。保持 8bit 明文正文，这条路径才在每次发信时
 * 真的走一遍，也才能被单测用真 socket 断言。
 */
final class SmtpClient {

    /** 连不上/读超时的默认值。与 {@code job_notify_channel.timeout_ms} 的默认一致 */
    static final int DEFAULT_TIMEOUT_MS = 10000;

    /** 明文 SMTP 默认端口 */
    static final int PLAIN_PORT = 25;

    /** 隐式 TLS 默认端口 */
    static final int TLS_PORT = 465;

    private SmtpClient() {
    }

    /**
     * 一次发信所需的全部参数。
     *
     * @param implicitTls {@code true}=连上就 TLS（465）；{@code false}=明文（25）。
     *                    <b>没有第三种</b>：STARTTLS 不支持，见类注释
     * @param username    为空则不发 AUTH（很多院内中继按来源 IP 放行）
     */
    record Config(String host, int port, boolean implicitTls, String username, String password,
                  String from, String heloName, int timeoutMs) {

        int resolvedPort() {
            if (port > 0) {
                return port;
            }
            return implicitTls ? TLS_PORT : PLAIN_PORT;
        }

        String describe() {
            return (implicitTls ? "smtps://" : "smtp://") + host + ":" + resolvedPort();
        }
    }

    /** 一封信。只有纯文本：本通道不发 HTML、不发附件 */
    record Message(String to, String subject, String body) {
    }

    /**
     * SMTP 层面的失败（对端回了非预期码）。
     *
     * <p>带上响应码与首行原文：{@code send_detail} 里只写「失败」的话，
     * 运维拿不到任何线索；而 {@code 550 5.1.1 User unknown} 与
     * {@code 554 5.7.1 Relay access denied} 指向两件完全不同的事
     * （前者是收件人不存在，后者是服务器不让本机转发）。
     */
    static final class SmtpException extends Exception {
        private final int code;
        private final String reply;

        SmtpException(String stage, int code, String reply) {
            super(stage + " 失败：SMTP " + code + " " + reply);
            this.code = code;
            this.reply = reply;
        }

        int code() {
            return code;
        }

        String reply() {
            return reply;
        }
    }

    // ================================================================
    // 发信
    // ================================================================

    /**
     * 建立连接、跑完一轮会话、退出。
     *
     * <p><b>不做重试</b>：SMTP 的失败绝大多数不是瞬时抖动（账号错、收件人不存在、
     * 中继不放行），重试只会让一封本来该 FAILED 的信变成三条 FAILED 记录，
     * 而明细一模一样。要重试由上层按业务决定。
     */
    static void send(Config cfg, Message msg) throws SmtpException, IOException {
        // 隐式 TLS 直接建一个未连接的 SSLSocket 再 connect：
        // 比先建明文 socket 再包一层少一个中间对象，也不会出现
        // 「包了但忘了握手，明文跑完整轮会话」这种失效
        Socket socket = cfg.implicitTls()
                ? SSLSocketFactory.getDefault().createSocket()
                : new Socket();
        try {
            socket.connect(new InetSocketAddress(cfg.host(), cfg.resolvedPort()),
                    cfg.timeoutMs());
            socket.setSoTimeout(cfg.timeoutMs());
            session(socket, cfg, msg);
        } finally {
            closeQuietly(socket);
        }
    }

    private static void session(Socket socket, Config cfg, Message msg)
            throws SmtpException, IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(
                socket.getInputStream(), StandardCharsets.US_ASCII));
        OutputStream out = socket.getOutputStream();

        // ① 服务端问候。220 才继续；421 是「服务不可用，请稍后再试」
        expect(readReply(in), "连接问候", 220);

        // ② EHLO 拿扩展列表；老服务器只认 HELO，故 500/502 时降级一次。
        //    这是本类唯一允许的降级分支 —— 它降的是命令名，不是加密。
        out.write(cmd("EHLO " + cfg.heloName()));
        Reply ehlo = readReply(in);
        if (ehlo.code() != 250) {
            out.write(cmd("HELO " + cfg.heloName()));
            expect(readReply(in), "HELO", 250);
        }

        // ③ AUTH LOGIN：三行 base64（命令、用户名、口令），不是一行
        if (cfg.username() != null && !cfg.username().isBlank()) {
            out.write(cmd("AUTH LOGIN"));
            expect(readReply(in), "AUTH LOGIN", 334);
            out.write(cmd(b64(cfg.username())));
            expect(readReply(in), "AUTH 用户名", 334);
            out.write(cmd(b64(cfg.password() == null ? "" : cfg.password())));
            expect(readReply(in), "AUTH 口令", 235);
        }

        // ④ 信封
        out.write(cmd("MAIL FROM:<" + cfg.from() + ">"));
        expect(readReply(in), "MAIL FROM", 250);

        out.write(cmd("RCPT TO:<" + sanitize(msg.to()) + ">"));
        // 251 = 用户不在本地、将被转发，同样算接受
        expect(readReply(in), "RCPT TO", 250, 251);

        // ⑤ 正文
        out.write(cmd("DATA"));
        expect(readReply(in), "DATA", 354);

        String data = buildData(cfg, msg);
        out.write(dotStuff(data).getBytes(StandardCharsets.UTF_8));
        // 结束标记：单独一行一个点。前面那个 CRLF 由 buildData 保证
        out.write(".\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        expect(readReply(in), "正文投递", 250);

        // ⑥ 退出。QUIT 之后的 221 读不到不算失败：
        //    信已经进了队列，此时对端异常断连不该让整次投递被判失败
        out.write(cmd("QUIT"));
        out.flush();
    }

    // ================================================================
    // 报文构造
    // ================================================================

    /**
     * 拼出 DATA 段的完整内容（含头），以 {@code \r\n} 结尾。
     *
     * <p>头字段顺序固定、每行以 {@code \r\n} 结束：SMTP 只认 CRLF，
     * 用 {@code \n} 的话部分中继会把它当成头的一部分，症状是
     * 「主题里带了一串奇怪的东西」或「正文整体变成一行」。
     */
    static String buildData(Config cfg, Message msg) {
        String from = sanitize(cfg.from());
        String to = sanitize(msg.to());
        String subject = sanitize(msg.subject());
        String domain = domainOf(from);
        StringBuilder sb = new StringBuilder(512);
        sb.append("From: ").append(from).append("\r\n");
        sb.append("To: ").append(to).append("\r\n");
        sb.append("Subject: ").append(encodeHeader(subject)).append("\r\n");
        sb.append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME
                .format(ZonedDateTime.now(ZoneId.systemDefault()))).append("\r\n");
        sb.append("Message-ID: <").append(System.currentTimeMillis()).append('.')
                .append(Integer.toHexString(System.identityHashCode(msg))).append('@')
                .append(domain).append(">\r\n");
        sb.append("MIME-Version: 1.0\r\n");
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n");
        sb.append("Content-Transfer-Encoding: 8bit\r\n");
        sb.append("\r\n");
        sb.append(toCrlf(msg.body() == null ? "" : msg.body()));
        if (!sb.toString().endsWith("\r\n")) {
            sb.append("\r\n");
        }
        return sb.toString();
    }

    /**
     * 行首点转义（RFC 5321 §4.5.2）。
     *
     * <p><b>为什么不转义会出事：</b>正文里有一行只写了 {@code .}（比如一句
     * 「见上。」下一行写了个单独的点分隔），对端会在那里就认为 DATA 结束，
     * 剩下的内容被当成 SMTP 命令逐行执行 —— 而它会返回 250，
     * 于是系统记录「已发送」，收件人只收到半封信。
     */
    static String dotStuff(String data) {
        if (data == null || data.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(data.length() + 16);
        boolean lineStart = true;
        for (int i = 0; i < data.length(); i++) {
            char ch = data.charAt(i);
            if (lineStart && ch == '.') {
                sb.append('.');
            }
            sb.append(ch);
            lineStart = ch == '\n';
        }
        return sb.toString();
    }

    /**
     * 主题头编码。纯 ASCII 原样发（可读性最好），含非 ASCII 用 RFC 2047。
     *
     * <p>不编码中文主题的后果不是乱码而是<b>直接违反协议</b>：
     * 头字段只允许 US-ASCII，部分中继会拒收（{@code 500 Line too long} 或
     * {@code 554 5.6.0} 之类看不出原因的错误）。
     */
    static String encodeHeader(String subject) {
        String s = subject == null ? "" : subject;
        boolean ascii = true;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7E) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            return s;
        }
        return "=?UTF-8?B?" + Base64.getEncoder()
                .encodeToString(s.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    /** 统一成 CRLF：正文里可能带裸 {@code \n}（数据库里的换行就是） */
    static String toCrlf(String text) {
        String s = text.replace("\r\n", "\n").replace('\r', '\n');
        return s.replace("\n", "\r\n");
    }

    /**
     * 头字段净化：<b>只取第一行</b>。
     *
     * <p><b>为什么必须换行就截断，而不是把换行删掉：</b>删掉换行会让
     * {@code "a@b.example\r\nBcc: evil@x.example"} 变成
     * {@code "a@b.exampleBcc: evil@x.example"} —— 一个看起来像地址、
     * 实际是垃圾串的东西，而它已经不该再往协议里送。
     * 截断的语义明确得多：一个头字段就是一行，第二行不存在。
     *
     * <p>真正的头注入是「收件人后面再塞一个 Bcc 头」。SMTP 层能做的只有这一道，
     * 业务层的地址格式校验才是主防线 —— 但一道都不能省。
     */
    static String sanitize(String v) {
        if (v == null) {
            return "";
        }
        int cut = v.length();
        int cr = v.indexOf('\r');
        if (cr >= 0) {
            cut = Math.min(cut, cr);
        }
        int lf = v.indexOf('\n');
        if (lf >= 0) {
            cut = Math.min(cut, lf);
        }
        return v.substring(0, cut).trim();
    }

    // ================================================================
    // 会话细节
    // ================================================================

    /** 一条应答：三位码 + 全部文本行（多行应答用 {@code 250-} 续行） */
    record Reply(int code, List<String> lines) {

        String first() {
            return lines.isEmpty() ? "" : lines.get(0);
        }
    }

    static Reply readReply(BufferedReader in) throws IOException {
        String line = in.readLine();
        if (line == null) {
            throw new IOException("对端在应答前关闭了连接（SMTP 会话中断）");
        }
        List<String> lines = new ArrayList<>();
        lines.add(line);
        // 续行判据是第 4 个字符为 '-'；只有 3 位数字时到此为止
        while (line.length() >= 4 && line.charAt(3) == '-') {
            String next = in.readLine();
            if (next == null) {
                throw new IOException("多行应答未结束，对端已断开");
            }
            lines.add(next);
            line = next;
        }
        int code;
        try {
            code = Integer.parseInt(line.substring(0, Math.min(3, line.length())));
        } catch (NumberFormatException e) {
            throw new IOException("无法解析 SMTP 应答：" + line);
        }
        return new Reply(code, lines);
    }

    private static void expect(Reply reply, String stage, int... codes) throws SmtpException {
        for (int c : codes) {
            if (reply.code() == c) {
                return;
            }
        }
        throw new SmtpException(stage, reply.code(), reply.first());
    }

    private static byte[] cmd(String line) {
        return (line + "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static String b64(String v) {
        return Base64.getEncoder().encodeToString(v.getBytes(StandardCharsets.UTF_8));
    }

    private static String domainOf(String from) {
        int at = from.lastIndexOf('@');
        String d = at >= 0 ? from.substring(at + 1) : "localhost";
        return d.isBlank() ? "localhost" : d.toLowerCase(Locale.ROOT);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignore) {
            // 关闭失败没有补救动作，也不该盖掉真正的失败原因
        }
    }
}
