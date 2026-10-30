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
            // 全小写。依据《工程方案》§11 方言铁律⑤：A 院 MariaDB
            // lower_case_table_names=0 时对大小写敏感，大写表名报 1146；
            // 而 MySQL 实例若为 lower_case_table_names=1 又会把大写折叠成小写。
            // 只有小写在两种配置下都能工作，是两边唯一安全的选择。
            private String stg = "icu_stg";
            private String core = "icu_core";
            private String derived = "icu_derived";
            private String research = "icu_research";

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
