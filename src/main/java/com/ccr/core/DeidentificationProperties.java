package com.ccr.core;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 脱敏参数（方案 §4.7「患者标识 HMAC 脱敏」）。
 * <p>
 * <b>密钥绝不写入仓库</b>，只由外挂配置或环境变量提供。
 * 空密钥时 {@link #validate()} 返回错误，调用方据此拒绝启动——
 * 这是刻意的 fail-closed：宁可服务起不来，也不能用空密钥生成一组
 * 「看起来已经脱敏、实际一撞就穿」的假哈希写进生产库。
 */
@ConfigurationProperties(prefix = "deid")
public class DeidentificationProperties {

    /**
     * HMAC 密钥。
     * <p>
     * 建议由环境变量 {@code CCR_DEID_KEY} 注入，不要落在 yml 里。
     * 长度不足 32 字节会被拒绝：HMAC 的安全性来自密钥长度，
     * 8 位口令式的密钥在离线暴力破解下与没有密钥区别不大。
     */
    private String hmacKey = "";

    /** 密钥最小长度（字节） */
    public static final int MIN_KEY_BYTES = 32;

    public String getHmacKey() { return hmacKey; }
    public void setHmacKey(String hmacKey) { this.hmacKey = hmacKey; }

    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        if (hmacKey == null || hmacKey.isBlank()) {
            errors.add("deid.hmac-key 未配置。该密钥用于患者标识脱敏，"
                    + "必须由环境变量 CCR_DEID_KEY 或外挂配置提供，不得写入代码仓库");
        } else if (hmacKey.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < MIN_KEY_BYTES) {
            errors.add("deid.hmac-key 长度不足 " + MIN_KEY_BYTES
                    + " 字节，无法抵抗离线暴力破解");
        }
        return errors;
    }
}
