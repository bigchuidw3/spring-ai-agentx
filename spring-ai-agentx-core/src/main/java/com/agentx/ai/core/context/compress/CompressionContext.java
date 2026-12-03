package com.agentx.ai.core.context.compress;

import com.agentx.ai.core.context.ContextPolicy;
import com.agentx.ai.core.context.ContextPressure;
import com.agentx.ai.core.context.TokenEstimator;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;

import java.util.List;

/**
 * 单次压缩调用的上下文。每轮 LLM 调用前由 ContextCompactor 构造一次。
 * 策略通过修改 messages 列表产生压缩效果，通过 offloadStore 持久化被替换出的原文。
 *
 * @author bigchui
 */
public class CompressionContext {

    private final List<Message> messages;
    private final String query;
    private final String conversationId;
    private final long sessionId;
    private final String userId;
    private final ContextPolicy policy;
    private final ChatModel chatModel;
    private final OffloadStore offloadStore;
    /** 全口径压力估算（工具 schema + usage 校准），null 时退化为纯消息口径 */
    private final ContextPressure pressure;

    /** 本轮 compact 中摘要 LLM 调用（L5 全局兜底）的累计 token，供 COMPACT trace 记录摘要调用 */
    private long summaryPromptTokens = 0;
    private long summaryCompletionTokens = 0;

    public CompressionContext(List<Message> messages, String query,
                              String conversationId, long sessionId, String userId,
                              ContextPolicy policy, ChatModel chatModel,
                              OffloadStore offloadStore) {
        this(messages, query, conversationId, sessionId, userId,
                policy, chatModel, offloadStore, null);
    }

    public CompressionContext(List<Message> messages, String query,
                              String conversationId, long sessionId, String userId,
                              ContextPolicy policy, ChatModel chatModel,
                              OffloadStore offloadStore, ContextPressure pressure) {
        this.messages = messages;
        this.query = query;
        this.conversationId = conversationId;
        this.sessionId = sessionId;
        this.userId = userId;
        this.policy = policy;
        this.chatModel = chatModel;
        this.offloadStore = offloadStore;
        this.pressure = pressure;
    }

    public List<Message> messages() {
        return messages;
    }

    public String query() {
        return query;
    }

    public String conversationId() {
        return conversationId;
    }

    public long sessionId() {
        return sessionId;
    }

    public String userId() {
        return userId;
    }

    public ContextPolicy policy() {
        return policy;
    }

    public ChatModel chatModel() {
        return chatModel;
    }

    public OffloadStore offloadStore() {
        return offloadStore;
    }

    /**
     * 全口径压力估算：与门禁阈值同口径的消息 token 估算
     * （含工具 schema 静态开销与 usage 校准偏差；未接入压力估算器时为纯消息口径）。
     */
    public int estimatePressure() {
        return pressure != null ? pressure.estimate(messages) : TokenEstimator.estimateTokens(messages);
    }

    /**
     * 静态开销（token）：工具 schema + 校准偏差。预算类计算应先扣除。
     */
    public int extraTokens() {
        return pressure != null ? pressure.extraTokens() : 0;
    }

    public boolean hasOffloadStore() {
        return offloadStore != null && conversationId != null;
    }

    /**
     * 最近一条 UserMessage 的索引，作为历史轮次与当前任务的分界。
     * 没有任何 UserMessage 时返回 -1。
     */
    public int latestUserMsgIndex() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 历史轮次区域的扫描上界（exclusive）。
     * 受 lastKeep 保护：最末 lastKeep 条消息不进入历史扫描区。
     */
    public int historicalScanEnd(int lastKeep) {
        int latestUser = latestUserMsgIndex();
        if (latestUser < 0) {
            return Math.max(0, messages.size() - lastKeep);
        }
        int protectedStart = Math.max(0, messages.size() - lastKeep);
        return Math.min(latestUser, protectedStart);
    }

    public void accumulateSummaryTokens(long promptTokens, long completionTokens) {
        this.summaryPromptTokens += promptTokens;
        this.summaryCompletionTokens += completionTokens;
    }

    public long getSummaryPromptTokens() {
        return summaryPromptTokens;
    }

    public long getSummaryCompletionTokens() {
        return summaryCompletionTokens;
    }
}
