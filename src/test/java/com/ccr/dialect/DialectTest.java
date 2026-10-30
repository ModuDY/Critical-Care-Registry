package com.ccr.dialect;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 方言识别单测。
 * <p>
 * 判据来自实测（方案 §3.6.1）：A 院 MariaDB → "MariaDB"，B 院 DM8 → "DM DBMS"。
 */
class DialectTest {

    @Test
    @DisplayName("MariaDB 产品名识别为 MYSQL 方言")
    void mariaDbProductName() {
        assertEquals(Dialect.MYSQL, Dialect.fromProductName("MariaDB"));
    }

    @Test
    @DisplayName("DM8 产品名识别为 DM 方言")
    void dmProductName() {
        assertEquals(Dialect.DM, Dialect.fromProductName("DM DBMS"));
    }

    @Test
    @DisplayName("产品名忽略大小写与首尾空白")
    void productNameIsTrimmedAndCaseInsensitive() {
        assertEquals(Dialect.DM, Dialect.fromProductName("  dm dbms  "));
        assertEquals(Dialect.MYSQL, Dialect.fromProductName("mariadb"));
    }

    @Test
    @DisplayName("未知数据库必须抛异常，不允许降级猜测")
    void unknownProductNameThrows() {
        assertThrows(IllegalStateException.class, () -> Dialect.fromProductName("Oracle"));
        assertThrows(IllegalStateException.class, () -> Dialect.fromProductName(null));
    }

    @Test
    @DisplayName("模板目录名与方言一致，用于选择 SQL 模板")
    void templateDir() {
        assertEquals("dm", Dialect.DM.templateDir());
        assertEquals("mysql", Dialect.MYSQL.templateDir());
    }
}
