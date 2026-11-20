package com.ccr.web.notify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SMTP 客户端的协议级验证：<b>真起一个 socket 服务器，真跑一轮会话</b>。
 *
 * <p><b>【为什么不能 mock】</b>本通道要保证的四件事 —— 命令顺序、
 * {@code AUTH LOGIN} 的 base64 编码、正文行首点转义、CRLF 结尾 ——
 * 全都是「线路上到底长什么样」的问题。mock 一个 {@code Socket} 只能验证
 * 「我们调了 write」，验证不了写出去的内容对不对；而这几条恰恰是写错之后
 * 本地看不出来、只有对端会抱怨（或更糟：完全不抱怨，只是少半封信）的。
 *
 * <p>故本类用 {@link ServerSocket} 绑 <b>0 号端口</b>（由内核分配空端口，
 * 不会与现场 25/465 冲突），进程内起一个只跑一遍会话的假服务器。
 *
 * <p><b>【边界说明】</b>这里验证的是本客户端的报文格式，<b>不等于</b>验证了
 * 某个真实 SMTP 中继能收 —— 真实中继还会校验发件域、SPF、大小上限与退信策略。
 * 真发现场联调时需要另跑一次 {@code dry_run=0} 到院内中继。
 */
class SmtpClientTest {

    // ---------------------------------------------------------------
    // 假 SMTP 服务器
    // ---------------------------------------------------------------

    /**
     * 只跑一遍会话的假服务器。
     *
     * <p>按收到的命令应答，并把<b>收到的每一行原文</b>记进 {@link #commands}、
     * 把 DATA 段的<b>原始字节</b>（含结尾的 {@code \r\n.\r\n}）记进 {@link #rawData}。
     * 用原始字节而不是 {@code readLine()}：后者会把 CRLF 吃掉，
     * 而「正文必须以 CRLF 结束」正是要断言的东西之一。
     */
    private static final class FakeSmtp implements AutoCloseable {
        final ServerSocket server;
        final List<String> commands = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<String> rawData = new AtomicReference<>("");
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final boolean authRequired;
        Thread thread;
        volatile boolean accepted;

