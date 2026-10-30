package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 脱敏哈希：算法选择与密钥强制。 */
class HmacHasherTest {

    private static final String KEY = "0123456789abcdef0123456789abcdef"; // 32 字节

    private HmacHasher hasher(String key) {
        DeidentificationProperties p = new DeidentificationProperties();
        p.setHmacKey(key);
        return new HmacHasher(p);
    }

    @Test
    @DisplayName("输出 64 位小写十六进制，直接对应 CHAR(64) 列宽")
    void outputFitsChar64() {
        String h = hasher(KEY).hash("patient", "12345");

        assertEquals(64, h.length());
        assertTrue(h.matches("[0-9a-f]{64}"), h);
    }

    @Test
    @DisplayName("相同输入稳定复现——否则每次抽取都会产生新的患者主键")
    void deterministic() {
        String a = hasher(KEY).hash("patient", "12345");
        String b = hasher(KEY).hash("patient", "12345");

        assertEquals(a, b);
    }

    @Test
    @DisplayName("换密钥后同一标识得到不同哈希——这正是密钥不可随意变更的原因")
    void keyChangesHash() {
        String a = hasher(KEY).hash("patient", "12345");
        String b = hasher("fedcba9876543210fedcba9876543210").hash("patient", "12345");

        assertNotEquals(a, b);
    }

    @Test
    @DisplayName("不同命名空间互不通用：住院流水号不会与同号的患者注册号撞成同一哈希")
    void namespaceIsolates() {
        String patient = hasher(KEY).hash("patient", "12345");
        String encounter = hasher(KEY).hash("encounter", "12345");

        assertNotEquals(patient, encounter,
                "同号码在不同语义下若哈希相同，会泄露「该住院流水号等于某患者注册号」");
    }

    @Test
    @DisplayName("HMAC 而非裸 SHA-256：连续整数空间下不可整表反查")
    void differsFromPlainSha256() {
        String hmac = hasher(KEY).hash("patient", "12345");

        // 裸 SHA-256("patient:12345") 的值，若实现误用 SHA-256 会撞上
        String plainSha = sha256Hex("patient:12345");

        assertNotEquals(plainSha, hmac,
                "裸 SHA-256 对连续整数可秒级反查，等于没有脱敏");
    }

    @Test
    @DisplayName("相邻整数之间哈希无规律，避免可见的模式泄漏")
    void consecutiveIdsLookUnrelated() {
        Set<String> hs = new HashSet<>();
        for (int i = 1000; i < 1005; i++) {
            hs.add(hasher(KEY).hash("patient", String.valueOf(i)));
        }
        assertEquals(5, hs.size());
    }

    @Test
    @DisplayName("大小写与空格不影响结果——源库同一标识可能带格式差异")
    void normalizesInput() {
        String a = hasher(KEY).hash("patient", "  ABC123  ");
        String b = hasher(KEY).hash("patient", "abc123");

        assertEquals(a, b);
    }

    @Test
    @DisplayName("空密钥时拒绝计算，不降级为裸哈希")
    void refusesWithoutKey() {
        for (String bad : new String[]{"", "   ", null}) {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> hasher(bad).hash("patient", "12345"), String.valueOf(bad));
            assertTrue(ex.getMessage().contains("hmac-key"), ex.getMessage());
        }
    }

    @Test
    @DisplayName("configured() 如实反映密钥状态，供设置页展示")
    void configuredReflectsKey() {
        assertTrue(hasher(KEY).configured());
        assertFalse(hasher("").configured());
    }

    @Test
    @DisplayName("空标识被拒绝")
    void rejectsBlankRaw() {
        assertThrows(IllegalArgumentException.class, () -> hasher(KEY).hash("patient", " "));
        assertThrows(IllegalArgumentException.class, () -> hasher(KEY).hash("patient", null));
    }

    @Test
    @DisplayName("密钥长度不足 32 字节被启动校验拒绝")
    void propertiesRejectShortKey() {
        DeidentificationProperties p = new DeidentificationProperties();
        p.setHmacKey("short");

        assertFalse(p.validate().isEmpty());
    }

    @Test
    @DisplayName("未配置密钥时启动校验给出可操作提示")
    void propertiesRejectMissingKey() {
        DeidentificationProperties p = new DeidentificationProperties();

        assertTrue(p.validate().isEmpty() == false);
        assertTrue(p.validate().get(0).contains("CCR_DEID_KEY"),
                "提示应告诉运维用哪个环境变量: " + p.validate().get(0));
    }

    private static String sha256Hex(String s) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
