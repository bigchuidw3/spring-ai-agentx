package com.agentx.ai.core.context;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;

import java.util.List;
import java.util.function.IntSupplier;

/**
 * 上下文压力估算器：把「消息估算」升级为「全口径请求压力」估算。
 *
 * <p>LLM 实际收到的 prompt = 消息 + 工具 schema + 模板特殊 token，压缩是调用前的操作，
 * 无法精确预知，只能分层逼近：
 * <ol>
 *   <li><b>消息部分</b>：{@link TokenEstimator} 逐轮估算（消息动态变化，只能估）；</li>
 *   <li><b>工具 schema（静态开销）</b>：schema 每轮原样发送且框架自己持有，
 *       通过 {@code schemaTokensSupplier} 注入（懒计算 + 缓存），不依赖调用方手工配置；</li>
 *   <li><b>校准偏差</b>：每轮 LLM 响应回灌真实 {@code usage.prompt_tokens}，
 *       与当时的全口径估算求差。真实值覆盖全部组成部分，差值即「此前估算的整体低估量」；
 *       校准后历史部分与 usage 对齐，残余误差只剩最近一轮新消息的估算误差。</li>
 * </ol>
 *
 * <p>校准偏差只增不减（取历史最大正偏差）：低估由偏差一次性补齐（自愈）；
 * 系统性高估无法补偿（偏差为负时保持 0，门禁会永久性提前压缩），
 * 因此估算系数取官方口径而非刻意偏高。
 *
 * @author bigchui
 */
public final class ContextPressure {

    private static final Logger log = LoggerFactory.getLogger(ContextPressure.class);

    /** 工具 schema token 供给源（静态开销的扩展点，由宿主按实际工具集实现） */
    private final IntSupplier schemaTokensSupplier;

    /** schema 估算缓存（-1 表示未计算；schema 是静态的，进程内算一次即可） */
    private volatile int cachedSchemaTokens = -1;

    /** usage 校准出的残余低估偏差（token），非负，只增不减 */
    private volatile int calibrationBias = 0;

    public ContextPressure(IntSupplier schemaTokensSupplier) {
        this.schemaTokensSupplier = schemaTokensSupplier;
    }

    /**
     * 静态开销（token）：工具 schema + 校准偏差。
     * 压缩预算 = 门禁阈值 − 静态开销，消息可用空间随之自动收缩。
     */
    public int extraTokens() {
        return schemaTokens() + calibrationBias;
    }

    /**
     * 全口径压力估算：消息估算 + 静态开销。
     * 所有压缩触发/收敛判断应以该值对齐 {@code tokenThreshold}。
     */
    public int estimate(List<Message> messages) {
        return TokenEstimator.estimateTokens(messages) + extraTokens();
    }

    /**
     * usage 校准：LLM 响应的真实 {@code prompt_tokens} 回灌。
     *
     * @param sentMessages        本次实际发送的消息列表（追加本轮回复前调用）
     * @param measuredPromptTokens 响应中的真实 prompt_tokens（&le;0 视为不可用，跳过）
     */
    public void calibrate(List<Message> sentMessages, int measuredPromptTokens) {
        if (measuredPromptTokens <= 0 || sentMessages == null || sentMessages.isEmpty()) {
            return;
        }
        int schema = schemaTokens();
        int estimated = TokenEstimator.estimateTokens(sentMessages) + schema;
        int residual = measuredPromptTokens - estimated;
        // INFO 仅在偏差破纪录（bias 实际更新）时打印；其余轮次 DEBUG 可查
        if (residual > calibrationBias) {
            log.info("[ContextPressure] calibration: measured={} messages={} schema={} residual={} bias={}->{}",
                    measuredPromptTokens, estimated - schema, schema, residual, calibrationBias, residual);
            calibrationBias = residual;
        } else {
            log.debug("[ContextPressure] calibration: measured={} messages={} schema={} residual={} bias={}",
                    measuredPromptTokens, estimated - schema, schema, residual, calibrationBias);
        }
    }

    private int schemaTokens() {
        if (cachedSchemaTokens < 0) {
            int tokens = 0;
            try {
                tokens = schemaTokensSupplier != null ? schemaTokensSupplier.getAsInt() : 0;
            } catch (Exception e) {
                log.warn("[ContextPressure] schema token estimate failed, treat as 0: {}", e.getMessage());
            }
            cachedSchemaTokens = Math.max(0, tokens);
        }
        return cachedSchemaTokens;
    }
}
