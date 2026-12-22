package com.agentx.ai.core.agent.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.agentx.ai.core.background.BackgroundTaskRegistry;
import com.agentx.ai.core.exception.AgentErrorCode;
import com.agentx.ai.core.exception.AgentException;
import com.agentx.ai.core.context.ContextCompactor;
import com.agentx.ai.core.context.ContextOverflowException;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.interrupt.PauseStateStore;
import com.agentx.ai.core.interrupt.SafePoint;
import com.agentx.ai.core.interrupt.PauseReason;
import com.agentx.ai.core.model.AgentResult;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.PendingToolCall;
import com.agentx.ai.core.advisors.PauseAdvisor;
import com.agentx.ai.core.advisors.RequestLoggingAdvisor;
import com.agentx.ai.core.model.PauseState;
import com.agentx.ai.core.prompt.PromptConstants;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.model.ThinkingMode;
import com.agentx.ai.core.hook.AgentHook;
import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.hook.AfterCallEvent;
import com.agentx.ai.core.hook.AfterReasoningEvent;
import com.agentx.ai.core.hook.BeforeCallEvent;
import com.agentx.ai.core.hook.BeforeReasoningEvent;
import com.agentx.ai.core.hook.ErrorEvent;
import com.agentx.ai.core.stage.AgentRuntimeContext;
import com.agentx.ai.core.stage.ThinkTagParser;
import com.agentx.ai.core.task.TaskBoardStore;
import com.agentx.ai.core.utils.JsonRepairUtil;

import com.agentx.ai.core.memory.LongTermMemoryManager;
import com.agentx.ai.core.memory.store.ConversationStore;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import com.agentx.ai.core.tools.toolsearch.DeferredToolRegistry;
import io.micrometer.observation.ObservationRegistry;
import com.agentx.ai.core.memory.util.MemoryInjector;
import com.agentx.ai.core.memory.util.MemoryPersistor;
import com.agentx.ai.core.trace.TraceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.lang.Nullable;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks.EmitResult;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Agent ReAct 循环执行器：多轮迭代调用 LLM、执行工具，直到产出最终答案或达到上限。
 * 要求 ChatClient 配置 internalToolExecutionEnabled(false)，工具调用由本类控制。
 *
 * @author bigchui
 */
public class AgentLoopExecutor {

    private static final Logger log = LoggerFactory.getLogger(AgentLoopExecutor.class);

    /**
     * 最大循环轮次。
     */
    private final int maxRounds;
    private final int maxRetries;
    private final Map<String, ToolCallback> toolMap;
    private final String askUserToolName;
    private final AgentTaskManager taskManager;
    private final MemoryInjector memoryInjector;
    private final LoopMessageBuilder messageBuilder;
    private final HookManager hookManager;
    private final ThinkingMode thinkingMode;
    private final ThinkingModeProcessor thinkingModeProcessor;
    private final ToolCallExecutor toolCallExecutor;
    private final LlmInvoker llmInvoker;
    /**
     * 上下文压缩器（可选）。LLM 返回上下文超限错误时，重试前强制执行一次压缩（绕过外层门禁）。
     */
    private final ContextCompactor contextCompactor;
    /**
     * 会话/Trace/暂停状态的持久化入口，集中所有落库副作用。
     */
    private final SessionPersister sessionPersister;
    /** 消息分区归属：master / 子 agent 名。 */
    private final String agentKey;

    /** 后台任务登记表（null 表示未启用延迟工具后台化），供会话空闲补投递判定使用。 */
    private final BackgroundTaskRegistry backgroundRegistry;

    /**
     * 会话空闲补投递钩子（可选）：主轮正常结束后若仍有未投递的后台任务结果，触发宿主唤醒回调开唤醒轮。
     * 与任务完成回调互补——完成回调覆盖「任务完成时会话空闲」，本钩子覆盖「任务完成时会话正忙」。
     */
    private final Consumer<String> streamEndWakeup;

    /**
     * 每次执行（stream/call）独立创建，跟踪当前轮阶段以支持用户主动中断。
     */
    private InterruptContext interruptContext;

    /**
     * 本次执行注册到的任务身份。工具完成回调据此判断本执行是否仍存活
     * （identity 比较，同会话后续新执行不影响本判断）。
     */
    private volatile AgentTaskManager.TaskInfo currentTask;

