package com.ccr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 配置驱动的数据源定义（方案 §3.4.1）。
 * <p>
 * 铁律：代码里不允许出现任何医院名、IP、库名，全部来自配置文件。
 */
@ConfigurationProperties(prefix = "datasources")
public class DataSourceProperties {

    private Source icu = new Source();
    private Source doctor = new Source();
    private Research research = new Research();

    public Source getIcu() { return icu; }
    public void setIcu(Source icu) { this.icu = icu; }
    public Source getDoctor() { return doctor; }
    public void setDoctor(Source doctor) { this.doctor = doctor; }
    public Research getResearch() { return research; }
    public void setResearch(Research research) { this.research = research; }

    /** 只读源库（重症 / 医生系统库） */
    public static class Source {
        private String url;
        private String username;
        private String password;
        private String schema;
        /** 源库必须为 true；为 false 则拒绝启动 */
        private boolean readonly = true;
        /** 连接池参数；源库只读，默认 4 条（见 PoolConfig 注释） */
        private PoolConfig pool = new PoolConfig();

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getSchema() { return schema; }
        public void setSchema(String schema) { this.schema = schema; }
        public boolean isReadonly() { return readonly; }
        public void setReadonly(boolean readonly) { this.readonly = readonly; }
        public PoolConfig getPool() { return pool; }
        public void setPool(PoolConfig pool) { this.pool = pool; }

        /**
         * LIS 中「血小板计数 / 总胆红素 / 肌酐」三项的 {@code lis_item_code}。
         * <p>
         * <b>必须按站点配置，不能有默认值兜底。</b>实测两院编码体系完全不同：
         * A 院 502227 / 502330 / 502338，B 院 200050 / 100010 / 100210，
         * 既无交集也无任何可从一方推导另一方的规律。
         * <p>
         * <b>为什么不用「A 院默认值 + 未配就沿用」：</b>那样在 B 院部署时
         * 漏配不会报错，LIS 会抽到 0 行，而 scope 机制让对账报「通过 0 = 0」，
         * fact_lab 永久为空、SOFA 三项全缺，却一路绿灯。
         * 因此这里默认空列表，由启动期校验拦住未配置的站点。
         */
        private java.util.List<String> lisSofaCodes = java.util.List.of();

        /**
         * 观测类事实与 {@code _history} 的取舍，见 {@code StgMappings} 类注释里的实测结论。
         * <p>
         * <b>这里刻意没有「口径开关」。</b>曾经有一个 {@code observe-source}
         * （record / history-dedup）配置项，理由是「两院 record 与 history 语义相反」。
         * 2026-11-03 逐表实测后确认那个前提不成立：
         * <ul>
         *   <li>5 张模块表的 {@code _record} <b>全部</b>有唯一键
         *       {@code (patient_id, item_code, item_time)}，本身就是当前值、不会重复；</li>
         *   <li>{@code _history} 缺列：observe / measure 只有 10 列，
         *       没有 {@code item_unit}、{@code del_flag}、{@code update_time}；
         *       且 observe / measure / io 三张表<b>根本没有</b> {@code computer_record_id}，
         *       原先写定的去重键在它们上面无法执行；</li>
         *   <li>history 并非全量：它只覆盖被记录过的时点，不能当主取数源。</li>
         * </ul>
         * 因此不存在「按站点二选一」的空间——只有 record 一条路。
         * 留着一个只能填一个值的开关，只会让运维误以为存在另一条可选路径。
         */
        public java.util.List<String> getLisSofaCodes() { return lisSofaCodes; }
        public void setLisSofaCodes(java.util.List<String> lisSofaCodes) {
            this.lisSofaCodes = lisSofaCodes == null ? java.util.List.of() : lisSofaCodes;
        }
    }

    /** 科研库（唯一可写），含四个 schema 的逻辑名映射 */
    public static class Research {
        private String url;
        private String username;
        private String password;
        private Schemas schemas = new Schemas();
        /** 目标库必须为 false；为 true 则拒绝启动 */
        private boolean readonly = false;
        /** 目标库读写混用（ETL 写入 + 页面查询），池比源库大 */
        private PoolConfig pool = new PoolConfig(8);

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public Schemas getSchemas() { return schemas; }
        public void setSchemas(Schemas schemas) { this.schemas = schemas; }
        public boolean isReadonly() { return readonly; }
        public void setReadonly(boolean readonly) { this.readonly = readonly; }
        public PoolConfig getPool() { return pool; }
        public void setPool(PoolConfig pool) { this.pool = pool; }

        public static class Schemas {
            // 【单库方案】四层共用一个库，靠表名前缀分层：
            //   stg_* / map_* / dim_* / fact_* / derived_* / research_* / job_*
            // 四个字段保留是为了不改动 DQ 模板变量、ETL store 等既有调用点，
            // 但它们必须取同一个值——不同值意味着"四层分库"，那是另一套方案，
            // 启动期会被 TargetSchemaGuard 拦下，避免半改半不改的混合状态。
            //
            // 命名沿用院方 zing_<系统>_db_<环境> 的规律（实测两院：
            // zing_icu_db_prod / zing_doctor_db_prod / zing_sci_db_prod / zing_api_db_prod）。
            // ccr = 本平台（critical care research），与镜像名 zing-ccr-platform 一致。
            // 不用 icu_ 前缀：实例里 icu_ 是院方"重症临床系统"的语义，
            // 我们的科研库叫 icu_* 会让人误认为属于 zing_icu_db_prod。
            //
            // 全小写。A 院 MariaDB lower_case_table_names=0 时大小写敏感，大写报 1146；
            // 而 MySQL 实例若为 =1 又会把大写折叠成小写。只有小写在两种配置下都能工作。
            private String stg = "zing_ccr_db_prod";
            private String core = "zing_ccr_db_prod";
            private String derived = "zing_ccr_db_prod";
            private String research = "zing_ccr_db_prod";

            public String getStg() { return stg; }
            public void setStg(String stg) { this.stg = stg; }
            public String getCore() { return core; }
            public void setCore(String core) { this.core = core; }
            public String getDerived() { return derived; }
            public void setDerived(String derived) { this.derived = derived; }
            public String getResearch() { return research; }
            public void setResearch(String research) { this.research = research; }
        }
    }
}
