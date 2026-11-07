package com.ccr.web.stats.pack;

/**
 * 包标识：写进包内文件末尾的「这一份是哪一份」。
 *
 * <p><b>为什么需要它，而不是让每处各自拼一行字：</b>包里 22 件被校验文件的
 * 图注/CSV 首部/JSON 字段都要带指纹前 16 位与数据集编码。若各写各的拼法，
 * 失败模式是「一处带 {@code dataset_code}、一处只带指纹」——
 * 单文件转发出去之后就分不清它属于哪一份包。故唯一的拼装入口在这里。
 *
 * <p><b>为什么 {@code null} 是既有导出路径的开关：</b>三张图的 PNG/SVG/PDF/CSV
 * 已经有一条稳定的导出通路（页面「导出」按钮），它的字节必须保持不变，
 * 否则所有历史基线哈希失效。{@code stamp == null} 表示「按原样导出」，
 * 非空才追加标识行。这条设计用一个字段同时表达两种用途，
 * 避免「给包加个参数」顺手改掉所有既有导出图。
 *
 * @param datasetCode   数据集编码。进标识行是为了让单文件转发后仍可追到来源数据集
 * @param fingerprint16 计算指纹的前 16 位（**不是** {@code pack_id}，
 *                      也不是完整 64 位）。前 12 位属于 {@code pack_id}，
 *                      完整值只进 {@code INDEX.md} 与 {@code analysis-config.json}，
 *                      三者去处不同，不得混用
 */
public record Stamp(String datasetCode, String fingerprint16) {

    /**
     * 标识行正文。
     *
     * <p><b>为什么是「数据集 编码 · 指纹 前16位」这一种形态：</b>
     * 它是给人看的，不是给机器解析的——机器判据是文件 SHA-256。
     * 故用中文分隔符而不是 {@code key=value}：{@code key=value} 会让接收方
     * 以为有解析契约，而它没有，也不该有（一旦有契约就要版本化）。
     */
    public String line() {
        return "数据集 " + datasetCode + " · 计算指纹 " + fingerprint16;
    }

    public Stamp {
        if (datasetCode == null || datasetCode.isBlank()) {
            throw new IllegalArgumentException("Stamp.datasetCode 不能为空：标识行无法指向来源数据集");
        }
        if (fingerprint16 == null || fingerprint16.isBlank()) {
            throw new IllegalArgumentException("Stamp.fingerprint16 不能为空：空指纹等于没有标识");
        }
    }
}
