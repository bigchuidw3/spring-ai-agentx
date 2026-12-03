package com.agentx.ai.core.context.compress;

import com.agentx.ai.core.stage.ThinkTagParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.StreamingChatModel;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * LLM 摘要调用封装（L5 全局兜底使用）。
 * 统一处理 think 标签剥离与失败回退。
 *
 * @author bigchui
 */
public class LlmSummarizer {

    private static final Logger log = LoggerFactory.getLogger(LlmSummarizer.class);

    /**
     * 摘要调用超时（秒）：上游流静默悬挂（连接不断、数据不来）时 HTTP 读超时可能兜不住，
     * 必须在框架层设界——超时后走降级路径，不让整轮无限期卡死。
     */
    private static final Duration SUMMARY_TIMEOUT = Duration.ofSeconds(120);

    private final ChatModel chatModel;

    /** 摘要调用的 token 用量（从流末帧 / 非流式响应 usage 提取，供 COMPACT trace 记录摘要 LLM 调用） */
    private int lastPromptTokens = 0;
    private int lastCompletionTokens = 0;
    /** 最近一次摘要调用的真实输入/输出（供 trace 记录完整入参出参） */
    private String lastSystemPrompt;
    private String lastUserPrompt;
    private String lastSummary;
    /** 最近一次摘要 LLM 调用的耗时（毫秒），供 trace 记录 */
    private long lastDurationMs;

    public LlmSummarizer(ChatModel chatModel) {
        this.chatModel = chatModel;
    }

    /**
     * 调用 LLM 生成摘要。
     *
     * @param systemPrompt 系统提示词（定义摘要风格与约束）
     * @param userPrompt   用户提示词（含待压缩原文）
     * @return 摘要文本；失败返回 null
     */
    public String summarize(String systemPrompt, String userPrompt) {
        this.lastSystemPrompt = systemPrompt;
        this.lastUserPrompt = userPrompt;
        long start = System.currentTimeMillis();
        try {
            Prompt prompt = new Prompt(List.of(
                    new SystemMessage(systemPrompt),
                    new UserMessage(userPrompt)));
            // 优先走流式接口：规避非流式 RestClient 的读超时，并从末帧拿到 usage 计入成本；
            // 不支持流式的模型回退到 call()（通用性兜底）。
            // timeout 设界防流悬挂：超时异常被 catch 转 null，走降级重建
            List<ChatResponse> chunks = (chatModel instanceof StreamingChatModel streamingModel)
                    ? streamingModel.stream(prompt).timeout(SUMMARY_TIMEOUT).collectList().block()
                    : List.of(chatModel.call(prompt));
            StringBuilder text = new StringBuilder();
            ChatResponse last = null;
            for (ChatResponse chunk : chunks) {
                if (chunk != null && chunk.getResult() != null && chunk.getResult().getOutput() != null) {
                    String t = chunk.getResult().getOutput().getText();
                    if (t != null) {
                        text.append(t);
                    }
                }
                last = chunk;
            }
            String summary = ThinkTagParser.stripThinkTags(text.toString());
            if (isTruncatedByLength(last)) {
                // 输出被长度上限截断的半截摘要不进上下文：返回 null 走降级路径
                log.warn("[LlmSummarizer] Summary truncated by output length limit, rejected to degraded path");
                this.lastSummary = null;
                this.lastPromptTokens = 0;
                this.lastCompletionTokens = 0;
                return null;
            }
            this.lastSummary = summary;
            if (last != null && last.getMetadata() != null && last.getMetadata().getUsage() != null) {
                var usage = last.getMetadata().getUsage();
                this.lastPromptTokens = usage.getPromptTokens();
                this.lastCompletionTokens = usage.getCompletionTokens();
            }
            log.debug("[LlmSummarizer] summary generated: inputChars={}, outputChars={}",
                    userPrompt != null ? userPrompt.length() : 0,
                    summary != null ? summary.length() : 0);
            return summary;
        } catch (Exception e) {
            this.lastSummary = null;
            this.lastPromptTokens = 0;
            this.lastCompletionTokens = 0;
            log.warn("[LlmSummarizer] LLM call failed: {}", e.getMessage());
            return null;
        } finally {
            this.lastDurationMs = System.currentTimeMillis() - start;
        }
    }

    public int getLastPromptTokens() {
        return lastPromptTokens;
    }

    public int getLastCompletionTokens() {
        return lastCompletionTokens;
    }

    public String getLastSystemPrompt() {
        return lastSystemPrompt;
    }

    public String getLastUserPrompt() {
        return lastUserPrompt;
    }

    public String getLastSummary() {
        return lastSummary;
    }

    public long getLastDurationMs() {
        return lastDurationMs;
    }

    /**
     * 判断末帧 finish reason 是否为输出被长度上限截断（半截摘要不可信）。
     * 兼容各家命名：LENGTH / length / max_tokens / max_output_tokens 等。
     */
    private static boolean isTruncatedByLength(ChatResponse last) {
        if (last == null || last.getResult() == null || last.getResult().getMetadata() == null) {
            return false;
        }
        String finish = last.getResult().getMetadata().getFinishReason();
        if (finish == null) {
            return false;
        }
        String f = finish.toLowerCase(Locale.ROOT);
        return f.contains("length") || f.contains("max_token") || f.contains("max_output");
    }

    /**
     * 将消息列表序列化为 LLM 可读的对话文本。
     */
    public static String buildConversationText(List<Message> messages) {
        return buildConversationText(messages, Integer.MAX_VALUE);
    }

    /**
     * 将消息列表序列化为 LLM 可读的对话文本，单条消息渲染结果截断至 maxCharsPerMessage。
     * 保证摘要输入规模有界（L5 全局兜底使用），防止摘要调用自身超窗。
     */
    public static String buildConversationText(List<Message> messages, int maxCharsPerMessage) {
        StringBuilder sb = new StringBuilder();
        for (Message msg : messages) {
            sb.append("[").append(msg.getMessageType()).append("] ");
            String text = extractText(msg);
            if (text.length() > maxCharsPerMessage) {
                text = text.substring(0, maxCharsPerMessage) + "...[已截断]";
            }
            sb.append(text);
            sb.append("\n\n");
        }
        return sb.toString();
    }

    private static String extractText(Message msg) {
        if (msg instanceof org.springframework.ai.chat.messages.AssistantMessage am) {
            StringBuilder sb = new StringBuilder();
            if (am.getText() != null) {
                sb.append(am.getText());
            }
            if (am.getToolCalls() != null) {
                for (var tc : am.getToolCalls()) {
                    sb.append("\n[ToolCall: ").append(tc.name())
                      .append(" args=").append(tc.arguments()).append("]");
                }
            }
            return sb.toString();
        }
        if (msg instanceof org.springframework.ai.chat.messages.ToolResponseMessage trm) {
            StringBuilder sb = new StringBuilder();
            for (var resp : trm.getResponses()) {
                if (resp.responseData() != null) {
                    sb.append(resp.responseData());
                }
            }
            return sb.toString();
        }
        return msg.getText() != null ? msg.getText() : "";
    }
}
