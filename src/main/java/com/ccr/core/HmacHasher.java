package com.ccr.core;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 患者/住院标识的脱敏哈希（方案 §4.7，落 {@code map_patient.src_hash CHAR(64)}）。
 * <p>
 * <b>必须用 HMAC-SHA256，不能用裸 SHA-256。</b> 这一条是实质安全要求，不是风格偏好：
 * 患者注册号、住院流水号都是<b>连续整数</b>，空间只有几万到几百万。
 * 裸 SHA-256("12345") 在普通笔记本上不到一秒就能整表反查出来，
 * 等于把原始标识以"看起来像哈希"的形式存进了库——
 * 一旦发生泄漏，人仍然可以直接对号入座。
 * <p>
 * HMAC 引入了密钥，没有密钥就无法做这种字典反查。
 * 代价是密钥必须妥善保管：<b>密钥一旦更换，同一患者会得到不同的哈希</b>，
 * 历史数据将无法与新数据关联。因此密钥属于「建库时确定、之后不可随意变更」的资产，
 * 应与数据库备份同等级保管。
 */
@Component
public class HmacHasher {

    private static final String ALGORITHM = "HmacSHA256";

    private final String key;

    public HmacHasher(DeidentificationProperties props) {
        this.key = props.getHmacKey();
    }

    /**
     * 计算标识的脱敏哈希。
     *
     * @param namespace 命名空间，如 {@code patient} / {@code encounter}。
     *                  不同实体使用不同命名空间，避免同号码在不同语义下产出相同哈希
     *                  （例如住院流水号恰好等于某人的注册号时，不会因此泄露关联）。
     * @param raw       原始标识
     * @return 64 位小写十六进制，直接对应 {@code CHAR(64)}
     * @throws IllegalStateException 密钥未配置时拒绝计算
     */
    public String hash(String namespace, String raw) {
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(
                    "deid.hmac-key 未配置，拒绝生成脱敏哈希（不得用空密钥降级）");
        }
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("待脱敏的标识为空");
        }
        // 前缀参与 MAC 计算，使两个命名空间下的哈希互不通用
        String material = namespace + ":" + raw.trim().toLowerCase(Locale.ROOT);
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            byte[] out = mac.doFinal(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 计算失败: " + e.getMessage(), e);
        }
    }

    /** 是否已配置可用密钥，供启动自检与设置页展示 */
    public boolean configured() {
        return key != null && !key.isBlank();
    }
}
