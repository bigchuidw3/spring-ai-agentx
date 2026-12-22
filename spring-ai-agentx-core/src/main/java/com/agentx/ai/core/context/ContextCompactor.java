package com.agentx.ai.core.context;

import com.agentx.ai.core.context.compress.CompactionTracer;
import com.agentx.ai.core.context.compress.CompressionContext;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import com.agentx.ai.core.trace.TraceManager;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * 上下文压缩器（v1.2 重构责任链语义）。
 * 每轮 LLM 调用前由 AgentLoopExecutor 调用，按策略链顺序尝试压缩。
 * 任一策略压缩成功后复测 token：仍超阈值则继续执行后续策略（渐进加压），低于阈值即终止。
 * 链跑完仍超限时输出 WARN——仅剩物理无解场景（最小保留集本身超过模型窗口）。
 *
 * @author bigchui
 */
public class ContextCompactor {

    private static final Logger log = LoggerFactory.getLogger(ContextCompactor.class);

    private final ContextPolicy policy;
    private final ChatModel chatModel;
    private final OffloadStore offloadStore;
    private final SessionMessageStore sessionMessageStore;
    private final List<CompressionStrategy> strategies;
    private final LlmSummarizer summarizer;
    private final String agentKey;
    private final CompactionTracer tracer;
    /**
     * 全口径压力估算（工具 schema + usage 校准）。null 时退化为纯消息口径。
     */
    private final ContextPressure pressure;

    public ContextCompactor(ContextPolicy policy, ChatModel chatModel,
                            OffloadStore offloadStore, SessionMessageStore sessionMessageStore,
                            List<CompressionStrategy> strategies, LlmSummarizer summarizer,
                            String agentKey, Tracer otelTracer) {
        this(policy, chatModel, offloadStore, sessionMessageStore, strategies,
                summarizer, agentKey, otelTracer, null);
    }

    public ContextCompactor(ContextPolicy policy, ChatModel chatModel,
                            OffloadStore offloadStore, SessionMessageStore sessionMessageStore,
                            List<CompressionStrategy> strategies, LlmSummarizer summarizer,
                            String agentKey, Tracer otelTracer, ContextPressure pressure) {
        this.policy = policy;
        this.chatModel = chatModel;
        this.offloadStore = offloadStore;
        this.sessionMessageStore = sessionMessageStore;
        this.strategies = strategies != null ? strategies : new ArrayList<>();
        this.summarizer = summarizer;
        this.agentKey = agentKey != null ? agentKey : "master";
        this.tracer = new CompactionTracer(otelTracer);
        this.pressure = pressure;
    }

    /**
     * 主入口：执行策略链。任一策略压缩成功后复测 token，
     * 仍超 {@code tokenThreshold} 则继续走后续策略，低于阈值即终止并持久化 working_messages。
     * 消息数极少的会话（如 System + 超长 User）不再被入口拦截，交由外层门禁与 L5 兜底处理。
     */
    public void compact(List<Message> messages, String query,
                        String conversationId, long sessionId, String userId,
                        int round, TraceManager traceManager) {
        compact(messages, query, conversationId, sessionId, userId, round, traceManager, null);
    }

    /**
     * 主入口（含摘要用量回调）：本次压缩触发的摘要 LLM 调用（L5）是真实消耗，
     * 通过 {@code summaryUsageSink} 交回调用方累计，保证用量总账包含压缩成本。
     */
    public void compact(List<Message> messages, String query,
                        String conversationId, long sessionId, String userId,
                        int round, TraceManager traceManager,
                        BiConsumer<Long, Long> summaryUsageSink) {
        if (messages == null || strategies.isEmpty()) {
            return;
        }
        if (!outerGatePassed(messages)) {
            return;
        }
        doCompact(messages, query, conversationId, sessionId, userId, round, traceManager, summaryUsageSink);
    }

    /**
     * 强制压缩入口：绕过外层门禁。供 LLM 返回上下文超限错误后的重试前调用，
     * 把错误信号转化为强制压缩触发器（门禁阈值与模型窗口脱钩时的兜底）。
     */
    public void compactForced(List<Message> messages, String query,
                              String conversationId, long sessionId, String userId,
                              int round, TraceManager traceManager,
                              BiConsumer<Long, Long> summaryUsageSink) {
        if (messages == null || strategies.isEmpty()) {
            return;
        }
        doCompact(messages, query, conversationId, sessionId, userId, round, traceManager, summaryUsageSink);
    }

