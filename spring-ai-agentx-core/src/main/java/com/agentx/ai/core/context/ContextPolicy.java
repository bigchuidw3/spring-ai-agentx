package com.agentx.ai.core.context;

/**
 * 上下文压缩策略配置（v1.2）。
 * 控制 5 层渐进式压缩的全部阈值与保护区大小。
 *
 * <h3>预算模型：窗口锚定 + 比例派生</h3>
 * <p>所有 token 触发阈值都锚定在模型上下文窗口（{@link #contextWindowTokens}）上按比例派生，
 * 不同窗口大小的模型只需配置一个 {@code contextWindowTokens}，其余阈值自动联动：
 * <pre>{@code
 * tokenThreshold    = contextWindowTokens × thresholdRatio   // 门禁：估算 token 达到该值即触发压缩链
 * summaryKeepTokens = contextWindowTokens × keepRatio        // L5 兜底的 tail 逐字保留预算
 * }</pre>
 * 默认 128K 窗口下：门禁 ≈ 89.6K，tail 预算 ≈ 19.2K。
 *
 * <h3>单位约定</h3>
 * <ul>
 *   <li><b>token</b>：所有触发/比较类阈值（派生的 {@link #tokenThreshold()}、{@link #minCompressionTokens}、
 *       {@link #largePayloadTokens}、{@link #toolResultEvictionTokens}），统一用 {@link TokenEstimator}
 *       估算（区分中英文，系数对齐主流模型官方口径），与 LLM 上下文窗口对齐</li>
 *   <li><b>字符数</b>：仅限 {@code *Chars} 后缀的预览/截断渲染长度（不参与任何压缩决策，
 *       直观、无需换算）</li>
 *   <li><b>消息条数</b>：{@link #lastKeep}、{@link #minConsecutiveToolMessages}</li>
 * </ul>
 * <p>语义类阈值（如"单条消息算不算大件"的 {@code largePayloadTokens}）衡量的是消息形态而非窗口容量，
 * 保持绝对值不随窗口缩放。
 *
 * <pre>{@code
 * ContextPolicy.defaults()
 *
 * // 32K 窗口模型
 * ContextPolicy.builder()
 *     .contextWindowTokens(32_768)
 *     .build()
 * }</pre>
 *
 * @param contextWindowTokens        模型上下文窗口大小（token），所有比例阈值的锚点。默认 128000
 * @param thresholdRatio             门禁阈值比例：估算 token 占窗口达到该比例即触发压缩链。默认 0.70
 * @param keepRatio                  L5 tail 保留比例：tail 逐字保留预算 = 窗口 × 该比例。默认 0.15
 * @param lastKeep                   保护区大小。最近 N 条消息不被 L1-L2 压缩。默认 50
 * @param msgThreshold               外层门禁的消息数阈值。达到后才进入策略链。默认 100
 * @param minConsecutiveToolMessages L1 触发的连续工具消息条数。默认 6（= 3 轮工具调用）
 * @param minCompressionTokens       L1 工具段的最小总 token 数。默认 5000
 * @param largePayloadTokens         L2/L3/L4 单条大消息 token 阈值。默认 2000
 * @param offloadPreviewChars        offload 后保留的预览长度（字符），L5 收尾预览化同样复用。默认 200
 * @param toolArgPreviewChars        L1 模板里工具参数预览长度（字符）。默认 100
 * @param toolResultEvictionTokens   工具结果源头卸载的 token 阈值。单条工具结果超过该值即 offload + 首尾预览，上下文只留占位。默认 20000（0 禁用）
 * @author bigchui
 */