    private AgentLoopExecutor(Builder builder) {
        this.maxRounds = builder.maxRounds;
        this.maxRetries = builder.maxRetries;
        this.askUserToolName = builder.askUserToolName;
        this.agentKey = builder.agentKey;
        this.taskManager = builder.taskManager;
        this.thinkingMode = builder.thinkingMode;
        this.thinkingModeProcessor = new ThinkingModeProcessor(builder.thinkingMode);

        DeferredToolRegistry.Session deferredToolSession = builder.deferredToolRegistry != null
                ? builder.deferredToolRegistry.createSession()
                : null;
        List<Advisor> advisors = builder.advisors != null ? List.copyOf(builder.advisors) : List.of();
        List<ToolCallback> alwaysLoadTools = builder.tools != null ? List.copyOf(builder.tools) : List.of();
        this.hookManager = builder.hooks != null && !builder.hooks.isEmpty()
                ? new HookManager(builder.hooks)
                : HookManager.EMPTY;

        // 构建 tool lookup Map（包含所有工具：alwaysLoad + deferred）
        Map<String, ToolCallback> map = new HashMap<>();
        if (builder.tools != null) {
            for (ToolCallback t : builder.tools) {
                map.put(t.getToolDefinition().name(), t);
            }
        }
        if (builder.deferredToolRegistry != null) {
            for (Map.Entry<String, ToolCallback> entry : builder.deferredToolRegistry.getAllDeferredTools().entrySet()) {
                map.put(entry.getKey(), entry.getValue());
            }
            ToolCallback searchCallback = deferredToolSession.getToolSearchCallback();
            map.put(searchCallback.getToolDefinition().name(), searchCallback);
        }
        this.toolMap = map;

        // LLM 调用器
        this.llmInvoker = new LlmInvoker(builder.chatClient, builder.chatModel,
                builder.maxRetries, advisors, alwaysLoadTools,
                builder.deferredToolRegistry, deferredToolSession, builder.observationRegistry);
        this.contextCompactor = builder.contextCompactor;

        // 记忆注入器（对话开始时加载）
        this.memoryInjector = new MemoryInjector(builder.longTermMemoryManager);

        // 记忆持久化器（委托给 SessionPersister 使用）
        MemoryPersistor memoryPersistor = new MemoryPersistor(builder.longTermMemoryManager);

        // 会话/Trace/暂停状态 统一持久化入口
        this.sessionPersister = new SessionPersister(
                builder.enableSession, builder.enableTrace,
                builder.conversationStore, builder.sessionMessageStore,
                builder.traceStore, builder.stateStore, memoryPersistor,
                builder.agentKey,
                builder.agentName,
                builder.parentSessionId, builder.parentToolCallId);

        // 消息构建器
        boolean hasTodoWrite = map.containsKey("TodoWrite");
        this.messageBuilder = new LoopMessageBuilder(
                builder.instructions, builder.sessionMessageStore,
                memoryInjector, builder.thinkingMode, builder.deferredToolRegistry,
                hasTodoWrite, builder.enableSession, builder.agentKey,
                builder.backgroundRegistry);

        // 工具调用执行器
        this.toolCallExecutor = new ToolCallExecutor(toolMap, new ObjectMapper(),
                builder.askUserToolName, hookManager, builder.offloadStore, builder.toolResultEvictionTokens,
                builder.taskBoardStore, builder.backgroundRegistry, builder.backgroundStageTimeoutMs);
        this.backgroundRegistry = builder.backgroundRegistry;
        this.streamEndWakeup = builder.streamEndWakeup;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private ChatClient chatClient;
        private int maxRounds = 100;
        private List<ToolCallback> tools;
        private AgentTaskManager taskManager;
        private SessionMessageStore sessionMessageStore;
        private ConversationStore conversationStore;
        private String instructions;
        private ChatModel chatModel;
        private LongTermMemoryManager longTermMemoryManager;
        private boolean enableSession = true;
        private boolean enableTrace = true;
        private String agentKey = "master";
        private String agentName;
        private String parentSessionId;
        private String parentToolCallId;
        private String askUserToolName;
        private List<AgentHook> hooks;
        private ThinkingMode thinkingMode = ThinkingMode.DISABLED;
        private int maxRetries = 3;
        private ContextCompactor contextCompactor;
        private DeferredToolRegistry deferredToolRegistry;
        private List<Advisor> advisors;
        private TraceStore traceStore;
        private PauseStateStore stateStore;
        private ObservationRegistry observationRegistry;
        private OffloadStore offloadStore;
        private int toolResultEvictionTokens;
        private TaskBoardStore taskBoardStore;
        private BackgroundTaskRegistry backgroundRegistry;
        private long backgroundStageTimeoutMs;
        private Consumer<String> streamEndWakeup;

        /** 会话空闲补投递钩子：主轮正常结束且仍有未投递后台任务结果时触发（参数为 conversationId）。 */
        public Builder streamEndWakeup(Consumer<String> v) {
            this.streamEndWakeup = v;
            return this;
        }

        public Builder chatClient(ChatClient v) {
            this.chatClient = v;
            return this;
        }

        public Builder maxRounds(int v) {
            this.maxRounds = v;
            return this;
        }

        public Builder tools(List<ToolCallback> v) {
            this.tools = v;
            return this;
        }

        public Builder taskManager(AgentTaskManager v) {
            this.taskManager = v;
            return this;
        }

        public Builder sessionMessageStore(SessionMessageStore v) {
            this.sessionMessageStore = v;
            return this;
        }

        public Builder conversationStore(ConversationStore v) {
            this.conversationStore = v;
            return this;
        }

        public Builder instructions(String v) {
            this.instructions = v;
            return this;
        }

        public Builder longTermMemoryManager(LongTermMemoryManager v) {
            this.longTermMemoryManager = v;
            return this;
        }

        public Builder chatModel(ChatModel v) {
            this.chatModel = v;
            return this;
        }

        public Builder observationRegistry(ObservationRegistry v) {
            this.observationRegistry = v;
            return this;
        }

        public Builder offloadStore(OffloadStore v) {
            this.offloadStore = v;
            return this;
        }

        public Builder toolResultEvictionTokens(int v) {
            this.toolResultEvictionTokens = v;
            return this;
        }

        public Builder taskBoardStore(TaskBoardStore v) {
            this.taskBoardStore = v;
            return this;
        }

        public Builder backgroundRegistry(BackgroundTaskRegistry v) {
            this.backgroundRegistry = v;
            return this;
        }

        public Builder backgroundStageTimeoutMs(long v) {
            this.backgroundStageTimeoutMs = v;
            return this;
        }

        public Builder enableSession(boolean v) {
            this.enableSession = v;
            return this;
        }

        public Builder enableTrace(boolean v) {
            this.enableTrace = v;
            return this;
        }

        public Builder agentKey(String v) {
            this.agentKey = v;
            return this;
        }

        public Builder agentName(String v) {
            this.agentName = v;
            return this;
        }

        public Builder parentSessionId(String v) {
            this.parentSessionId = v;
            return this;
        }

        public Builder parentToolCallId(String v) {
            this.parentToolCallId = v;
            return this;
        }

        public Builder askUserToolName(String v) {
            this.askUserToolName = v;
            return this;
        }

        public Builder hooks(List<AgentHook> v) {
            this.hooks = v;
            return this;
        }

        public Builder thinkingMode(ThinkingMode v) {
            this.thinkingMode = v;
            return this;
        }

        public Builder maxRetries(int v) {
            this.maxRetries = v;
            return this;
        }

        public Builder contextCompactor(ContextCompactor v) {
            this.contextCompactor = v;
            return this;
        }

        public Builder deferredToolRegistry(DeferredToolRegistry v) {
            this.deferredToolRegistry = v;
            return this;
        }

        public Builder advisors(List<Advisor> v) {
            this.advisors = v;
            return this;
        }

        public Builder traceStore(TraceStore v) {
            this.traceStore = v;
            return this;
        }

        public Builder stateStore(PauseStateStore v) {
            this.stateStore = v;
            return this;
        }

        public AgentLoopExecutor build() {
            Objects.requireNonNull(chatClient, "chatClient must not be null");
            return new AgentLoopExecutor(this);
        }
    }

    /**
     * 非流式执行 ReAct 循环。REASONING_CONTENT 模式下内部走流式收集思考内容。
     */
    public AgentResult call(String query, RunnableParams params) {
        String conversationId = params != null ? params.getConversationId() : null;
        if (taskManager != null && conversationId != null) {
            this.currentTask = taskManager.registerTask(conversationId, null);
            if (this.currentTask == null) {
                return new AgentResult.Failed("该会话正在执行中，请稍后再试: " + conversationId,
                        AgentErrorCode.CONCURRENT_EXECUTION, 0, 0, conversationId, 0);
            }
        }
        try {
            return callViaStreamForResult(query, params);
        } finally {
            if (taskManager != null && conversationId != null) {
                taskManager.removeTaskIfCurrent(conversationId, currentTask);
            }
        }
    }

    /**
     * REASONING_CONTENT 模式内部走流式收集，blockLast 后同步落库避免 doFinally 时序问题。
     */
    private AgentResult callViaStreamForResult(String query, RunnableParams params) {
        BuiltMessages built = messageBuilder.buildInitialMessages(query, params);
        List<Message> messages = built.messages();
        Sinks.Many<AgentStreamEvent> sink = new SerializedEventSink(
                Sinks.many().unicast().onBackpressureBuffer());
        AgentRuntimeContext execCtx = new AgentRuntimeContext(query, params);
        execCtx.setAgentKey(agentKey);
        execCtx.setNewMsgStartIndex(built.newMsgStartIndex());
        execCtx.setOriginalMessagesSnapshot(new ArrayList<>(messages));
        sessionPersister.initSession(execCtx, params, query);
        AtomicLong roundCounter = new AtomicLong(0);

        if (!hookManager.isEmpty()) {
            hookManager.fireEvent(new BeforeCallEvent(execCtx));
        }

        registerInterruptContext(messages, sink, params, query, execCtx, roundCounter);

        return blockForResult(messages, sink, roundCounter, params, execCtx, query, List.of(), Map.of());
    }

