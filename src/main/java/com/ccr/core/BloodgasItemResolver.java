package com.ccr.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 血气面板的角色解析：把「某院字典里的 item_code」翻译成「PaO2 / FiO2 / Lac」。
 *
 * <p><b>为什么需要它（这是实测出来的缺陷，不是预防性设计）：</b>
 * 两院血气字典的编码体系完全不同，实测数据：
 * <pre>
 *   A 院 config_abs_item（15 项）：PaO2=502842, FiO2=11010272, Lac=505845
 *   B 院 config_abs_item（ 8 项）：p02=103,    无 FiO2 项,      Lac=108
 * </pre>
 * 硬编码 A 院编码在 B 院一个都命中不了。后果不是报错，而是血气整段为空——
 * 对账仍然"平衡"（源侧本来就没这些编码），报表只会显示没有血气数据，
 * 没人能看出是编码没对上。若 B 院将来接入血气采集，这条链路会静默失效。
 *
 * <p><b>为什么保留「编码优先 + 名称兜底」两级，而不是只按名称：</b>
 * 编码是稳定的，名称会被人改动（A 院同一编码就有过「病人温度校正氧分压」
 * 与「PO2ct」两种叫法）。已确认的编码直接命中，不会因改名而失配；
 * 名称兜底只用于编码未登记的新院区，且匹配失败时明确报出缺哪个角色，
 * 不做任何猜测性归属。
 *
 * <p><b>为什么 B 院缺 FiO2 时要允许继续：</b>
 * PaO2 与 Lac 本身有独立临床价值（Lac 直接进 SOFA 循环项）。
 * 因缺 FiO2 就整批不装，等于用「一项缺失」否决「两项可用」。
 * 缺 FiO2 的后果是 PaO2/FiO2 配不成对，这一条必须由调用方显式记录，
 * 不能悄悄当成「呼吸项正常」。
 */
public final class BloodgasItemResolver {

    /** 血气面板中本层需要的三个角色。 */
    public enum Role {
        /** 氧分压，mmHg */
        PAO2,
        /** 吸氧浓度，% */
        FIO2,
        /** 血乳酸，mmol/L */
        LACTATE
    }

    /**
     * 已实测确认的编码（A 院 MariaDB，2026-10-31 勘查）。
     * 这些编码优先于名称匹配：编码稳定、名称会变。
     */
    private static final Map<String, Role> KNOWN_CODES = Map.of(
            "502842", Role.PAO2,
            "11010272", Role.FIO2,
            "505845", Role.LACTATE);

    /**
     * 名称兜底别名（归一化后比较，见 {@link #normalize(String)}）。
     * <p>覆盖实测两院的写法差异：{@code PO2ct} / {@code p02} / {@code Lac} / {@code LA}。
     * 归一化把字母 O 统一成数字 0，因此 {@code PO2} 与 {@code p02} 会折叠成同一个键 {@code P02}。
     */
    private static final Map<Role, Set<String>> NAME_ALIASES = Map.of(
            Role.PAO2, Set.of("P02", "P02CT", "PA02", "OC2", "氧分压"),
            Role.FIO2, Set.of("FI02", "氧浓度", "吸氧浓度"),
            Role.LACTATE, Set.of("LA", "LAC", "LACTATE", "乳酸"));

    /** 缺项就整批失败的必需角色：没有它们，血气事实没有临床意义。 */
    private static final Set<Role> REQUIRED_ROLES = Set.of(Role.PAO2, Role.LACTATE);

    private BloodgasItemResolver() {
    }

    /** 字典里的一条项目：编码 + 名称 + 代理键。名称允许为空。 */
    public record ItemRef(String itemCode, String itemName, long itemId) {
        public ItemRef {
            Objects.requireNonNull(itemCode, "itemCode");
        }
    }

    /**
     * 解析结果。
     *
     * @param codeByRole 角色 → 本批采用的项目编码（一个角色最多一个编码）
     * @param roleByCode 编码 → 角色，供逐行判定
     * @param missingRequired 缺失的必需角色（PAO2 / LACTATE），非空即应失败
     * @param missingOptional 缺失的可选角色（FIO2），非空时调用方须记录后果
     * @param notes 解析过程中的可审计说明（例如靠名称兜底命中的编码）
     */
    public record Resolution(Map<Role, String> codeByRole, Map<String, Role> roleByCode,
                             List<Role> missingRequired, List<Role> missingOptional,
                             List<String> notes) {

        public Resolution {
            codeByRole = Map.copyOf(codeByRole);
            roleByCode = Map.copyOf(roleByCode);
            missingRequired = List.copyOf(missingRequired);
            missingOptional = List.copyOf(missingOptional);
            notes = List.copyOf(notes);
        }

        /** 本批要读的编码集合，直接用于 SQL 的 IN 条件。 */
        public Set<String> panelCodes() {
            return new LinkedHashSet<>(codeByRole.values());
        }

        /** 必需角色是否齐备。 */
        public boolean complete() {
            return missingRequired.isEmpty();
        }

        /** FiO2 是否可用；不可用时 PaO2/FiO2 配不成对。 */
        public boolean fio2Available() {
            return codeByRole.containsKey(Role.FIO2);
        }
    }