    private void doCompact(List<Message> messages, String query,
                           String conversationId, long sessionId, String userId,
                           int round, TraceManager traceManager,
                           BiConsumer<Long, Long> summaryUsageSink) {
        assertSolvable(messages);
        int beforeTokens = estimatePressure(messages);
        int beforeMessages = messages.size();

        CompressionContext ctx = new CompressionContext(
                messages, query, conversationId, sessionId, userId,
                policy, chatModel, offloadStore, pressure);

        long startTime = System.currentTimeMillis();
        try {
            for (CompressionStrategy strategy : strategies) {
                try {
                    if (!strategy.tryCompress(ctx)) {
                        continue;
                    }
                    int afterTokens = estimatePressure(messages);
                    int afterMessages = messages.size();
                    long durationMs = System.currentTimeMillis() - startTime;
                    log.info("[ContextCompactor] {} triggered compression: messages={} -> {}, tokens={} -> {}",
                            strategy.name(), beforeMessages, afterMessages, beforeTokens, afterTokens);
                    persistWorkingMessages(conversationId, sessionId, userId, messages);
                    tracer.record(traceManager, round, strategy.name(),
                            beforeTokens, afterTokens, beforeMessages, afterMessages,
                            ctx.getSummaryPromptTokens(), ctx.getSummaryCompletionTokens(), summarizer,
                            durationMs);
                    if (afterTokens < policy.tokenThreshold()) {
                        break;
                    }
                    log.info("[ContextCompactor] tokens={} still over threshold {} after {}, continuing chain",
                            afterTokens, policy.tokenThreshold(), strategy.name());
                    beforeTokens = afterTokens;
                    beforeMessages = afterMessages;
                } catch (ContextOverflowException e) {
                    // 物理无解信号必须向上透出终止本轮，不能当作单层压缩失败被吞掉
                    throw e;
                } catch (Exception e) {
                    log.warn("[ContextCompactor] {} failed, continuing chain: {}",
                            strategy.name(), e.getMessage());
                }
            }
        } finally {
            // 摘要调用的真实消耗已发生，即使后续策略抛出物理无解异常也必须回账
            if (summaryUsageSink != null && (ctx.getSummaryPromptTokens() > 0 || ctx.getSummaryCompletionTokens() > 0)) {
                summaryUsageSink.accept(ctx.getSummaryPromptTokens(), ctx.getSummaryCompletionTokens());
            }
        }

        int finalTokens = estimatePressure(messages);
        if (finalTokens >= policy.tokenThreshold()) {
            log.warn("[ContextCompactor] All strategies exhausted, tokens={} still >= threshold {}: "
                            + "minimal working set may exceed model window, expect upstream context-length errors",
                    finalTokens, policy.tokenThreshold());
        }
    }

    /**
     * 兼容入口：未提供 conversationId 时不持久化。
     */
    public void compact(List<Message> messages, String query) {
        compact(messages, query, null, 0L, null, 0, null);
    }

    public void compact(List<Message> messages) {
        compact(messages, null, null, 0L, null, 0, null);
    }

    /**
     * 外层门禁：消息数或全口径压力超限才进入策略链。
     * 使用独立 msgThreshold + tokenThreshold；lastKeep 只负责保护尾部，不参与触发。
     */
    private boolean outerGatePassed(List<Message> messages) {
        if (messages.size() >= policy.msgThreshold()) {
            return true;
        }
        return estimatePressure(messages) >= policy.tokenThreshold();
    }

    /**
     * 全口径压力估算：工具 schema 静态开销与 usage 校准偏差计入门禁口径，
     * 未接入压力估算器时退化为纯消息口径。
     */
    private int estimatePressure(List<Message> messages) {
        return pressure != null ? pressure.estimate(messages) : TokenEstimator.estimateTokens(messages);
    }

    /**
     * usage 校准入口：每轮 LLM 响应的真实 prompt_tokens 回灌（发送消息列表，追加回复前调用）。
     */
    public void calibrate(List<Message> sentMessages, int measuredPromptTokens) {
        if (pressure != null) {
            pressure.calibrate(sentMessages, measuredPromptTokens);
        }
    }

    /**
     * 物理无解守卫：System 段或单条用户消息本身达到门禁预算时，压缩链在数学上不可能收敛，
     * 直接抛出 {@link ContextOverflowException} 终止本轮，向上层透出明确错误。
     * 预算 = 门禁阈值 − 静态开销（工具 schema 等不归消息管的部分先扣除）。
     * <ul>
     *   <li>System 段超限：agent 定义过大，属配置问题，应精简提示词或更换更大窗口的模型；</li>
     *   <li>用户消息超限：输入本身超出预算，应在应用层引导走文件上传 / 分片读取工具；
     *       工具响应与 assistant 消息不在此列——预览化对它们是有效的压缩手段。</li>
     * </ul>
     */
    private void assertSolvable(List<Message> messages) {
        int threshold = Math.max(1, policy.tokenThreshold()
                - (pressure != null ? pressure.extraTokens() : 0));
        int conversationStart = 0;
        while (conversationStart < messages.size()
                && messages.get(conversationStart) instanceof SystemMessage) {
            conversationStart++;
        }
        int systemTokens = TokenEstimator.estimateTokens(messages.subList(0, conversationStart));
        if (systemTokens >= threshold) {
            throw new ContextOverflowException(
                    "System prompt tokens=" + systemTokens + " >= budget threshold=" + threshold
                            + ", agent definition itself exceeds compression budget: "
                            + "reduce the system prompt or switch to a larger context window");
        }
        for (int i = conversationStart; i < messages.size(); i++) {
            Message msg = messages.get(i);
            if (msg instanceof UserMessage) {
                int tokens = TokenEstimator.estimateTokens(msg);
                if (tokens >= threshold) {
                    throw new ContextOverflowException(
                            "User message tokens=" + tokens + " >= budget threshold=" + threshold
                                    + " at index=" + i + ": single input exceeds compression budget, "
                                    + "guide the user to upload files or use chunked reading tools instead");
                }
            }
        }
    }

    /**
     * 压缩发生时把当前 messages 视图覆盖写到 working_messages。
     */
    private void persistWorkingMessages(String conversationId, long sessionId, String userId, List<Message> messages) {
        if (conversationId == null || sessionMessageStore == null) {
            return;
        }
        try {
            sessionMessageStore.replaceMessages(
                    conversationId, agentKey, sessionId, userId, "working_messages", messages,
                    null, null, LocalDateTime.now());
        } catch (Exception e) {
            log.warn("[ContextCompactor] Failed to persist working_messages: {}", e.getMessage());
        }
    }

    public List<CompressionStrategy> strategies() {
        return strategies;
    }
}