        FakeSmtp(boolean authRequired) throws IOException {
            this.authRequired = authRequired;
            this.server = new ServerSocket(0);
            this.thread = new Thread(this::serve, "fake-smtp");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve() {
            try (Socket s = server.accept(); InputStream in = s.getInputStream();
                 OutputStream out = s.getOutputStream()) {
                accepted = true;
                out.write("220 fake.test ESMTP ready\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                // AUTH LOGIN 之后还有两行「裸 base64」，它们不是命令名，
                // 必须用状态机分开处理 —— 否则假服务器会回 500，
                // 而测试就会变成「验证了我们自己的错误」
                int authStep = 0;
                while (true) {
                    String line = readLine(in);
                    if (line == null) {
                        break;
                    }
                    commands.add(line);
                    String upper = line.toUpperCase();
                    if (authStep == 1) {
                        out.write("334 UGFzc3dvcmQ6\r\n".getBytes(StandardCharsets.US_ASCII));
                        authStep = 2;
                    } else if (authStep == 2) {
                        out.write("235 2.7.0 Accepted\r\n".getBytes(StandardCharsets.US_ASCII));
                        authStep = 0;
                    } else if (upper.startsWith("EHLO")) {
                        // 多行应答：续行用 '250-'，最后一行用 '250 '
                        out.write(("250-fake.test\r\n"
                                + "250-AUTH LOGIN\r\n"
                                + "250-8BITMIME\r\n"
                                + "250 SIZE 10240000\r\n").getBytes(StandardCharsets.US_ASCII));
                    } else if (upper.equals("AUTH LOGIN")) {
                        authStep = 1;
                        out.write("334 VXNlcm5hbWU6\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else if (upper.startsWith("MAIL FROM")) {
                        out.write("250 2.1.0 Ok\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else if (upper.startsWith("RCPT TO")) {
                        out.write("250 2.1.5 Ok\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else if (upper.equals("DATA")) {
                        out.write(("354 End data with <CR><LF>.<CR><LF>\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                        rawData.set(readUntilDot(in));
                        out.write("250 2.0.0 Ok: queued\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else if (upper.equals("QUIT")) {
                        out.write("221 2.0.0 Bye\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        break;
                    } else {
                        // 走到这里说明客户端发了本类不认识的命令：
                        // 按序列断言能直接看出是哪一条，无需额外判断
                        out.write("500 5.5.1 Unknown\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                    out.flush();
                }
            } catch (IOException e) {
                failure.set(e);
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    /** 按 CRLF 切行。{@code readLine()} 会吞掉 CRLF，这里必须自己切 */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\r') {
                int n = in.read();
                if (n == '\n') {
                    return buf.toString(StandardCharsets.UTF_8);
                }
                buf.write(b);
                buf.write(n);
                continue;
            }
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    /** 读到 {@code \r\n.\r\n} 为止，<b>连结束标记一起返回</b> */
    private static String readUntilDot(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        int[] pattern = {'\r', '\n', '.', '\r', '\n'};
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (b == pattern[state]) {
                state++;
            } else {
                state = b == '\r' ? 1 : 0;
            }
            if (state == pattern.length) {
                break;
            }
        }
        return buf.toString(StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------
    // 用例
    // ---------------------------------------------------------------

    private static SmtpClient.Config config(int port, String user, String pwd) {
        return new SmtpClient.Config("127.0.0.1", port, false, user, pwd,
                "ccr-noreply@hospital.example", "ccr-platform", 5000);
    }

    @Test
    @DisplayName("无凭证：命令顺序为 EHLO → MAIL FROM → RCPT TO → DATA → QUIT")
    void plainSessionOrder() throws Exception {
        try (FakeSmtp srv = new FakeSmtp(false)) {
            SmtpClient.Message msg = new SmtpClient.Message("doc@hospital.example",
                    "研究包出包完成", "课题 PRJ-1 的包已生成。");
            SmtpClient.send(config(srv.port(), "", ""), msg);

            srv.thread.join(3000);
            List<String> got = srv.commands;
            assertEquals(5, got.size(), "命令条数不对，实际：" + got);
            assertEquals("EHLO ccr-platform", got.get(0));
            assertEquals("MAIL FROM:<ccr-noreply@hospital.example>", got.get(1));
            assertEquals("RCPT TO:<doc@hospital.example>", got.get(2));
            assertEquals("DATA", got.get(3));
            assertEquals("QUIT", got.get(4));
        }
    }

    @Test
    @DisplayName("AUTH LOGIN 的三行分别是命令与两段 base64，且能解回原文")
    void authLoginUsesBase64() throws Exception {
        try (FakeSmtp srv = new FakeSmtp(true)) {
            SmtpClient.send(config(srv.port(), "ccr-notify", "s3cr3t+pwd"),
                    new SmtpClient.Message("doc@hospital.example", "标题", "正文"));

            srv.thread.join(3000);
            List<String> got = srv.commands;
            assertEquals(8, got.size(), "命令条数不对，实际：" + got);
            assertEquals("EHLO ccr-platform", got.get(0));
            assertEquals("AUTH LOGIN", got.get(1));
            assertEquals("ccr-notify", new String(Base64.getDecoder()
                    .decode(got.get(2)), StandardCharsets.UTF_8));
            assertEquals("s3cr3t+pwd", new String(Base64.getDecoder()
                    .decode(got.get(3)), StandardCharsets.UTF_8));
            assertEquals("MAIL FROM:<ccr-noreply@hospital.example>", got.get(4));
        }
    }

    @Test
    @DisplayName("正文行首的点被转义成两个点，且整段以 CRLF+.+CRLF 结束")
    void dotStuffedAndCrlfTerminated() throws Exception {
        try (FakeSmtp srv = new FakeSmtp(false)) {
            // 正文里有：一行裸 \n（数据库里的换行）、一行以点开头
            String body = "第一行\n.hidden line\n第三行 . 不在行首\n单独一行：\n.";
            SmtpClient.send(config(srv.port(), "", ""),
                    new SmtpClient.Message("doc@hospital.example", "标题", body));

            srv.thread.join(3000);
            String raw = srv.rawData.get();
            assertNotNull(raw);
            assertTrue(raw.endsWith("\r\n.\r\n"),
                    "DATA 段必须以 CRLF + '.' + CRLF 结束，实际结尾："
                            + raw.substring(Math.max(0, raw.length() - 20)));

            String payload = raw.substring(0, raw.length() - 3);   // 去掉结束标记 ".\r\n"
            // ① 行首点必须出现两次
            assertTrue(payload.contains("\r\n..hidden line"),
                    "行首的点必须写两遍，否则对端会把它当成 DATA 结束标记");
            assertFalse(payload.contains("\r\n.hidden line"),
                    "出现未转义的行首点：整封信会被截断在上一个点处");
            // ② 单独一行的点也要转义（这是最危险的一种）
            assertTrue(payload.contains("\r\n..\r\n"),
                    "正文里单独一行 '.' 同样要转义，否则它就是结束标记");
            // ③ 裸 \n 必须被规整成 CRLF：SMTP 只认 CRLF
            assertFalse(hasLoneLf(payload),
                    "正文里存在没有 CR 前导的 LF，部分中继会把整个正文当成一行");
        }
    }

    @Test
    @DisplayName("中文主题用 RFC 2047 编码，纯 ASCII 主题原样发")
    void subjectEncoding() {
        assertEquals("PACK DONE",
                SmtpClient.encodeHeader("PACK DONE"));

        String encoded = SmtpClient.encodeHeader("研究包出包完成");
        assertTrue(encoded.startsWith("=?UTF-8?B?") && encoded.endsWith("?="),
                "非 ASCII 主题必须编码，实际：" + encoded);
        String b64 = encoded.substring("=?UTF-8?B?".length(), encoded.length() - 2);
        assertEquals("研究包出包完成",
                new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("头字段里的裸换行被剥掉（防头注入）")
    void headerInjectionIsStripped() {
        assertEquals("a@b.example",
                SmtpClient.sanitize("a@b.example\r\nBcc: evil@x.example"));
        // 换行即截断：一个头字段就是一行，第二行不存在
        assertEquals("标", SmtpClient.sanitize("标\n题\r"));
    }

    @Test
    @DisplayName("演练模式不建立任何连接")
    void dryRunDoesNotConnect() throws Exception {
        try (ServerSocket probe = new ServerSocket(0)) {
            // backlog 有值，真要连是会成功的；下面用 accept 超时来证明「没人连进来」
            EmailChannelSender.ChannelRow row = new EmailChannelSender.ChannelRow(
                    true, true, "smtp://127.0.0.1:" + probe.getLocalPort(),
                    "127.0.0.1", probe.getLocalPort(), false, "", "",
                    "ccr-noreply@hospital.example", "ccr-platform", 1000);

            ChannelSender.Result r = EmailChannelSender.decide(row, "doc@hospital.example",
                    "标题", "正文");
            assertEquals("DRY_RUN", r.status(), "dry_run=1 必须落 DRY_RUN");
            assertTrue(r.detail().contains("未建连"), "明细要写清「未建连」，实际：" + r.detail());

            probe.setSoTimeout(400);
            assertThrows(SocketTimeoutException.class, probe::accept,
                    "演练模式绝不应向 SMTP 服务器发起连接");
        }
    }

    @Test
    @DisplayName("无邮箱 → SKIPPED:'无邮箱'；通道停用 → SKIPPED 且优先于演练判断")
    void skipReasons() {
        EmailChannelSender.ChannelRow enabled = new EmailChannelSender.ChannelRow(
                true, true, "smtp://127.0.0.1:25", "127.0.0.1", 25, false, "", "",
                "", "", 1000);
        ChannelSender.Result r1 = EmailChannelSender.decide(enabled, "  ", "标题", "正文");
        assertEquals("SKIPPED", r1.status());
        assertEquals("无邮箱", r1.detail());

        EmailChannelSender.ChannelRow disabled = new EmailChannelSender.ChannelRow(
                false, true, "smtp://127.0.0.1:25", "127.0.0.1", 25, false, "", "",
                "", "", 1000);
        ChannelSender.Result r2 = EmailChannelSender.decide(disabled, "doc@hospital.example",
                "标题", "正文");
        assertEquals("SKIPPED", r2.status());
        assertEquals("邮件通道已停用", r2.detail());
    }

    @Test
    @DisplayName("端点解析：明说 smtps 才是隐式 TLS，starttls 不被识别为加密")
    void endpointParsing() {
        EmailChannelSender.Endpoint plain =
                EmailChannelSender.parseEndpoint("smtp://smtp.example.org:2525");
        assertEquals("smtp.example.org", plain.host());
        assertEquals(2525, plain.port());
        assertFalse(plain.tls());

        EmailChannelSender.Endpoint tls =
                EmailChannelSender.parseEndpoint("smtps://smtp.example.org");
        assertEquals("smtp.example.org", tls.host());
        assertEquals(0, tls.port(), "端口留给 Config 按隐式 TLS 默认 465 补");
        assertTrue(tls.tls());

        EmailChannelSender.Endpoint bare =
                EmailChannelSender.parseEndpoint("smtp.example.org:25");
        assertEquals("smtp.example.org", bare.host());
        assertEquals(25, bare.port());
        assertFalse(bare.tls());

        // STARTTLS 不支持：写成 starttls:// 时按明文处理，
        // 于是「以为加密了、其实没有」不会发生 —— 它压根连不上 587
        EmailChannelSender.Endpoint starttls =
                EmailChannelSender.parseEndpoint("starttls://smtp.example.org:587");
        assertFalse(starttls.tls(), "本实现不认 STARTTLS，绝不能把它当成加密连接");

        assertEquals("", EmailChannelSender.parseEndpoint("").host());
    }

    @Test
    @DisplayName("邮箱掩码只留首字符与域名")
    void maskKeepsDomain() {
        assertEquals("d***@hospital.example",
                EmailChannelSender.mask("doc@hospital.example"));
        // 没有本地部分时仍保留域名：域名不是个人信息，而它决定了这封信发去哪
        assertEquals("***@x", EmailChannelSender.mask("@x"));
    }

    private static boolean hasLoneLf(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n' && (i == 0 || s.charAt(i - 1) != '\r')) {
                return true;
            }
        }
        return false;
    }
}
