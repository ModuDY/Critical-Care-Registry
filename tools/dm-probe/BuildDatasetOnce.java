import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.DatasetBuilderService;
import com.ccr.web.ManifestService;
import com.ccr.web.cohort.CohortFilter;

import java.util.Map;

/**
 * 端到端验证：走一次真实的 {@link DatasetBuilderService#build}，
 * 确认 {@code snapshot_batch} 能随构建落库、并在证据里读回。
 *
 * <p><b>为什么不启 Spring 而手工组装这三个对象：</b>启应用会一并起 ETL 定时器
 * （{@code etl.tick-seconds: 60}），对一个只是想建一份数据集的动作来说，
 * 等于为了验证一条 INSERT 而把整条装载链路叫醒。这三个类都不依赖 Spring 上下文，
 * 手工 new 出来的路径与线上完全相同（同一个 build 方法、同一条 SQL）。
 *
 * <p><b>为什么用空筛选：</b>本轮验的是批次能否落库，不引入筛选条件——
 * 一变条件，行数就不能和老数据集 DS-20261107-001 对比，
 * 而"行数对不对"是这次唯一能立刻看出 CTAS 打歪的指标。
 *
 * <p><b>写操作</b>：会在研究库新建一张 {@code research_ds_*_<时间戳>} 宽表，
 * 并往 {@code research_dataset} / {@code research_dataset_manifest} 各写一行。
 * 表名带秒级时间戳，不会覆盖已有数据集。
 */
public class BuildDatasetOnce {

    public static void main(String[] args) {
        DataSourceProperties props = new DataSourceProperties();
        props.getResearch().setUrl(DmEnv.myUrl());
        props.getResearch().setUsername(DmEnv.myUser());
        props.getResearch().setPassword(DmEnv.myPwd());
        // schemas 的默认值就是 zing_ccr_db_prod（见 DataSourceProperties.Schemas），
        // 与探针连的库一致，故不覆盖

        DataSourceRegistry registry = new DataSourceRegistry(props);
        ManifestService manifest = new ManifestService(registry, props);
        DatasetBuilderService builder =
                new DatasetBuilderService(registry, props, manifest);

        System.out.println("=== 开始构建（会新建一张宽表）");
        Map<String, Object> r = builder.build(
                "T7.2 快照批次验证（全队列）",
                null,
                CohortFilter.empty(),
                "验证 023 的 snapshot_batch 随构建落库并在证据里读回；空筛选=全队列");

        System.out.println("=== 结果");
        r.forEach((k, v) -> System.out.println("  " + k + " = " + v));
    }
}