    /**
     * sink 阻塞收集：scheduleRound → doOnNext 累积 → blockLast → AgentResult，供 call/resume 共用。
     */
    private AgentResult blockForResult(List<Message> messages,
                                       Sinks.Many<AgentStreamEvent> sink,
                                       AtomicLong roundCounter,
                                       RunnableParams params,
                                       AgentRuntimeContext execCtx,
                                       String query,
                                       List<AssistantMessage.ToolCall> pendingSubAgentCalls,
                                       Map<String, PauseState> childSnapshots) {
        startRound(pendingSubAgentCalls, childSnapshots, messages, sink, roundCounter, params, execCtx, query);

        StringBuilder answer = new StringBuilder();
        StringBuilder think = new StringBuilder();
        PauseState[] pauseHolder = {null};
        String[] errorHolder = {null};

        sink.asFlux()
                .doOnNext(event -> {
                    switch (event) {
                        case AgentStreamEvent.Text t -> answer.append(t.content());
                        case AgentStreamEvent.Thinking t -> think.append(t.content());
                        case AgentStreamEvent.Paused p -> pauseHolder[0] = p.state();
                        case AgentStreamEvent.Error e -> errorHolder[0] = e.message();
                        // 工具调用轮会继续产出新文本，只保留最后一个工具轮之后的输出作为最终答案
                        case AgentStreamEvent.ToolStart ts -> {
                            answer.setLength(0);
                            think.setLength(0);
                        }
                        default -> {
                        }
                    }
                })
                .blockLast();

        if (errorHolder[0] != null) {
            execCtx.markTerminal("error");
            sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_ERROR);
            fireAfterCallOnce(execCtx, null, 0);
            return new AgentResult.Failed(errorHolder[0], AgentErrorCode.LLM_CALL_FAILED,
                    execCtx.getTotalPromptTokens(), execCtx.getTotalCompletionTokens(),
                    execCtx.getConversationId(), execCtx.getSessionId());
        }
        if (pauseHolder[0] != null) {
            execCtx.markTerminal("interrupted");
            sessionPersister.persistOnTerminal(execCtx, messages, SignalType.CANCEL);
            fireAfterCallOnce(execCtx, null, 0);
            return new AgentResult.Paused(pauseHolder[0]);
        }

        String finalAnswer = answer.toString();
        if (params != null && params.getOutputType() != null) {
            finalAnswer = JsonRepairUtil.fixJson(finalAnswer);
        }