    /**
     * 从字典项目列表解析出三个角色。
     *
     * <p>匹配顺序：先按已确认编码精确命中；未命中的再按归一化名称兜底。
     * 同一角色若被多个编码命中，取<b>字典顺序第一个</b>并记入 notes——
     * 静默挑一个才是危险的，这里让选择可见。
     */
    public static Resolution resolve(List<ItemRef> items) {
        Objects.requireNonNull(items, "items");
        Map<Role, String> codeByRole = new LinkedHashMap<>();
        Map<String, Role> roleByCode = new LinkedHashMap<>();
        List<String> notes = new ArrayList<>();

        // 第一级：已确认编码
        for (ItemRef item : items) {
            String code = trim(item.itemCode());
            if (code == null) {
                continue;
            }
            Role known = KNOWN_CODES.get(code);
            if (known == null) {
                continue;
            }
            assign(known, code, item.itemName(), codeByRole, roleByCode, notes, "已知编码");
        }

        // 第二级：名称兜底（只补第一级没拿到的角色）
        for (ItemRef item : items) {
            String code = trim(item.itemCode());
            if (code == null || roleByCode.containsKey(code)) {
                continue;
            }
            Role byName = matchName(item.itemName());
            if (byName == null) {
                continue;
            }
            if (codeByRole.containsKey(byName)) {
                // 该角色已有编码，不覆盖：已确认编码的优先级高于名称兜底
                continue;
            }
            assign(byName, code, item.itemName(), codeByRole, roleByCode, notes, "名称兜底");
        }

        List<Role> missingRequired = new ArrayList<>();
        List<Role> missingOptional = new ArrayList<>();
        for (Role role : Role.values()) {
            if (codeByRole.containsKey(role)) {
                continue;
            }
            if (REQUIRED_ROLES.contains(role)) {
                missingRequired.add(role);
            } else {
                missingOptional.add(role);
            }
        }
        if (!codeByRole.containsKey(Role.FIO2)) {
            notes.add("字典里没有 FiO2 项，PaO2/FiO2 无法同源配对："
                    + "呼吸项不能按真实 P/F 计算，须由派生层声明限制");
        }
        return new Resolution(codeByRole, roleByCode, missingRequired, missingOptional, notes);
    }

    private static void assign(Role role, String code, String name,
                               Map<Role, String> codeByRole, Map<String, Role> roleByCode,
                               List<String> notes, String from) {
        String previous = codeByRole.putIfAbsent(role, code);
        if (previous != null) {
            notes.add("角色 " + role + " 同时命中编码 " + previous + " 与 " + code
                    + "（" + from + "），采用先出现的 " + previous);
            return;
        }
        roleByCode.put(code, role);
        if ("名称兜底".equals(from)) {
            notes.add("角色 " + role + " 由名称兜底命中：" + code + "（"
                    + (name == null ? "名称为空" : name) + "）");
        }
    }

    private static Role matchName(String rawName) {
        String key = normalize(rawName);
        if (key == null) {
            return null;
        }
        for (Map.Entry<Role, Set<String>> e : NAME_ALIASES.entrySet()) {
            if (e.getValue().contains(key)) {
                return e.getKey();
            }
        }
        return null;
    }

    /**
     * 名称归一化：大写、去空白与括号内单位、去 +/- 号、把字母 O 换成数字 0。
     * <p>把 O 换成 0 是关键：{@code PO2ct} 与 {@code p02} 实际是同一项，
     * 只差一个字符是字母 O 还是数字 0，靠肉眼比对必然错。
     */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toUpperCase(Locale.ROOT).trim();
        if (s.isEmpty()) {
            return null;
        }
        s = s.replaceAll("[（(].*?[）)]", "");
        s = s.replaceAll("[\\s_+-]", "");
        s = s.replace('O', '0');
        return s.isEmpty() ? null : s;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    /** 允许外部按角色取别名集合，供测试与诊断核对。 */
    public static Set<String> aliasesOf(Role role) {
        return NAME_ALIASES.getOrDefault(role, Set.of());
    }
}