public record ContextPolicy(
        int contextWindowTokens,
        double thresholdRatio,
        double keepRatio,
        int lastKeep,
        int msgThreshold,
        int minConsecutiveToolMessages,
        int minCompressionTokens,
        int largePayloadTokens,
        int offloadPreviewChars,
        int toolArgPreviewChars,
        int toolResultEvictionTokens
) {

    public static final int DEFAULT_CONTEXT_WINDOW_TOKENS = 128_000;
    public static final double DEFAULT_THRESHOLD_RATIO = 0.70;
    public static final double DEFAULT_KEEP_RATIO = 0.15;
    public static final int DEFAULT_LAST_KEEP = 50;
    public static final int DEFAULT_MSG_THRESHOLD = 100;
    public static final int DEFAULT_MIN_CONSECUTIVE_TOOL_MSGS = 6;
    public static final int DEFAULT_MIN_COMPRESSION_TOKENS = 5000;
    public static final int DEFAULT_LARGE_PAYLOAD_TOKENS = 2000;
    public static final int DEFAULT_OFFLOAD_PREVIEW_CHARS = 200;
    public static final int DEFAULT_TOOL_ARG_PREVIEW_CHARS = 100;
    public static final int DEFAULT_TOOL_RESULT_EVICTION_TOKENS = 20000;

    public ContextPolicy {
        if (contextWindowTokens <= 0) {
            throw new IllegalArgumentException("contextWindowTokens must be positive: " + contextWindowTokens);
        }
        if (thresholdRatio <= 0 || thresholdRatio >= 1) {
            throw new IllegalArgumentException("thresholdRatio must be in (0, 1): " + thresholdRatio);
        }
        if (keepRatio <= 0 || keepRatio >= 1) {
            throw new IllegalArgumentException("keepRatio must be in (0, 1): " + keepRatio);
        }
    }

    /** 外层门禁的 token 阈值 = 窗口 × thresholdRatio。 */
    public int tokenThreshold() {
        return (int) (contextWindowTokens * thresholdRatio);
    }

    /** L5 全局兜底的 tail 逐字保留预算（token）= 窗口 × keepRatio。 */
    public int summaryKeepTokens() {
        return (int) (contextWindowTokens * keepRatio);
    }

    public static ContextPolicy defaults() {
        return new ContextPolicy(
                DEFAULT_CONTEXT_WINDOW_TOKENS,
                DEFAULT_THRESHOLD_RATIO,
                DEFAULT_KEEP_RATIO,
                DEFAULT_LAST_KEEP,
                DEFAULT_MSG_THRESHOLD,
                DEFAULT_MIN_CONSECUTIVE_TOOL_MSGS,
                DEFAULT_MIN_COMPRESSION_TOKENS,
                DEFAULT_LARGE_PAYLOAD_TOKENS,
                DEFAULT_OFFLOAD_PREVIEW_CHARS,
                DEFAULT_TOOL_ARG_PREVIEW_CHARS,
                DEFAULT_TOOL_RESULT_EVICTION_TOKENS
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private int contextWindowTokens = DEFAULT_CONTEXT_WINDOW_TOKENS;
        private double thresholdRatio = DEFAULT_THRESHOLD_RATIO;
        private double keepRatio = DEFAULT_KEEP_RATIO;
        private int lastKeep = DEFAULT_LAST_KEEP;
        private int msgThreshold = DEFAULT_MSG_THRESHOLD;
        private int minConsecutiveToolMessages = DEFAULT_MIN_CONSECUTIVE_TOOL_MSGS;
        private int minCompressionTokens = DEFAULT_MIN_COMPRESSION_TOKENS;
        private int largePayloadTokens = DEFAULT_LARGE_PAYLOAD_TOKENS;
        private int offloadPreviewChars = DEFAULT_OFFLOAD_PREVIEW_CHARS;
        private int toolArgPreviewChars = DEFAULT_TOOL_ARG_PREVIEW_CHARS;
        private int toolResultEvictionTokens = DEFAULT_TOOL_RESULT_EVICTION_TOKENS;

        public Builder contextWindowTokens(int v) { this.contextWindowTokens = v; return this; }
        public Builder thresholdRatio(double v) { this.thresholdRatio = v; return this; }
        public Builder keepRatio(double v) { this.keepRatio = v; return this; }
        public Builder lastKeep(int v) { this.lastKeep = v; return this; }
        public Builder msgThreshold(int v) { this.msgThreshold = v; return this; }
        public Builder minConsecutiveToolMessages(int v) { this.minConsecutiveToolMessages = v; return this; }
        public Builder minCompressionTokens(int v) { this.minCompressionTokens = v; return this; }
        public Builder largePayloadTokens(int v) { this.largePayloadTokens = v; return this; }
        public Builder offloadPreviewChars(int v) { this.offloadPreviewChars = v; return this; }
        public Builder toolArgPreviewChars(int v) { this.toolArgPreviewChars = v; return this; }
        public Builder toolResultEvictionTokens(int v) { this.toolResultEvictionTokens = v; return this; }

        public ContextPolicy build() {
            return new ContextPolicy(
                    contextWindowTokens, thresholdRatio, keepRatio,
                    lastKeep, msgThreshold,
                    minConsecutiveToolMessages, minCompressionTokens,
                    largePayloadTokens, offloadPreviewChars,
                    toolArgPreviewChars, toolResultEvictionTokens
            );
        }
    }
}