        execCtx.markTerminal("completed");
        sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_COMPLETE);
        fireAfterCallOnce(execCtx, null, 0);

        return new AgentResult.Completed(
                finalAnswer,
                think.length() > 0 ? think.toString() : null,
                execCtx.getTotalPromptTokens(), execCtx.getTotalCompletionTokens(),
                execCtx.getConversationId(), execCtx.getSessionId());
    }

    /**
     * 启动恢复后的首轮：有 pending 子 Agent 工具时先流式续跑（复用正常工具执行路径），
     * 续跑完成后再调度 master 轮；否则直接调度 master 轮。
     */
    private void startRound(List<AssistantMessage.ToolCall> pendingSubAgentCalls,
                            Map<String, PauseState> childSnapshots,
                            List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                            AtomicLong roundCounter, RunnableParams params,
                            AgentRuntimeContext execCtx, String query) {
        if (pendingSubAgentCalls.isEmpty()) {
            scheduleRound(messages, sink, roundCounter, params, execCtx, query);
        } else {
            // 续跑的子 Agent 工具也要进入 TOOL_EXECUTION 安全点（对齐 finishRound），
            // 否则执行中被中断会拍出 pendingToolCalls 为空的坏快照，导致二次恢复丢失该工具
            if (interruptContext != null) {
                interruptContext.enterToolExecution(pendingSubAgentCalls);
            }
            toolCallExecutor.executeToolCallsAsync(sink, pendingSubAgentCalls, childSnapshots, messages,
                    params, execCtx, () -> scheduleRound(messages, sink, roundCounter, params, execCtx, query));
        }
    }

    /**
     * 从暂停状态恢复执行（非流式）。
     */
    public AgentResult resume(PauseState state, Map<String, String> toolResults) {
        String conversationId = state.getParams() != null ? state.getParams().getConversationId() : null;
        if (taskManager != null && conversationId != null) {
            this.currentTask = taskManager.registerTask(conversationId, null);
            if (this.currentTask == null) {
                return new AgentResult.Failed("该会话正在执行中，请稍后再试: " + conversationId,
                        AgentErrorCode.CONCURRENT_EXECUTION, 0, 0, conversationId, state.getSessionId());
            }
        }
        try {
            AgentResult result = resumeViaStreamForResult(state, toolResults, null);
            if (result instanceof AgentResult.Completed) {
                sessionPersister.deletePauseState(conversationId);
            }
            return result;
        } finally {
            if (taskManager != null && conversationId != null) {
                taskManager.removeTaskIfCurrent(conversationId, currentTask);
            }
        }
    }

    /**
     * 流式-backed 恢复执行，委托 blockForResult。
     */
    private AgentResult resumeViaStreamForResult(PauseState state, Map<String, String> toolResults,
                                                 @Nullable String resumeQuery) {
        Sinks.Many<AgentStreamEvent> sink = new SerializedEventSink(
                Sinks.many().unicast().onBackpressureBuffer());
        List<AssistantMessage.ToolCall> pendingSubAgentCalls = new ArrayList<>();
        Map<String, PauseState> childSnapshots = new HashMap<>();
        List<Message> messages = buildResumeMessages(state, toolResults, resumeQuery,
                pendingSubAgentCalls, childSnapshots);
        AtomicLong roundCounter = new AtomicLong(state.getCurrentRound());
        AgentRuntimeContext execCtx = new AgentRuntimeContext(state.getQuery(), state.getParams());
        execCtx.setAgentKey(agentKey);
        // 暂停时已落库 [query .. assistant(tool_calls)]，本次恢复只持久化新增的 tool 响应及后续消息
        execCtx.setNewMsgStartIndex(state.getMessages().size());
        execCtx.setOriginalMessagesSnapshot(new ArrayList<>(messages));
        String effectiveQuery = sessionPersister.initSessionFromResume(execCtx, state, resumeQuery);

        if (!hookManager.isEmpty()) {
            hookManager.fireEvent(new BeforeCallEvent(execCtx));
        }

        registerInterruptContext(messages, sink, state.getParams(), effectiveQuery, execCtx, roundCounter);

        return blockForResult(messages, sink, roundCounter, state.getParams(), execCtx, effectiveQuery,
                pendingSubAgentCalls, childSnapshots);
    }

    /**
     * 按暂停原因分发工具结果解析：USER_INTERRUPT+TOOL_EXECUTION 走占位/重跑，其余走默认。
     */
    private String resolveToolResult(PendingToolCall ptc,
                                     AssistantMessage.ToolCall toolCall,
                                     Map<String, String> toolResults,
                                     PauseState state,
                                     @Nullable String resumeQuery) {
        if (state.getReason() == PauseReason.USER_INTERRUPT
                && state.getSafePoint() == SafePoint.TOOL_EXECUTION) {
            // 用户中断后带着新消息恢复 → 不重跑工具，注入占位让 LLM 根据新指令决策
            if (resumeQuery != null && !resumeQuery.isBlank()) {
                return PromptConstants.buildInterruptToolSkippedMessage(ptc.name(), ptc.arguments());
            }
            // 纯续跑（无新消息）：普通工具重跑（子 Agent 工具在 buildResumeMessages 中走流式续跑）
            return toolCallExecutor.resolveInterruptToolResult(ptc, toolCall, state.getParams());
        }
        return toolCallExecutor.resolveResumeToolResult(ptc, toolCall, toolResults, state.getParams());
    }

    /**
     * 在 master 快照的 children 中按派生它的 toolCallId 查找子 Agent 快照。
     */
    private PauseState findChild(PauseState state, String toolCallId) {
        if (state.getChildren() == null) {
            return null;
        }
        for (PauseState child : state.getChildren()) {
            if (toolCallId != null && toolCallId.equals(child.getParentToolCallId())) {
                return child;
            }
        }
        return null;
    }

    /**
     * 从 PauseState 重建消息列表，注入 pending tool calls 的 ToolResponseMessage。
     */
    private List<Message> buildResumeMessages(PauseState state, Map<String, String> toolResults,
                                              @Nullable String resumeQuery,
                                              List<AssistantMessage.ToolCall> pendingSubAgentCalls,
                                              Map<String, PauseState> childSnapshots) {
        List<Message> messages = new ArrayList<>(state.getMessages());
        boolean continueInterrupted = state.getReason() == PauseReason.USER_INTERRUPT
                && state.getSafePoint() == SafePoint.TOOL_EXECUTION
                && (resumeQuery == null || resumeQuery.isBlank());
        for (PendingToolCall ptc : state.getPendingToolCalls()) {
            AssistantMessage.ToolCall toolCall = new AssistantMessage.ToolCall(
                    ptc.id(), "function", ptc.name(), ptc.arguments());
            // 纯续跑且是子 Agent 工具：留待流式续跑（复用正常工具执行路径），不在此同步解析
            if (continueInterrupted) {
                PauseState child = findChild(state, ptc.id());
                if (child != null) {
                    pendingSubAgentCalls.add(toolCall);
                    childSnapshots.put(ptc.id(), child);
                    continue;
                }
            }
            String result = resolveToolResult(ptc, toolCall, toolResults, state, resumeQuery);
            toolCallExecutor.addNormalToolMessage(toolCall, result, messages);
        }
        if (resumeQuery != null && !resumeQuery.isBlank()) {
            messages.add(new UserMessage(
                    PromptConstants.buildResumeInterruptMessage(state.getQuery(), resumeQuery)));
        }
        return messages;
    }

    /**
     * 流式执行 ReAct 循环，返回 AgentStreamEvent 流。
     */
    public Flux<AgentStreamEvent> stream(String query, RunnableParams params) {
        String conversationId = params != null ? params.getConversationId() : null;

        Sinks.Many<AgentStreamEvent> sink = new SerializedEventSink(
                Sinks.many().unicast().onBackpressureBuffer());

        if (taskManager != null && conversationId != null) {
            AgentTaskManager.TaskInfo taskInfo = taskManager.registerTask(conversationId, sink);
            if (taskInfo == null) {
                return Flux.error(new AgentException(AgentErrorCode.CONCURRENT_EXECUTION,
                        "该会话正在执行中，请稍后再试: " + conversationId));
            }
            this.currentTask = taskInfo;
        }

        // 注册成功后才构建消息：开场检查注入（登记表投递）发生在建消息阶段，
        // 若先注入后注册失败，已投递的结果就永远丢失了
        try {
            BuiltMessages built = messageBuilder.buildInitialMessages(query, params);
            List<Message> messages = built.messages();

            AgentRuntimeContext execCtx = new AgentRuntimeContext(query, params);
            execCtx.setAgentKey(agentKey);
            execCtx.setNewMsgStartIndex(built.newMsgStartIndex());
            execCtx.setOriginalMessagesSnapshot(new ArrayList<>(messages));
            execCtx.setMessages(messages);
            execCtx.setEmitter(sink::tryEmitNext);
            sessionPersister.initSession(execCtx, params, query);
            if (!hookManager.isEmpty()) {
                hookManager.fireEvent(new BeforeCallEvent(execCtx));
            }

            AtomicLong roundCounter = new AtomicLong(0);

            registerInterruptContext(messages, sink, params, query, execCtx, roundCounter);

            scheduleRound(messages, sink, roundCounter, params, execCtx, query);

            return wrapStreamFlux(sink, conversationId, messages, execCtx);
        } catch (Throwable e) {
            // 订阅未发生，并发槽只能在这里归还：建消息/落库/hook 等同步阶段抛异常时，
            // 订阅侧 doFinally 永远不会执行，不归还则该会话从此全部 CONCURRENT_EXECUTION
            releaseTaskSlot(conversationId);
            throw e;
        }
    }

    /**
     * 从暂停状态恢复流式执行。
     */
    public Flux<AgentStreamEvent> resumeStream(PauseState state, Map<String, String> toolResults) {
        return resumeStream(state, toolResults, null);
    }

    /**
     * 从暂停状态恢复流式执行，可附带用户中断后补充的新消息。
     */
    public Flux<AgentStreamEvent> resumeStream(PauseState state, Map<String, String> toolResults,
                                               @Nullable String resumeQuery) {
        String conversationId = state.getParams() != null ? state.getParams().getConversationId() : null;

        Sinks.Many<AgentStreamEvent> sink = new SerializedEventSink(
                Sinks.many().unicast().onBackpressureBuffer());

        if (taskManager != null && conversationId != null) {
            // 注册真正的 sink（非 null），让 stopTask 的 tryEmitComplete 能正常结束下游 Flux
            AgentTaskManager.TaskInfo taskInfo = taskManager.registerTask(conversationId, sink);
            if (taskInfo == null) {
                return Flux.error(new AgentException(AgentErrorCode.CONCURRENT_EXECUTION,
                        "该会话正在执行中，请稍后再试: " + conversationId));
            }
            this.currentTask = taskInfo;
        }

        // 子 Agent 续跑走正常工具执行路径（startRound 先流式续跑再调度 master 轮），sink 先行创建
        try {
            List<AssistantMessage.ToolCall> pendingSubAgentCalls = new ArrayList<>();
            Map<String, PauseState> childSnapshots = new HashMap<>();
            List<Message> messages = buildResumeMessages(state, toolResults, resumeQuery,
                    pendingSubAgentCalls, childSnapshots);

            // 中断恢复（带新指令 resumeQuery）视为一个新请求，轮次从头计；纯 HITL（无新指令）接着原轮次
            AtomicLong roundCounter = new AtomicLong(
                    resumeQuery != null && !resumeQuery.isBlank() ? 0 : state.getCurrentRound());
            AgentRuntimeContext execCtx = new AgentRuntimeContext(state.getQuery(), state.getParams());
            execCtx.setAgentKey(agentKey);
            execCtx.setEmitter(sink::tryEmitNext);
            execCtx.setMessages(messages);
            // 暂停时已落库 [query .. assistant(tool_calls)]，本次恢复只持久化新增的 tool 响应及后续消息
            execCtx.setNewMsgStartIndex(state.getMessages().size());
            execCtx.setOriginalMessagesSnapshot(new ArrayList<>(messages));
            String effectiveQuery = sessionPersister.initSessionFromResume(execCtx, state, resumeQuery);

            if (!hookManager.isEmpty()) {
                hookManager.fireEvent(new BeforeCallEvent(execCtx));
            }

            registerInterruptContext(messages, sink, state.getParams(), effectiveQuery, execCtx, roundCounter);

            // disposable 的注册由 scheduleRound 内部每轮刷新负责，此处不再手动 setDisposable
            startRound(pendingSubAgentCalls, childSnapshots, messages, sink, roundCounter,
                    state.getParams(), execCtx, effectiveQuery);

            // 正常完成时清理快照（Paused 不能删，会通过 UPSERT 覆盖）
            var wasPaused = new AtomicBoolean(false);
            return wrapStreamFlux(sink, conversationId, messages, execCtx)
                    .doOnNext(event -> {
                        if (event instanceof AgentStreamEvent.Paused) {
                            wasPaused.set(true);
                        }
                    })
                    .doOnComplete(() -> {
                        if (!wasPaused.get()) {
                            sessionPersister.deletePauseState(conversationId);
                        }
                    });
        } catch (Throwable e) {
            // 同 stream()：订阅未发生时并发槽在这里归还
            releaseTaskSlot(conversationId);
            throw e;
        }
    }

    /** 归还本执行的并发槽（同步阶段失败时订阅侧 doFinally 不会执行，须在此显式清理）。 */
    private void releaseTaskSlot(String conversationId) {
        if (taskManager != null && conversationId != null) {
            taskManager.removeTaskIfCurrent(conversationId, currentTask);
        }
    }

    /**
     * 流式 Flux 统一加错误处理、终态落库兜底和任务清理。
     */
    private Flux<AgentStreamEvent> wrapStreamFlux(Sinks.Many<AgentStreamEvent> sink,
                                                  String conversationId,
                                                  List<Message> messages,
                                                  AgentRuntimeContext execCtx) {
        AtomicBoolean wasPaused = new AtomicBoolean(false);
        return sink.asFlux()
                .doOnNext(event -> {
                    if (event instanceof AgentStreamEvent.Paused) {
                        wasPaused.set(true);
                    }
                })
                .doOnError(err -> handleStreamError(conversationId, err))
                .doFinally(signal -> {
                    log.debug("Stream terminated: conversationId={}, signal={}", conversationId, signal);
                    // 异常终止兜底：不信任 Reactor signal，统一按 CANCEL 处理（自然完成已显式落库）
                    SignalType fallbackSignal = signal == SignalType.ON_ERROR ? SignalType.ON_ERROR : SignalType.CANCEL;
                    sessionPersister.persistOnTerminal(execCtx, messages, fallbackSignal);
                    // 确保沙箱在所有终止路径（暂停/中断/错误/取消/断连）上释放
                    fireAfterCallOnce(execCtx, null, 0);
                    if (taskManager != null && conversationId != null) {
                        // 只清理自己的任务：中断后同会话新执行可能已注册，无条件 stopTask 会误删
                        taskManager.removeTaskIfCurrent(conversationId, currentTask);
                    }
                    // 主轮结束补投递：后台任务在会话忙时完成的话，完成回调触发的唤醒
                    // 会因会话正忙返回空流，会话一空闲（本任务已注销）这里就是投递的正确时机。
                    // 暂停/中断/异常/取消不触发；唤醒轮自身结束走到这里时未投递结果已清空，自然短路
                    if (signal == SignalType.ON_COMPLETE && !wasPaused.get()) {
                        fireStreamEndWakeup(conversationId);
                    }
                });
    }

    /**
     * 会话空闲后的补投递：有未投递的后台任务结果时触发宿主唤醒回调开唤醒轮。
     * 唤醒流内部的并发判定（忙时空流 + CONCURRENT 兜底）保证与完成回调、其他触发点互不重复投递。
     */
    private void fireStreamEndWakeup(String conversationId) {
        if (streamEndWakeup == null || backgroundRegistry == null
                || conversationId == null || !backgroundRegistry.hasUndelivered(conversationId)) {
            return;
        }
        try {
            streamEndWakeup.accept(conversationId);
        } catch (Exception e) {
            log.warn("[AgentLoop] 会话空闲补投递触发失败: conversationId={}", conversationId, e);
        }
    }

    private void handleStreamError(String conversationId, Throwable err) {
        log.error("\n\n Stream error: conversationId={}", conversationId, err);
    }

    /**
     * 幂等触发 AfterCallEvent。保证一次调用中恰好触发一次，
     * 覆盖正常完成、HITL 暂停、用户中断、LLM 错误、stopTask、客户端断连等所有终止路径。
     * SandboxHook 依赖此事件释放容器资源。
     */
    private void fireAfterCallOnce(AgentRuntimeContext execCtx, String answer, long durationMs) {
        if (!hookManager.isEmpty() && execCtx.tryFireAfterCall()) {
            hookManager.fireEvent(new AfterCallEvent(execCtx, answer, durationMs));
        }
    }

    /**
     * 注册中断上下文和处理器，供 stream / resumeStream / callViaStreamForResult / resumeViaStreamForResult 共用。
     */
    private void registerInterruptContext(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                                          RunnableParams params, String query,
                                          AgentRuntimeContext execCtx, AtomicLong roundCounter) {
        String conversationId = params != null ? params.getConversationId() : null;
        this.interruptContext = new InterruptContext(messages, sink, params, query);
        if (taskManager != null && conversationId != null) {
            taskManager.setInterruptHandler(conversationId, msg -> {
                // 中断相关读写与工具线程写链互斥，避免双写消息链（占位 + 迟到结果）
                PauseState snapshot;
                synchronized (messages) {
                    // 中断也补落一条 LLM trace：流式被中断拿不到 usage，token 走估算，
                    // 避免 conversation 的 token/成本归零、agentx_trace 缺失本轮记录。
                    // 必须在 flushPartialOutput 之前落，此时 messages 仍是纯输入，prompt 估算不含本轮已产出内容。
                    sessionPersister.recordTraceInterrupted(execCtx, (int) roundCounter.get(),
                            llmInvoker.getLastRequestJson(),
                            interruptContext.getPartialText(),
                            interruptContext.getPartialReasoning(),
                            messages,
                            System.currentTimeMillis() - interruptContext.getRoundStartTime());
                    // 中断前把本轮部分回复刷进 messages，纯文本（无工具调用）回复也能落库
                    interruptContext.flushPartialOutput(execCtx);
                    String agentKey = sessionPersister.getAgentKey();
                    String parentToolCallId = sessionPersister.getParentToolCallId();
                    snapshot = interruptContext.buildSnapshot(msg, execCtx, roundCounter.get(),
                            agentKey, parentToolCallId);
                    if (agentKey != null && !"master".equals(agentKey)) {
                        // 子 agent：仅发布快照供 master 收集，不落库（子 agent 无独立 stateStore）
                        SubAgentInterruptRegistry.publishSnapshot(conversationId, parentToolCallId, snapshot);
                    } else {
                        // master：收集子 agent 快照作为 children 后统一落库
                        List<PauseState> children = SubAgentInterruptRegistry.takeSnapshots(conversationId);
                        if (!children.isEmpty()) {
                            snapshot = snapshot.withChildren(children);
                        }
                        sessionPersister.persistPauseState(snapshot);
                    }
                    // 闭合链尾未响应的 toolCall（快照已落库，占位不进快照）
                    toolCallExecutor.closeDanglingToolCalls(messages, execCtx);
                    // 标记中断态并显式落库后再发射 Paused + complete sink，避免 doFinally 时序竞态
                    execCtx.markTerminal("interrupted");
                    sessionPersister.persistOnTerminal(execCtx, messages, SignalType.CANCEL);
                }
                interruptContext.emitPausedAndComplete(snapshot);
            });
        }
    }

    private Disposable scheduleRound(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                                     AtomicLong roundCounter, RunnableParams params,
                                     AgentRuntimeContext execCtx, String query) {
        return scheduleRound(messages, sink, roundCounter, params, execCtx, query, 0);
    }

    private Disposable scheduleRound(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                                     AtomicLong roundCounter, RunnableParams params,
                                     AgentRuntimeContext execCtx, String query, int retryAttempt) {
        // 流式入口可能被响应式调用方（如 WebFlux 的 Netty event loop）直接触发，
        // 该类线程禁止阻塞，而首轮压缩（Hook → L5 摘要 block）必须同步完成：
        // 整轮调度挪到 boundedElastic，真实流订阅的 disposable 由 doScheduleRound 体内
        // 注册到 taskManager（中断语义不受影响），此处返回已完成的占位 disposable。
        if (Schedulers.isInNonBlockingThread()) {
            Mono.fromRunnable(() -> doScheduleRound(messages, sink, roundCounter, params, execCtx, query, retryAttempt))
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe(null, err -> {
                        log.error("Round scheduling failed on boundedElastic: {}", err.getMessage(), err);
                        execCtx.markTerminal("error");
                        sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_ERROR);
                        sink.tryEmitNext(new AgentStreamEvent.Error(
                                AgentErrorCode.LLM_CALL_FAILED, "Agent 执行轮调度失败", err.getMessage()));
                        sink.tryEmitNext(completeEvent(execCtx));
                        sink.tryEmitComplete();
                    });
            return Disposables.disposed();
        }
        return doScheduleRound(messages, sink, roundCounter, params, execCtx, query, retryAttempt);
    }

    private Disposable doScheduleRound(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                                       AtomicLong roundCounter, RunnableParams params,
                                       AgentRuntimeContext execCtx, String query, int retryAttempt) {
        // LLM 流失败重试复用当前轮次号：重试不消耗新轮次，保证 trace 中 round 连续、maxRounds 语义正确
        long round = retryAttempt == 0 ? roundCounter.incrementAndGet() : roundCounter.get();
        // 同步运行时轮次计数，供终态调用汇总与 OTel span 标签消费
        if (retryAttempt == 0) {
            execCtx.incrementRound();
        }
        String conversationId = params != null ? params.getConversationId() : null;
        log.debug("Scheduling round: {}, conversationId={}, retryAttempt={}", round, conversationId, retryAttempt);

        // 进入 LLM_STREAMING 阶段，可被中断
        if (interruptContext != null) {
            interruptContext.enterLlmStreaming();
        }

        RoundState roundState = new RoundState();
        // 注册当前轮缓冲区，使中断回调能读取部分输出并持久化
        if (interruptContext != null) {
            interruptContext.setRoundBuffers(roundState.textBuffer, roundState.reasoningBuffer);
        }
        long startTime = System.currentTimeMillis();
        if (interruptContext != null) {
            interruptContext.setRoundStartTime(startTime);
        }

        if (!hookManager.isEmpty()) {
            try {
                hookManager.fireEvent(new BeforeReasoningEvent(execCtx, round));
            } catch (ContextOverflowException e) {
                abortOnContextOverflow(execCtx, messages, sink, e);
                return Disposables.disposed();
            }
        }

        Disposable disposable = llmInvoker.buildRoundChatClient().prompt()
                .messages(messages)
                .stream()
                .chatClientResponse()
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(ccResp -> {
                    // 捕获 Advisor chain context（PauseAdvisor 在聚合响应中设置 PAUSE_REQUIRED）
                    Map<String, Object> ctx = ccResp.context();
                    if (ctx != null && !ctx.isEmpty()) {
                        roundState.advisorContext = ctx;
                    }
                    // 跳过 PauseAdvisor 聚合响应，避免重复处理 tool calls
                    if (ctx == null || !Boolean.TRUE.equals(ctx.get(PauseAdvisor.PAUSE_REQUIRED))) {
                        ChatResponse chunk = ccResp.chatResponse();
                        if (chunk != null) {
                            processChunk(chunk, sink, roundState, execCtx);
                        }
                    }
                })
                .doOnComplete(() -> {
                    long durationMs = System.currentTimeMillis() - startTime;
                    if (!hookManager.isEmpty()) {
                        hookManager.fireEvent(new AfterReasoningEvent(
                                execCtx, roundState.textBuffer.toString(),
                                roundState.toolCalls, round,
                                roundState.promptTokens, roundState.completionTokens, durationMs));
                    }
                    finishRound(messages, sink, roundState, roundCounter, params, execCtx, query, durationMs);
                })
                .onErrorResume(err -> {
                    sessionPersister.recordLlmError(execCtx, llmInvoker.getLastRequestJson(), (int) roundCounter.get(), retryAttempt, maxRetries, err.getMessage(), System.currentTimeMillis() - startTime);
                    if (!hookManager.isEmpty()) {
                        hookManager.fireEvent(new ErrorEvent(
                                execCtx, err, "reasoning", retryAttempt, retryAttempt < maxRetries));
                    }
                    llmInvoker.handleStreamError(err, retryAttempt, sink,
                            () -> {
                                if (taskManager != null && conversationId != null
                                        && !taskManager.isActiveTask(conversationId, currentTask)) {
                                    log.debug("Task stopped, skip retry: conversationId={}", conversationId);
                                    return;
                                }
                                // 强制压缩内部会 block 调 LLM 摘要，IO 线程上会直接抛异常，
                                // 压缩与重试必须一起搬到 boundedElastic 执行
                                runOffNonBlocking(() -> {
                                    try {
                                        compactBeforeContextLengthRetry(err, messages, conversationId, execCtx);
                                        scheduleRound(messages, sink, roundCounter, params, execCtx, query, retryAttempt + 1);
                                    } catch (ContextOverflowException e) {
                                        // 物理无解：重试必然复现超窗，直接终态
                                        abortOnContextOverflow(execCtx, messages, sink, e);
                                    }
                                });
                            },
                            "LLM stream error",
                            () -> {
                                execCtx.markTerminal("error");
                                sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_ERROR);
                            },
                            () -> completeEvent(execCtx));
                    return Flux.empty();
                })
                .subscribe();

        // 每轮刷新 taskManager 的 disposable，保证 stopTask 能中断当前在飞的轮次
        if (taskManager != null && conversationId != null) {
            taskManager.setDisposable(conversationId, disposable);
        }
        return disposable;
    }

    /**
     * 非阻塞线程（reactor IO）上不能 block：切到 boundedElastic 执行；
     * 已在阻塞线程则原地执行，避免无谓的线程切换。
     */
    private void runOffNonBlocking(Runnable action) {
        if (!Schedulers.isInNonBlockingThread()) {
            action.run();
            return;
        }
        Mono.fromRunnable(action).subscribeOn(Schedulers.boundedElastic()).subscribe();
    }

    /**
     * 上下文超限错误的重试前联动：LLM 返回 400 context-length 类错误说明当前上下文必然超窗，
     * 盲目重试必然复现。重试前强制执行一次压缩链（绕过外层门禁），
     * 把错误信号转化为强制压缩触发器（外层门禁阈值与模型窗口脱钩时的兜底）。
     */
    private void compactBeforeContextLengthRetry(Throwable err, List<Message> messages,
                                                 String conversationId, AgentRuntimeContext execCtx) {
        if (contextCompactor == null || !LlmInvoker.isContextLengthError(err)) {
            return;
        }
        log.info("Context length error detected, forcing compaction before retry: conversationId={}", conversationId);
        try {
            contextCompactor.compactForced(
                    messages, execCtx.getQuery(),
                    conversationId, execCtx.getSessionId(), execCtx.getUserId(),
                    execCtx.getTotalRounds(), execCtx.getTraceManager(),
                    execCtx::accumulateTokens);
        } catch (ContextOverflowException e) {
            // 物理无解必须向上透出终止重试，不能当作普通压缩失败被吞掉
            throw e;
        } catch (Exception e) {
            log.warn("Forced compaction before retry failed: {}", e.getMessage());
        }
    }

    /**
     * 物理无解终态：System 提示词或单条用户消息本身超过压缩预算，压缩链数学上不可能收敛，
     * 直接终止本轮（不再重试——重试必然复现超窗），向下游发错误事件并正常收尾。
     */
    private void abortOnContextOverflow(AgentRuntimeContext execCtx, List<Message> messages,
                                        Sinks.Many<AgentStreamEvent> sink, ContextOverflowException e) {
        log.error("Context physically overflows compression budget, aborting without retry: {}", e.getMessage());
        execCtx.markTerminal("error");
        sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_ERROR);
        sink.tryEmitNext(new AgentStreamEvent.Error(
                AgentErrorCode.CONTEXT_OVERFLOW,
                "上下文物理超限：System 提示词或用户输入本身超过压缩预算，请精简提示词或更换更大窗口的模型",
                e.getMessage()));
        sink.tryEmitNext(completeEvent(execCtx));
        sink.tryEmitComplete();
    }

    /**
     * 终态 Complete 事件：携带账本累计值，保证异常终止路径不丢已消耗 token。
     */
    private AgentStreamEvent.Complete completeEvent(AgentRuntimeContext execCtx) {
        return new AgentStreamEvent.Complete(
                execCtx.getTotalPromptTokens(), execCtx.getTotalCompletionTokens(),
                execCtx.getConversationId(), execCtx.getSessionId(), null);
    }

    private void processChunk(ChatResponse chunk, Sinks.Many<AgentStreamEvent> sink,
                              RoundState state, AgentRuntimeContext execCtx) {
        if (chunk == null) {
            return;
        }

        // 捕获 token 用量和结束原因（流式响应通常在最后一个 chunk 中包含）。
        // usage 帧（stream_options include_usage）choices 为空、getResult() 为 null，
        // 必须先捕获再判空，否则 usage 被静默丢弃导致整轮 token 记 0。
        if (chunk.getMetadata() != null && chunk.getMetadata().getUsage() != null) {
            var usage = chunk.getMetadata().getUsage();
            state.promptTokens = usage.getPromptTokens();
            state.completionTokens = usage.getCompletionTokens();
        }
        // 持续刷新本次调用实际使用的模型名，终态时随调用记录落库
        if (chunk.getMetadata() != null && chunk.getMetadata().getModel() != null
                && !chunk.getMetadata().getModel().isEmpty()) {
            execCtx.setModelName(chunk.getMetadata().getModel());
        }
        if (chunk.getResult() == null || chunk.getResult().getOutput() == null) {
            return;
        }
        if (chunk.getResult().getMetadata() != null) {
            String reason = chunk.getResult().getMetadata().getFinishReason();
            if (reason != null && !reason.isEmpty()) {
                state.finishReason = reason;
            }
        }

        List<AssistantMessage.ToolCall> toolCalls = chunk.getResult().getOutput().getToolCalls();

        if (toolCalls != null && !toolCalls.isEmpty()) {
            state.mode = RoundMode.TOOL_CALL;
            for (AssistantMessage.ToolCall incoming : toolCalls) {
                mergeToolCall(state, incoming);
            }
            // tool call chunk 中也可能携带 reasoning_content（某些模型在思考后直接调用工具）
            thinkingModeProcessor.accumulateReasoningContent(chunk.getResult().getOutput(), state);
            return;
        }

        state.mode = RoundMode.TEXT;
        String text = chunk.getResult().getOutput().getText();

        // ThinkingMode 三模式分支：委托给 ThinkingModeProcessor
        if (thinkingMode == ThinkingMode.REASONING_CONTENT) {
            String reasoning = thinkingModeProcessor.extractReasoningContent(chunk.getResult().getOutput());
            thinkingModeProcessor.processReasoningChunk(reasoning, state, sink);
        }
        thinkingModeProcessor.processStreamChunk(text, state, sink);
    }

    private void finishRound(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                             RoundState state, AtomicLong roundCounter, RunnableParams params,
                             AgentRuntimeContext execCtx, String query, long durationMs) {
        String conversationId = params != null ? params.getConversationId() : null;
        int round = (int) roundCounter.get();
        String requestJson = state.advisorContext != null
                ? (String) state.advisorContext.get(RequestLoggingAdvisor.LLM_REQUEST_JSON) : null;

        // usage 校准：真实 prompt_tokens 回灌压缩门禁。必须在向 messages 追加本轮回复之前调用，
        // 此时 messages 即本轮实际发送内容，校准出的偏差覆盖工具 schema 与 tokenizer 差异等全部系统性低估。
        if (contextCompactor != null && state.promptTokens > 0) {
            contextCompactor.calibrate(messages, (int) state.promptTokens);
        }

        if (state.promptTokens >= 0 || state.finishReason != null) {
            log.debug("LLM response detail: conversationId={}, promptTokens={}, completionTokens={}, finishReason={}",
                    conversationId, state.promptTokens, state.completionTokens, state.finishReason);
        }

        if (state.toolCalls.isEmpty()) {
            log.debug("No tool calls detected, stream completed: conversationId={}", conversationId);
            // 将累积的文本作为 AssistantMessage 添加到 messages
            if (!state.textBuffer.isEmpty()) {
                Map<String, Object> props = thinkingModeProcessor.buildReasoningProperties(state);
                AssistantMessage finalAssistant = AssistantMessage.builder()
                        .content(state.textBuffer.toString())
                        .properties(props)
                        .build();
                messages.add(finalAssistant);
                execCtx.appendOriginalMessage(finalAssistant);
            }

            // 记录 trace（最终答案轮，trace 保持单轮 think）
            String roundThink = state.reasoningBuffer.length() > 0 ? state.reasoningBuffer.toString() : null;
            sessionPersister.recordTrace(execCtx, round, requestJson, state.textBuffer.toString(),
                    roundThink, state.promptTokens, state.completionTokens, durationMs);

            // 标记终态：显式落库后再 complete sink，避免 doFinally 时序竞态导致 blockLast 提前返回
            execCtx.markTerminal("completed");
            sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_COMPLETE);
            // AFTER_CALL hook（终态已标记、已持久化）
            fireAfterCallOnce(execCtx, state.textBuffer.toString(), durationMs);
            EmitResult completeResult = sink.tryEmitNext(new AgentStreamEvent.Complete(
                    execCtx.getTotalPromptTokens(), execCtx.getTotalCompletionTokens(),
                    conversationId, execCtx.getSessionId(), null));
            log.debug("tryEmitNext(Complete) result={}, conversationId={}", completeResult, conversationId);
            EmitResult emitResult = sink.tryEmitComplete();
            log.debug("tryEmitComplete result={}, conversationId={}", emitResult, conversationId);
            return;
        }

        // 校验并修复不合法的 tool call arguments，防止后续 API 调用 400
        List<AssistantMessage.ToolCall> safeToolCalls = toolCallExecutor.sanitizeToolCalls(state.toolCalls);

        // tool call 路径：构建 AssistantMessage 时携带 reasoningContent（通过 properties 传递）
        Map<String, Object> props = thinkingModeProcessor.buildReasoningProperties(state);
        AssistantMessage assistantMsg = AssistantMessage.builder()
                .content(state.textBuffer.isEmpty() ? "" : state.textBuffer.toString())
                .toolCalls(safeToolCalls)
                .properties(props)
                .build();

        // 记 pending 与 tool_calls 入链原子：避免中断在"已记 pending、未入链"窗口拍出矛盾快照
        synchronized (messages) {
            if (interruptContext != null) {
                interruptContext.enterToolExecution(safeToolCalls);
            }
            messages.add(assistantMsg);
            execCtx.appendOriginalMessage(assistantMsg);
        }

        if (maxRounds > 0 && roundCounter.get() >= maxRounds) {
            log.debug("Max rounds reached, forcing final answer: conversationId={}", conversationId);
            // 记录 trace（工具调用轮，达到上限）
            sessionPersister.recordTrace(execCtx, round, requestJson, sessionPersister.serializeToolCalls(safeToolCalls),
                    state.reasoningBuffer.length() > 0 ? state.reasoningBuffer.toString() : null,
                    state.promptTokens, state.completionTokens, durationMs);
            forceFinalStream(messages, sink, params, execCtx, query);
            return;
        }

        // === 流式暂停检查（通过 Advisor chain context） ===
        if (state.advisorContext != null
                && Boolean.TRUE.equals(state.advisorContext.get(PauseAdvisor.PAUSE_REQUIRED))) {
            List<PendingToolCall> pending = PauseAdvisor.getPendingTools(state.advisorContext);

            // 执行非拦截工具
            toolCallExecutor.executeNonPendingTools(safeToolCalls, pending, messages, params, execCtx);

            PauseState pauseState = PauseState.builder()
                    .messages(List.copyOf(messages))
                    .currentRound((int) roundCounter.get())
                    .pendingToolCalls(pending)
                    .params(params)
                    .query(query)
                    .sessionId(execCtx.getSessionId())
                    .totalPromptTokens(execCtx.getTotalPromptTokens())
                    .totalCompletionTokens(execCtx.getTotalCompletionTokens())
                    .reason(PauseReason.HITL_TOOL_REQUEST)
                    .interruptedAt(System.currentTimeMillis())
                    .build();

            sessionPersister.persistPauseState(pauseState);

            // 闭合 pending 工具缺失的响应（快照已落库，占位不进快照）
            toolCallExecutor.closeDanglingToolCalls(messages, execCtx);

            // 记录 trace（暂停前）
            sessionPersister.recordTrace(execCtx, round, requestJson, sessionPersister.serializeToolCalls(safeToolCalls),
                    state.reasoningBuffer.length() > 0 ? state.reasoningBuffer.toString() : null,
                    state.promptTokens, state.completionTokens, durationMs);

            log.debug("Stream paused at round {}, pending tools: {}", roundCounter.get(), pending.size());
            // 标记中断态并显式落库后再 complete sink，避免 doFinally 时序竞态
            execCtx.markTerminal("interrupted");
            sessionPersister.persistOnTerminal(execCtx, messages, SignalType.CANCEL);
            sink.tryEmitNext(new AgentStreamEvent.Paused(pauseState));
            sink.tryEmitComplete();
            return;
        }

        // 记录 trace（工具调用轮）
        sessionPersister.recordTrace(execCtx, round, requestJson, sessionPersister.serializeToolCalls(safeToolCalls),
                state.reasoningBuffer.length() > 0 ? state.reasoningBuffer.toString() : null,
                state.promptTokens, state.completionTokens, durationMs);

        toolCallExecutor.executeToolCallsAsync(sink, safeToolCalls, messages, params, execCtx, () -> {
            // 工具执行阶段本执行已终止（中断/停止/被顶掉）：identity 判断，同会话新任务不影响本判断
            if (taskManager != null && conversationId != null
                    && !taskManager.isActiveTask(conversationId, currentTask)) {
                log.debug("Task not active during tool execution, skip next round: conversationId={}", conversationId);
                return;
            }
            scheduleRound(messages, sink, roundCounter, params, execCtx, query);
        });
    }

    private void mergeToolCall(RoundState state, AssistantMessage.ToolCall incoming) {
        for (int i = 0; i < state.toolCalls.size(); i++) {
            AssistantMessage.ToolCall existing = state.toolCalls.get(i);

            if (existing.id().equals(incoming.id())) {
                String mergedArgs = Objects.toString(existing.arguments(), "") +
                        Objects.toString(incoming.arguments(), "");

                state.toolCalls.set(i, new AssistantMessage.ToolCall(
                        existing.id(),
                        existing.type() != null ? existing.type() : "function",
                        existing.name(),
                        mergedArgs
                ));
                return;
            }
        }

        state.toolCalls.add(incoming);
    }

    private void forceFinalStream(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                                  RunnableParams params, AgentRuntimeContext execCtx, String query) {
        forceFinalStream(messages, sink, params, execCtx, query, 0);
    }

    private void forceFinalStream(List<Message> messages, Sinks.Many<AgentStreamEvent> sink,
                                  RunnableParams params, AgentRuntimeContext execCtx, String query, int retryAttempt) {
        // 闭合最后一轮未执行的 tool_calls（直接追加到原 messages，使终态落库能完整记录）
        synchronized (messages) {
            if (!messages.isEmpty() && messages.get(messages.size() - 1) instanceof AssistantMessage lastMsg) {
                if (lastMsg.getToolCalls() != null && !lastMsg.getToolCalls().isEmpty()) {
                    for (AssistantMessage.ToolCall tc : lastMsg.getToolCalls()) {
                        toolCallExecutor.addNormalToolMessage(tc, "Agent maximum rounds reached. Tool execution skipped.", messages);
                    }
                }
            }
        }

        StringBuilder answerBuffer = new StringBuilder();
        StringBuilder reasoningBuffer = new StringBuilder();
        boolean[] inThink = {false};
        final long[] finalUsage = {0, 0};
        long startTime = System.currentTimeMillis();

        Disposable disposable = llmInvoker.buildRoundChatClient().prompt()
                .messages(messages)
                .stream()
                .chatResponse()
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(chunk -> {
                    // 捕获 token 用量（最后一个 chunk 包含）。usage 帧 choices 为空、getResult() 为 null，
                    // 必须先捕获再判空，否则 usage 被丢且空帧会在取文本时 NPE。
                    if (chunk.getMetadata() != null && chunk.getMetadata().getUsage() != null) {
                        var usage = chunk.getMetadata().getUsage();
                        finalUsage[0] = usage.getPromptTokens();
                        finalUsage[1] = usage.getCompletionTokens();
                    }
                    if (chunk.getResult() == null || chunk.getResult().getOutput() == null) {
                        return;
                    }
                    String text = chunk.getResult().getOutput().getText();

                    if (thinkingMode == ThinkingMode.REASONING_CONTENT) {
                        String reasoning = thinkingModeProcessor.extractReasoningContent(chunk.getResult().getOutput());
                        if (reasoning != null && !reasoning.isEmpty()) {
                            reasoningBuffer.append(reasoning);
                            sink.tryEmitNext(new AgentStreamEvent.Thinking(reasoning));
                        }
                    }
                    thinkingModeProcessor.processForceFinalChunk(text, inThink, answerBuffer, reasoningBuffer, sink);
                })
                .doOnComplete(() -> {
                    String conversationId = params != null ? params.getConversationId() : null;
                    execCtx.accumulateTokens(finalUsage[0], finalUsage[1]);
                    // usage 校准（同 finishRound）：追加最终回复前回灌本轮真实 prompt_tokens
                    if (contextCompactor != null && finalUsage[0] > 0) {
                        contextCompactor.calibrate(messages, (int) finalUsage[0]);
                    }
                    // 将最终答案作为 AssistantMessage 追加到 messages，供终态落库捕获
                    if (!answerBuffer.isEmpty() || !reasoningBuffer.isEmpty()) {
                        Map<String, Object> props = Map.of("reasoningContent", reasoningBuffer.toString());
                        AssistantMessage finalAssistant = AssistantMessage.builder()
                                .content(answerBuffer.toString())
                                .properties(props)
                                .build();
                        synchronized (messages) {
                            messages.add(finalAssistant);
                            execCtx.appendOriginalMessage(finalAssistant);
                        }
                    }
                    // 标记终态：显式落库后再 complete sink，避免 doFinally 时序竞态
                    execCtx.markTerminal("completed");
                    sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_COMPLETE);
                    fireAfterCallOnce(execCtx, answerBuffer.toString(), 0);
                    sink.tryEmitNext(new AgentStreamEvent.Complete(
                            execCtx.getTotalPromptTokens(), execCtx.getTotalCompletionTokens(),
                            conversationId, execCtx.getSessionId(), null));
                    sink.tryEmitComplete();
                })
                .onErrorResume(err -> {
                    sessionPersister.recordLlmError(execCtx, llmInvoker.getLastRequestJson(), execCtx.getTotalRounds(), retryAttempt, maxRetries, err.getMessage(), System.currentTimeMillis() - startTime);
                    if (!hookManager.isEmpty()) {
                        hookManager.fireEvent(new ErrorEvent(
                                execCtx, err, "forceFinal", retryAttempt, retryAttempt < maxRetries));
                    }
                    return llmInvoker.handleStreamError(err, retryAttempt, sink,
                            () -> {
                                String cid = params != null ? params.getConversationId() : null;
                                if (taskManager != null && cid != null && !taskManager.isActiveTask(cid, currentTask)) {
                                    log.debug("Task stopped, skip retry: conversationId={}", cid);
                                    return;
                                }
                                forceFinalStream(messages, sink, params, execCtx, query, retryAttempt + 1);
                            },
                            "forceFinal stream error",
                            () -> {
                                execCtx.markTerminal("error");
                                sessionPersister.persistOnTerminal(execCtx, messages, SignalType.ON_ERROR);
                            },
                            () -> completeEvent(execCtx));
                })
                .subscribe();

        // 同 scheduleRound：每轮刷新 disposable，保证 stopTask 可中断当前在飞的 forceFinal 流。
        String conversationId = params != null ? params.getConversationId() : null;
        if (taskManager != null && conversationId != null) {
            taskManager.setDisposable(conversationId, disposable);
        }
    }

}
