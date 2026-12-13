package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.background.BackgroundTask;
import com.agentx.ai.core.background.BackgroundTaskRegistry;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import com.agentx.ai.core.memory.util.MemoryInjector;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.model.ThinkingMode;
import com.agentx.ai.core.prompt.PromptConstants;
import com.agentx.ai.core.tools.toolsearch.DeferredToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.converter.BeanOutputConverter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 消息构建器 — 构建初始消息列表并记录新消息边界。
 * 历史从 SessionMessageStore 加载完整消息链（含 ToolCall/ToolResponse）。
 *
 * @author bigchui
 */
public class LoopMessageBuilder {

    private static final Logger log = LoggerFactory.getLogger(LoopMessageBuilder.class);

    private final String instructions;
    private final SessionMessageStore sessionMessageStore;
    private final MemoryInjector memoryInjector;
    private final ThinkingMode thinkingMode;
    private final DeferredToolRegistry deferredToolRegistry;
    private final boolean todoWriteEnabled;
    private final boolean enableSession;
    private final String agentKey;
    /** 后台任务登记表（null 表示未启用延迟工具后台化）：每轮开场检查投递已完成任务结果。 */
    private final BackgroundTaskRegistry backgroundRegistry;

    public LoopMessageBuilder(String instructions, SessionMessageStore sessionMessageStore,
                              MemoryInjector memoryInjector, ThinkingMode thinkingMode,
                              DeferredToolRegistry deferredToolRegistry,
                              boolean todoWriteEnabled, boolean enableSession, String agentKey) {
        this(instructions, sessionMessageStore, memoryInjector, thinkingMode,
                deferredToolRegistry, todoWriteEnabled, enableSession, agentKey, null);
    }

    public LoopMessageBuilder(String instructions, SessionMessageStore sessionMessageStore,
                              MemoryInjector memoryInjector, ThinkingMode thinkingMode,
                              DeferredToolRegistry deferredToolRegistry,
                              boolean todoWriteEnabled, boolean enableSession, String agentKey,
                              BackgroundTaskRegistry backgroundRegistry) {
        this.instructions = instructions;
        this.sessionMessageStore = sessionMessageStore;
        this.memoryInjector = memoryInjector;
        this.thinkingMode = thinkingMode;
        this.deferredToolRegistry = deferredToolRegistry;
        this.todoWriteEnabled = todoWriteEnabled;
        this.enableSession = enableSession;
        this.agentKey = agentKey != null ? agentKey : "master";
        this.backgroundRegistry = backgroundRegistry;
    }

    /**
     * 构建初始消息列表，返回消息列表与新消息起点索引。
     * newMsgStartIndex 标记本次调用新增消息的边界，终态批量落库时据此切片。
     */
    public BuiltMessages buildInitialMessages(String query, RunnableParams params) {
        List<Message> messages = new ArrayList<>();

        // 1. 系统提示词
        String systemPrompt = "";
        if (instructions != null && !instructions.isBlank()) {
            systemPrompt = instructions;
        }
        systemPrompt = appendSection(systemPrompt, memoryInjector.buildMemorySection(params, query));

        String customParamSection = buildCustomParamSection(params);
        if (!customParamSection.isEmpty()) {
            systemPrompt = systemPrompt + customParamSection;
        }
        if (deferredToolRegistry != null) {
            systemPrompt = appendSection(systemPrompt, PromptConstants.TOOL_SEARCH_GUIDANCE);
        }
        if (todoWriteEnabled) {
            systemPrompt = appendSection(systemPrompt, PromptConstants.TODO_WRITE_GUIDANCE);
        }
        if (!systemPrompt.isEmpty()) {
            messages.add(new SystemMessage(systemPrompt));
        }

        // 2. 历史消息链（优先 working_messages 压缩视图，回退 original_messages）
        String conversationId = params != null ? params.getConversationId() : null;
        if (enableSession && sessionMessageStore != null && conversationId != null) {
            List<Message> history = sessionMessageStore.getMessages(conversationId, agentKey, "working_messages");
            if (history.isEmpty()) {
                history = sessionMessageStore.getMessages(conversationId, agentKey, "original_messages");
            }
            for (Message msg : history) {
                if (!(msg instanceof SystemMessage)) {
                    messages.add(msg);
                }
            }
        }

        // 3. 边界标记：此前的消息为历史/背景，此后为本轮新增（含开场检查注入的后台任务结果）
        int newMsgStartIndex = messages.size();

        // 4. 开场检查（仅 master 轮）：该会话若有已完成未投递的后台任务，结果以 user 消息身份注入本轮对话
        // （随终态落库，成为后续轮次的历史；投递一次即标记，不会重复注入）。
        // 投递归会话属主：子 Agent 与父会话共享 conversationId 但对话上下文彼此独立，
        // 不参与开场投递，避免抢走主会话的未投递结果（子 Agent 要结果用 wait_tasks 取走）
        if (backgroundRegistry != null && conversationId != null && "master".equals(agentKey)) {
            List<BackgroundTask> undelivered = backgroundRegistry.drainCompleted(conversationId);
            if (!undelivered.isEmpty()) {
                log.info("[BackgroundTask] 开场检查注入已完成任务结果: conversationId={}, count={}",
                        conversationId, undelivered.size());
                messages.add(new UserMessage(backgroundRegistry.formatResults(undelivered)));
            }
        }

        // 5. 当前用户问题
        String userContent = query;
        if (params != null && params.getOutputType() != null) {
            BeanOutputConverter<?> converter = new BeanOutputConverter<>(
                    params.getOutputType().toTypeReference()
            );
            userContent = userContent + "\n" + converter.getFormat();
        }
        if (thinkingMode == ThinkingMode.DISABLED) {
            userContent = userContent + "\n<no_think>";
        }
        messages.add(new UserMessage(userContent));

        return new BuiltMessages(messages, newMsgStartIndex);
    }

    private String buildCustomParamSection(RunnableParams params) {
        if (params == null || params.getCustomParams() == null || params.getCustomParams().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n## 系统参数（LLM 可见）\n");
        for (Map.Entry<String, Object> entry : params.getCustomParams().entrySet()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
        }
        return sb.toString();
    }

    private static String appendSection(String base, String section) {
        if (section == null || section.isEmpty()) {
            return base;
        }
        return base.isEmpty() ? section : base + "\n\n" + section;
    }
}
