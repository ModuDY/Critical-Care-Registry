package com.ccr.web;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据集快照 manifest 的只读接口。
 *
 * <p><b>为什么独立成一个控制器，而不是塞进 {@link ApiController}：</b>
 * {@code ApiController} 的构造器已有 9 个位置参数，且它自己的注释写明
 * 「位置参数一旦错位就会静默用错服务」「下一轮若还要加，应改为按需注入」。
 * 再往里加一个服务，就是在这条已经显式警告的路上继续走。
 * 独立控制器只依赖一个服务，构造器不会继续膨胀。
 *
 * <p><b>为什么只读、没有写接口：</b>manifest 的设计前提是<b>不可变</b>。
 * 能改的证据就不叫证据——改过之后无法证明「论文里的数字对应这一版」。
 * 重建数据集会生成新的 dataset_code 与新 manifest 行，旧行永远不动。
 */
@RestController
@RequestMapping("/api/datasets")
public class ManifestController {

    private final ManifestService manifest;

    public ManifestController(ManifestService manifest) {
        this.manifest = manifest;
    }

    /**
     * 取某个数据集的快照证据。
     *
     * <p>返回 {@code available:false} 而不是 404：数据集可能建于 021 脚本之前、
     * 或 manifest 表尚未创建。这两者是「已知缺口」，不是「查错了编码」，
     * 前端应当显示「该数据集没有证据链」而不是报错弹窗。
     *
     * <p>只有数据集确实不存在时才 404 ——— 那种情况下用户确实敲错了编码。
     */
    @GetMapping("/{code}/manifest")
    public Map<String, Object> manifest(@PathVariable String code) {
        Map<String, Object> m = manifest.load(code);
        if (!Boolean.TRUE.equals(m.get("available")) && isDatasetMissing(code)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "数据集「" + code + "」不存在");
        }
        return m;
    }

    /**
     * 数据集是否存在。
     *
     * <p>判据用 {@code research_dataset} 的软删状态：manifest 表可能整张不存在，
     * 用它判「数据集在不在」会把「表没建」误报成「数据集不存在」。
     */
    private boolean isDatasetMissing(String code) {
        try {
            return manifest.datasetExists(code) == Boolean.FALSE;
        } catch (RuntimeException e) {
            // 连库异常时按「存在」处理：宁可返回 available:false + 说明，
            // 也不要因为一次连接抖动把用户引向「数据集不存在」的错误结论
            return false;
        }
    }

    /**
     * 一次性给出「这份数据能不能写进论文」的判断。
     *
     * <p>与直接返回 manifest 的区别在于它把 {@code complete/partial} 翻译成
     * 可执行结论：{@code usableForPublication} 为 true 时才可声称可复现。
     * 前端与导出说明都用这一个判据，避免各处自行解释状态字符串。
     */
    @GetMapping("/{code}/manifest/summary")
    public Map<String, Object> summary(@PathVariable String code) {
        Map<String, Object> m = manifest.load(code);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasetCode", code);
        boolean available = Boolean.TRUE.equals(m.get("available"));
        String status = available ? String.valueOf(m.get("evidenceStatus")) : null;
        boolean complete = "complete".equals(status);
        out.put("available", available);
        out.put("evidenceStatus", status);
        out.put("missingEvidence", m.get("missingEvidence"));
        // 「可用于发表」的口径只有一条：证据完整。
        // 不引入「部分可用」「基本可用」这类中间态——那是让人自我说服的缝隙
        out.put("usableForPublication", complete);
        out.put("explanation", !available
                ? "该数据集没有快照 manifest，无法证明用的是哪批数据与哪版算法，"
                + "不应在论文中声称结果可复现"
                : complete
                ? "证据完整：队列口径、数据水位、算法版本、代码与字典版本、内容哈希齐备"
                : "证据不完整，缺项见 missingEvidence。数据集可用，但论文方法学章节"
                + "必须声明这些缺口，不能声称结果可完整复现");
        out.put("manifest", m);
        return out;
    }
}
