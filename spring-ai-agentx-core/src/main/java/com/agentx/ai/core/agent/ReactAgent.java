package com.agentx.ai.core.agent;

import com.agentx.ai.core.context.ContextCompactor;
import com.agentx.ai.core.hook.ContextCompactionHook;
import com.agentx.ai.core.context.ContextPolicy;
import com.agentx.ai.core.context.ContextPressure;
import com.agentx.ai.core.context.TokenEstimator;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.context.compress.NoOpOffloadStore;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.context.compress.SessionBackedOffloadStore;
import com.agentx.ai.core.context.compress.strategy.HistoricalToolListStrategy;
import com.agentx.ai.core.context.compress.strategy.LargeMsgOffloadWithKeepStrategy;
import com.agentx.ai.core.context.compress.strategy.LargeMsgOffloadNoKeepStrategy;
import com.agentx.ai.core.context.compress.strategy.CurrentRoundLargeMsgStrategy;
import com.agentx.ai.core.context.compress.strategy.GlobalFallbackSummaryStrategy;
import com.agentx.ai.core.advisors.PauseAdvisor;
import com.agentx.ai.core.advisors.RequestLoggingAdvisor;
import com.agentx.ai.core.agent.internal.AgentLoopExecutor;
import com.agentx.ai.core.agent.internal.AgentTaskManager;
import com.agentx.ai.core.agent.internal.SubAgentInterruptRegistry;
import com.agentx.ai.core.background.BackgroundPolicies;
import com.agentx.ai.core.background.BackgroundTaskRegistry;
import com.agentx.ai.core.background.BackgroundTaskStore;
import com.agentx.ai.core.background.ListBackgroundTasksTool;
import com.agentx.ai.core.background.WaitTasksTool;
import com.agentx.ai.core.exception.AgentErrorCode;
import com.agentx.ai.core.exception.AgentException;
import com.agentx.ai.core.interrupt.PauseStateStore;
import com.agentx.ai.core.interrupt.InMemoryPauseStateStore;
import com.agentx.ai.core.interrupt.PauseReason;
import com.agentx.ai.core.task.InMemoryTaskBoardStore;
import com.agentx.ai.core.task.TaskBoardStore;
import com.agentx.ai.core.task.TaskBoardTools;
import com.agentx.ai.core.model.AgentResult;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.PauseState;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.model.ThinkingMode;
import com.agentx.ai.core.hook.AgentHook;
import com.agentx.ai.core.memory.LongTermMemoryConfig;
import com.agentx.ai.core.memory.LongTermMemoryManager;
import com.agentx.ai.core.memory.store.DataSourceStorageFactory;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import com.agentx.ai.core.memory.store.ConversationStore;
import com.agentx.ai.core.observability.TracingHook;
import com.agentx.ai.core.sandbox.*;
import com.agentx.ai.core.sandbox.snapshot.InMemorySnapshotMetadataStore;
import com.agentx.ai.core.sandbox.snapshot.JdbcSnapshotMetadataStore;
import com.agentx.ai.core.sandbox.snapshot.LocalSnapshotStorage;
import com.agentx.ai.core.sandbox.snapshot.SnapshotMetadataStore;
import com.agentx.ai.core.sandbox.snapshot.SnapshotStorage;
import com.agentx.ai.core.tools.AskUserTool;
import com.agentx.ai.core.tools.ContextReloadTool;
import com.agentx.ai.core.trace.TraceStore;
import com.agentx.ai.core.tools.SubAgentTool;
import com.agentx.ai.core.utils.ToolMergeUtil;
import com.agentx.ai.core.tools.toolsearch.DeferredToolRegistry;
import com.agentx.ai.core.tools.toolsearch.ToolSearchConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * ReactAgent - 基于 ReAct 范式的智能体实现。
 * <p>
 * 实现 Reasoning（推理）+ Acting（行动）循环模式，通过多轮对话完成复杂任务。
 * 支持自动多轮推理和工具调用、流式输出、会话记忆管理。
 * <p>
 * ChatClient 必须配置 internalToolExecutionEnabled(false) 以将工具执行权转交给框架。
 *
 * @author bigchui
 *
 */
public class ReactAgent {

    private static final Logger log = LoggerFactory.getLogger(ReactAgent.class);

    /**
     * 唤醒轮的输入消息：本轮没有用户输入，实际的后台任务结果由开场检查注入在前，
     * 这条消息只负责告知模型本轮目的（结果在上方 <background_task_result> 消息里）。
     */
    private static final String WAKEUP_QUERY =
            "[系统通知] 本轮没有新的用户消息，会话中有已完成的后台任务结果（见上方 <background_task_result> 消息）。"
                    + "请基于这些结果向用户汇报进展，或继续推进相关任务。";

    private final String name;
    private final String description;
    private final ChatClient chatClient;
    private final ChatModel chatModel;
    private final int maxRounds;
    private final List<ToolCallback> tools;
    private final List<Advisor> advisors;
    private final AgentTaskManager taskManager;
    private final String instructions;
    private SessionMessageStore sessionMessageStore;
    private final ConversationStore conversationStore;
    private final LongTermMemoryManager longTermMemoryManager;
    private final DataSource dataSource;
    private boolean enableSession;
    /** 消息分区归属：master 或子 agent 名。 */
    private String agentKey = "master";
    /** 父调用 session_id（派生本 subagent 的 master 调用）。 */
    private String parentSessionId;
    /** 父调用 toolCall id（派生本 subagent 的工具调用）。 */
    private String parentToolCallId;
    private final List<AgentHook> hooks;
    private final ThinkingMode thinkingMode;
    private final int maxRetries;
    private final ContextPolicy contextPolicy;
    private final SandboxConfig sandboxConfig;
    private final SandboxManager sandboxManager;
    private final DeferredToolRegistry deferredToolRegistry;
    private TraceStore traceStore;
    private final boolean enableTrace;
    private final ObservationRegistry observationRegistry;
    /** 父 Agent 透传的 Tracer：子 Agent 未显式配置 TracingHook 时，自动产出可观测性 span。 */
    private Tracer tracer;
    /** 会话级任务黑板（可选）：启用后委派结果自动落行；只读查询工具由调用方注册（子 Agent 执行结果共享区）。 */
    private TaskBoardStore taskBoardStore;
    /** 后台任务登记表（null 表示未启用延迟工具后台化）。 */
    private final BackgroundTaskRegistry backgroundRegistry;
    /** 阶段阈值（毫秒）：工具执行超过该时长未返回即转后台。 */
    private final long backgroundStageTimeoutMs;
    /** 唤醒回调（可选）：后台任务结果待投递且会话空闲时触发，事件流交宿主消费。 */
    private final BiConsumer<String, Flux<AgentStreamEvent>> backgroundWakeup;

    /**
     * Agent 暂停状态存储。默认内存实现，可通过 {@link Builder#stateStore(PauseStateStore)} 自定义。
     * <p>用于 {@link #interrupt(String)} 时自动持久化 PauseState，
     * 配合 {@link #hasInterruptedState(String)} / {@link #resumeStream(String)} 实现断点重连。
     */
    private final PauseStateStore stateStore;

    private ReactAgent(Builder builder, SessionMessageStore sessionMessageStore,
                       ConversationStore conversationStore,
                       LongTermMemoryManager longTermMemoryManager,
                       TraceStore traceStore,
                       PauseStateStore stateStore) {
        this.deferredToolRegistry = builder.deferredToolRegistry;

        // 开启上下文压缩且有会话存储时，注入 context_reload 工具（LLM 按需取回 offload 原文）
        // 必须在构建 ChatClient 前注入，否则 LLM 请求不携带该工具定义
        if (builder.contextPolicy != null && builder.enableSession && sessionMessageStore != null) {
            builder.tools.addAll(List.of(ToolCallbacks.from(new ContextReloadTool(sessionMessageStore))));
        }

        // 构建 ChatClient，统一配置工具选项和 Advisors
        // observationRegistry 非空时注入，使 ChatClient/Advisor 层 observation 生效（宿主负责提供配好导出器的 registry）
        ChatClient.Builder clientBuilder = builder.observationRegistry != null
                ? ChatClient.builder(builder.chatModel, builder.observationRegistry, null, null)
                : ChatClient.builder(builder.chatModel);

        // 添加 Advisors
        if (!builder.advisors.isEmpty()) {
            clientBuilder.defaultAdvisors(builder.advisors.toArray(new Advisor[0]));
        }

        // 配置工具选项 - 当有 deferredToolRegistry 时，ChatClient 只包含 alwaysLoad 工具
        List<ToolCallback> activeTools = builder.tools;
        var toolOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(activeTools.toArray(new ToolCallback[0]))
                .internalToolExecutionEnabled(false)
                .build();

        // 同时设置 defaultOptions 和 defaultToolCallbacks
        clientBuilder.defaultOptions(toolOptions);
        clientBuilder.defaultToolCallbacks(activeTools.toArray(new ToolCallback[0]));

        this.chatClient = clientBuilder.build();
        this.name = builder.name;
        this.description = builder.description;
        this.agentKey = builder.agentKey;
        this.chatModel = builder.chatModel;
        this.maxRounds = builder.maxRounds;
        this.tools = List.copyOf(builder.tools);
        this.advisors = List.copyOf(builder.advisors);
        this.taskManager = builder.taskManager;
        this.instructions = builder.instructions;
        this.sessionMessageStore = sessionMessageStore;
        this.conversationStore = conversationStore;
        this.longTermMemoryManager = longTermMemoryManager;
        this.dataSource = builder.dataSource;
        this.enableSession = builder.enableSession;
        this.hooks = builder.hooks;
        this.thinkingMode = builder.thinkingMode;
        this.maxRetries = builder.maxRetries;
        this.contextPolicy = builder.contextPolicy;
        this.sandboxConfig = builder.sandboxConfig;
        this.sandboxManager = buildSandboxManager(builder);
        this.traceStore = traceStore;
        this.enableTrace = builder.enableTrace;
        this.stateStore = stateStore;
        this.observationRegistry = builder.observationRegistry;
        this.tracer = builder.tracer;
        this.taskBoardStore = builder.taskBoardStore;
        this.backgroundRegistry = builder.backgroundRegistry;
        this.backgroundStageTimeoutMs = builder.backgroundStageTimeoutMs;
        this.backgroundWakeup = builder.backgroundWakeup;

        // 唤醒轮（选配）：后台任务完成且会话空闲时主动发起新一轮。
        // 框架只负责开轮与产生事件流，事件流交由宿主回调消费（如转发 WebSocket）；
        // 宿主不订阅时 Flux 不执行，结果仍留在登记表，由下一轮开场检查兜底投递。
        if (builder.backgroundWakeup != null && backgroundRegistry != null) {
            BiConsumer<String, Flux<AgentStreamEvent>> listener = builder.backgroundWakeup;
            backgroundRegistry.onCompleted(task -> {
                String conversationId = task.getConversationId();
                if (taskManager.hasRunningTask(conversationId)) {
                    // 会话正忙：什么都不做，结果留给下一轮开场检查
                    return;
                }
                try {
                    listener.accept(conversationId, wake(conversationId));
                } catch (Exception e) {
                    log.warn("[ReactAgent] 后台任务唤醒触发失败: conversationId={}", conversationId, e);
                }
            });
        }
    }

    private static SandboxManager buildSandboxManager(Builder builder) {
        SandboxConfig config = builder.sandboxConfig;
        if (config == null) {
            return null;
        }
        SandboxBackend backend = config.getBackend();
        if (!backend.isAvailable()) {
            if (config.isStrictMode()) {
                throw new IllegalStateException("沙箱后端不可用（严格模式）: "
                        + backend.getClass().getSimpleName());
            }
            log.warn("[ReactAgent] 沙箱后端不可用，跳过沙箱，退化为宿主执行");
            return null;
        }
        SnapshotStorage snapshotStorage = config.getSnapshotStorage();
        if (snapshotStorage == null) {
            snapshotStorage = new LocalSnapshotStorage(config.getSnapshotDir());
            log.info("[ReactAgent] 快照存储: LocalSnapshotStorage(dir={})", config.getSnapshotDir());
        } else {
            log.info("[ReactAgent] 快照存储: {}", snapshotStorage.getClass().getSimpleName());
        }
        SnapshotMetadataStore metadataStore = config.getSnapshotMetadataStore();
        if (metadataStore == null) {
            metadataStore = builder.dataSource != null
                    ? new JdbcSnapshotMetadataStore(builder.dataSource)
                    : new InMemorySnapshotMetadataStore();
            if (metadataStore instanceof JdbcSnapshotMetadataStore jdbc) {
                jdbc.initialize();
            }
        }
        log.info("[ReactAgent] 沙箱已启用: backend={}, scope={}",
                backend.getClass().getSimpleName(), config.getIsolationScope());
        return new SandboxManager(config, backend, snapshotStorage, metadataStore);
    }

    /**
     * 创建 Builder
     */
    public static Builder builder() {
        return new Builder();
    }

    private AgentLoopExecutor createExecutor() {
        // 从 PauseAdvisor 中提取 askUserToolName，供 ToolCallExecutor 的 resume 逻辑使用
        String askUserToolName = null;
        for (Advisor advisor : advisors) {
            if (advisor instanceof PauseAdvisor pa) {
                if (pa.getAskUserToolName() != null) {
                    askUserToolName = pa.getAskUserToolName();
                }
            }
        }

        // Hook 列表：用户 Hook + 按需引入的上下文压缩 Hook（压缩 Hook 优先级最高，置列表首部）
        List<AgentHook> allHooks = new ArrayList<>(hooks != null ? hooks : List.of());

        // offloadStore：会话启用时构建，供上下文压缩 offload + 工具结果源头卸载共用
        OffloadStore offloadStore = (enableSession && sessionMessageStore != null)
                ? new SessionBackedOffloadStore(sessionMessageStore, agentKey)
                : new NoOpOffloadStore();

        var executorBuilder = AgentLoopExecutor.builder()
                .chatClient(chatClient)
                .maxRounds(maxRounds)
                .tools(tools)
                .taskManager(taskManager)
                .sessionMessageStore(sessionMessageStore)
                .conversationStore(conversationStore)
                .instructions(instructions)
                .chatModel(chatModel)
                .longTermMemoryManager(longTermMemoryManager)
                .enableSession(enableSession)
                .agentKey(agentKey)
                .agentName(name)
                .parentSessionId(parentSessionId)
                .parentToolCallId(parentToolCallId)
                .enableTrace(enableTrace)
                .askUserToolName(askUserToolName)
                .thinkingMode(thinkingMode)
                .maxRetries(maxRetries)
                .advisors(advisors)
                .observationRegistry(observationRegistry)
                .offloadStore(offloadStore)
                .toolResultEvictionTokens(this.contextPolicy != null
                        ? this.contextPolicy.toolResultEvictionTokens() : 0)
                .taskBoardStore(taskBoardStore)
                .backgroundRegistry(backgroundRegistry)
                .backgroundStageTimeoutMs(backgroundStageTimeoutMs)
                // 会话空闲补投递：任务在会话忙时完成的话，完成回调触发的唤醒会因忙被挡成空流，
                // 主轮正常结束（任务注销后）由执行器触发本钩子开唤醒轮
                .streamEndWakeup(backgroundWakeup != null && backgroundRegistry != null
                        ? conversationId -> backgroundWakeup.accept(conversationId, wake(conversationId))
                        : null);

        // 上下文压缩（可选，按需引入 ContextCompactionHook）
        if (this.contextPolicy != null) {
            LlmSummarizer summarizer = new LlmSummarizer(this.chatModel);
            List<CompressionStrategy> chain = new ArrayList<>();
            chain.add(new HistoricalToolListStrategy());
            chain.add(new LargeMsgOffloadWithKeepStrategy());
            chain.add(new LargeMsgOffloadNoKeepStrategy());
            chain.add(new CurrentRoundLargeMsgStrategy());
            chain.add(new GlobalFallbackSummaryStrategy(summarizer));
            // 全口径压力估算：工具 schema 是每轮固定开销，计入门禁（懒计算 + 缓存；
            // deferred 工具取全量注册表，作为 active 子集的保守上界）
            ContextPressure pressure = new ContextPressure(this::estimateSchemaTokens);
            ContextCompactor compactor = new ContextCompactor(
                    this.contextPolicy, this.chatModel,
                    offloadStore, sessionMessageStore,
                    chain, summarizer, this.agentKey, this.tracer, pressure);
            // 压缩 Hook 置列表首部（priority=Integer.MAX_VALUE 已确保最先执行）
            allHooks.add(0, new ContextCompactionHook(compactor));
            // 传给执行器：LLM 上下文超限错误重试前强制压缩（绕过外层门禁）
            executorBuilder.contextCompactor(compactor);
        }

        // 沙箱（可选，按需引入 SandboxHook）
        if (this.sandboxManager != null) {
            allHooks.add(new com.agentx.ai.core.hook.SandboxHook(this.sandboxManager));
        }

        // 子 Agent 未显式配置 TracingHook 时，复用父的 Tracer 自动产出可观测性 span
        if (this.tracer != null && allHooks.stream().noneMatch(h -> h instanceof TracingHook)) {
            allHooks.add(new TracingHook(this.tracer));
        }

        executorBuilder.hooks(allHooks);

        // 长期记忆（可选）
        if (longTermMemoryManager != null) {
            executorBuilder.longTermMemoryManager(longTermMemoryManager);
        }

        // 延迟工具注册（可选）
        if (deferredToolRegistry != null) {
            executorBuilder.deferredToolRegistry(deferredToolRegistry);
        }

        // 审计 trace（可选）
        if (traceStore != null) {
            executorBuilder.traceStore(traceStore);
        }

        // 中断状态持久化（必有默认实现）
        if (stateStore != null) {
            executorBuilder.stateStore(stateStore);
        }

        return executorBuilder.build();
    }

    /**
     * 估算工具 schema 的静态 token 开销（常驻工具 + deferred 全量注册表作保守上界），
     * 单工具估算逻辑见 {@link TokenEstimator#estimateToolSchema}。
     * 供 ContextPressure 作为静态开销计入压缩门禁。
     */
    private int estimateSchemaTokens() {
        List<ToolCallback> all = new ArrayList<>(tools != null ? tools : List.of());
        if (deferredToolRegistry != null) {
            all.addAll(deferredToolRegistry.getAllDeferredTools().values());
        }
        int tokens = 0;
        for (ToolCallback tool : all) {
            tokens += TokenEstimator.estimateToolSchema(tool.getToolDefinition());
        }
        return tokens;
    }

    /**
     * 同步调用 Agent
     *
     * @param query 用户消息
     * @return Agent 响应文本
     */
    public String call(String query) {
        return call(query, RunnableParams.empty());
    }

    /**
     * 同步调用 Agent（带参数）
     *
     * @param query  用户消息
     * @param params 调用参数
     * @return Agent 响应文本
     */
    public String call(String query, RunnableParams params) {
        if (params == null) {
            params = RunnableParams.empty();
        }
        AgentResult result = createExecutor().call(query, params);
        return result.answer();
    }

    /**
     * 流式调用 Agent
     *
     * @param query 用户消息
     * @return 文本流
     */
    public Flux<String> stream(String query) {
        return stream(query, RunnableParams.empty());
    }

    /**
     * 流式调用 Agent（带参数）
     *
     * @param query  用户消息
     * @param params 调用参数
     * @return 文本流（过滤掉暂停事件）
     */
    public Flux<String> stream(String query, RunnableParams params) {
        if (params == null) {
            params = RunnableParams.empty();
        }
        return createExecutor().stream(query, params)
                .filter(e -> e instanceof AgentStreamEvent.Text)
                .map(e -> ((AgentStreamEvent.Text) e).content());
    }

    // ==================== AgentResult API (完整场景) ====================

    /**
     * 同步调用 Agent，返回完整结果（包含暂停状态）。
     *
     * @param query  用户消息
     * @param params 调用参数
     * @return AgentResult（Completed 或 Paused）
     */
    public AgentResult callForResult(String query, RunnableParams params) {
        if (params == null) {
            params = RunnableParams.empty();
        }
        return createExecutor().call(query, params);
    }

    /**
     * 流式调用 Agent，返回完整事件流（包含暂停事件）。
     *
     * @param query  用户消息
     * @param params 调用参数
     * @return AgentStreamEvent 流
     */
    public Flux<AgentStreamEvent> streamForResult(String query, RunnableParams params) {
        if (params == null) {
            params = RunnableParams.empty();
        }
        return createExecutor().stream(query, params);
    }

    // ==================== 后台任务唤醒 API ====================

    /**
     * 唤醒轮：由框架（而非用户）发起一轮对话，投递该会话已完成未投递的后台任务结果。
     *
     * <p>典型触发方是 {@link Builder#backgroundWakeup(BiConsumer)} 注册的完成回调：
     * 后台任务完成且会话空闲时框架自动调起。宿主也可显式调用（如页面重连时补投递）。
     *
     * <p>归属：唤醒轮身份直接取任务登记的 userId（原调用的 userId），
     * 落库轮次与会话归属一致，宿主无需传参。
     *
     * <p>行为约定：
     * <ul>
     *   <li>没有待投递结果或会话正忙时返回 {@code Flux.empty()}，不产生任何 LLM 调用</li>
     *   <li>返回的事件流与 {@link #streamForResult} 完全同构，复用同一套执行管道与落库链路</li>
     *   <li>Flux 是惰性的：宿主不订阅则本轮不执行，结果留在登记表由下次对话兜底注入</li>
     * </ul>
     *
     * @param conversationId 会话 ID
     * @return 唤醒轮事件流（无待投递结果时为空流）
     */
    public Flux<AgentStreamEvent> wake(String conversationId) {
        // defer 保证惰性：归属解析、忙闲判定、开轮全部推迟到订阅时（宿主丢弃 Flux 则本轮完全不发生）
        return Flux.defer(() -> {
            String userId = backgroundRegistry != null
                    ? backgroundRegistry.findOwnerUserId(conversationId) : null;
            RunnableParams params = userId == null || userId.isBlank()
                    ? null : RunnableParams.builder().userId(userId).build();
            return wake(conversationId, params);
        });
    }

    /**
     * 唤醒轮（带参数）：宿主可透传 userId 等调用参数，保持与原会话一致的会话/记忆归属。
     *
     * @param conversationId 会话 ID（优先于 params 中的 conversationId）
     * @param params         调用参数（可为 null）
     * @return 唤醒轮事件流（无待投递结果时为空流）
     */
    public Flux<AgentStreamEvent> wake(String conversationId, RunnableParams params) {
        // defer 必须包住全部判定与执行：stream() 是立即执行的（登记任务、开场检查投递、
        // 启动 LLM 轮都发生在返回 Flux 之前），不 defer 则宿主丢弃 Flux 也会真实开轮，
        // 且会话并发槽只能由订阅侧的 doFinally 释放——丢弃即泄漏
        return Flux.defer(() -> doWake(conversationId, params));
    }

    private Flux<AgentStreamEvent> doWake(String conversationId, RunnableParams params) {
        if (backgroundRegistry == null || conversationId == null
                || !backgroundRegistry.hasUndelivered(conversationId)) {
            return Flux.empty();
        }
        if (taskManager.hasRunningTask(conversationId)) {
            // 会话正忙：结果留给下一轮开场检查，不抢并发
            return Flux.empty();
        }
        RunnableParams effective = RunnableParams.builder()
                .conversationId(conversationId)
                .userId(params != null ? params.getUserId() : null)
                .addParams(params != null ? params.getCustomParams() : Map.of())
                .addToolParams(params != null ? params.getToolParams() : Map.of())
                .build();
        return createExecutor().stream(WAKEUP_QUERY, effective)
                // 并发兜底：多个任务几乎同时完成时可能撞上对方唤醒轮，登记失败按空流处理（对齐"忙时返回空流"约定）
                .onErrorResume(e -> e instanceof AgentException ae && ae.getCode() == AgentErrorCode.CONCURRENT_EXECUTION
                        ? Flux.empty() : Flux.error(e));
    }

    // ==================== 恢复 API ====================

    /**
     * 从暂停状态恢复同步执行。
     *
     * @param state       暂停状态
     * @param toolResults 工具调用结果 (key=toolCallId, value=结果文本)
     * @return AgentResult（Completed 或 Paused）
     */
    public AgentResult resume(PauseState state, Map<String, String> toolResults) {
        return createExecutor().resume(state, toolResults);
    }

    /**
     * 从暂停状态恢复流式执行。
     *
     * @param state       暂停状态
     * @param toolResults 工具调用结果
     * @return AgentStreamEvent 流
     */
    public Flux<AgentStreamEvent> resumeStream(PauseState state, Map<String, String> toolResults) {
        return createExecutor().resumeStream(state, toolResults);
    }

    /**
     * 停止指定会话的流式任务
     *
     * @param conversationId 会话 ID
     * @return 是否成功停止
     */
    public boolean stopStream(String conversationId) {
        if (taskManager == null) {
            return false;
        }
        // 先停 master（移除任务，使子 Agent 完成回调不再调度新轮），再广播停止子 Agent
        boolean stopped = taskManager.stopTask(conversationId);
        SubAgentInterruptRegistry.stopAll(conversationId);
        return stopped;
    }

    // ==================== 用户主动中断与恢复 ====================

    /**
     * 用户主动中断当前会话的执行。
     * <p>
     * 触发已注册的中断回调：在 {@link PauseStateStore} 中持久化当前 PauseState，
     * 发射 {@link AgentStreamEvent.Paused} 事件（reason={@link PauseReason#USER_INTERRUPT}），
     * 然后停止 LLM 流式订阅。
     *
     * <p>工具执行阶段被中断时，框架无法取消已发出的外部调用（如 MCP / HTTP），
     * 副作用可能已部分发生。PauseState.interruptPhase 标识具体阶段，
     * 恢复时按工具幂等性策略重放 pendingToolCalls。
     *
     * @param conversationId 会话 ID
     * @param message        中断说明消息（可为 null，会附加到 PauseState.interruptMessage）
     * @return true 表示任务存在并已触发中断流程
     */
    public boolean interrupt(String conversationId, String message) {
        if (taskManager == null) {
            return false;
        }
        return taskManager.interrupt(conversationId, message);
    }

    /**
     * 用户主动中断（无消息说明）。
     */
    public boolean interrupt(String conversationId) {
        return interrupt(conversationId, null);
    }

    /**
     * 检查指定会话是否存在未恢复的中断状态。
     *
     * @param conversationId 会话 ID
     * @return true 表示存在可恢复的 PauseState
     */
    public boolean hasInterruptedState(String conversationId) {
        if (stateStore == null || conversationId == null) {
            return false;
        }
        return stateStore.exists(conversationId);
    }

    /**
     * 获取指定会话的中断状态（用于应用层展示"上次有未完成任务"）。
     *
     * @param conversationId 会话 ID
     * @return PauseState，不存在返回 null
     */
    public PauseState getInterruptedState(String conversationId) {
        if (stateStore == null || conversationId == null) {
            return null;
        }
        return stateStore.findByConversationId(conversationId);
    }

    /**
     * 丢弃指定会话的中断状态（用户选择"放弃"）。
     *
     * @param conversationId 会话 ID
     * @return true 表示实际删除了状态
     */
    public boolean discardInterruptedState(String conversationId) {
        if (stateStore == null || conversationId == null) {
            return false;
        }
        return stateStore.delete(conversationId);
    }

    /**
     * 按会话 ID 从中断状态恢复流式执行。
     * <p>
     * 等价于：先从 {@link #getInterruptedState(String)} 取回 PauseState，
     * 再调用 {@link #resumeStream(PauseState, Map)}（空 toolResults，
     * 触发 pendingToolCalls 按既定策略重放）。
     *
     * @param conversationId 会话 ID
     * @return AgentStreamEvent 流；状态不存在时返回 Flux.error
     */
    public Flux<AgentStreamEvent> resumeStream(String conversationId) {
        return resumeStream(conversationId, null);
    }

    /**
     * 按会话 ID 从中断状态恢复流式执行，并附带用户中断后补充的新消息。
     * <p>
     * 用户中断后通常会想澄清或调整需求（如"换成 X 方向"），
     * {@code resumeQuery} 会作为新的 UserMessage 追加到恢复后的消息列表末尾，
     * 让 Agent 在继续执行前先看到用户的补充说明。
     *
     * @param conversationId 会话 ID
     * @param resumeQuery    用户中断后补充的新消息（可为 null）
     * @return AgentStreamEvent 流；状态不存在时返回 Flux.error
     */
    public Flux<AgentStreamEvent> resumeStream(String conversationId, String resumeQuery) {
        PauseState state = getInterruptedState(conversationId);
        if (state == null) {
            return Flux.error(new IllegalStateException(
                    "No interrupted state for conversation: " + conversationId));
        }
        return createExecutor().resumeStream(state, Map.of(), resumeQuery);
    }

    /**
     * 检查指定会话是否有正在运行的任务
     *
     * @param conversationId 会话 ID
     * @return 是否有正在运行的任务
     */
    public boolean hasRunningTask(String conversationId) {
        if (taskManager == null) {
            return false;
        }
        return taskManager.hasRunningTask(conversationId);
    }

    /**
     * 获取当前运行中的任务数量
     *
     * @return 任务数量
     */
    public int getRunningTaskCount() {
        if (taskManager == null) {
            return 0;
        }
        return taskManager.getTaskCount();
    }

    // ==================== Getters ====================

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    /**
     * 配置为子 Agent（不继承任务黑板）：agentKey 默认取 name（调用方已显式指定则保留）。
     * 黑板存储归 master 所有，本重载会把子 Agent 的 store 置空——需要共享黑板时用四参重载。
     */
    public void configureAsSubAgent(TraceStore parentTraceStore, SessionMessageStore parentSessionMessageStore,
                                    Tracer parentTracer) {
        configureAsSubAgent(parentTraceStore, parentSessionMessageStore, parentTracer, null);
    }

    /**
     * 配置为子 Agent（完整重载）：额外继承父的任务黑板（运行时经 ToolContext 供查询工具使用）。
     * 黑板查询工具不在此自动挂载，由调用方按需注册。
     */
    public void configureAsSubAgent(TraceStore parentTraceStore, SessionMessageStore parentSessionMessageStore,
                                    Tracer parentTracer, TaskBoardStore parentTaskBoardStore) {
        if (parentTraceStore != null) {
            this.traceStore = parentTraceStore;
        }
        if (parentSessionMessageStore != null) {
            this.sessionMessageStore = parentSessionMessageStore;
        }
        if (parentTracer != null) {
            this.tracer = parentTracer;
        }
        // 黑板存储归 master 所有（会话级）：父级未启用（null）时一并覆盖，
        // 子 Agent 不保留构建期自建的 store，查询工具会明确返回「黑板不可用」，避免静默查空
        this.taskBoardStore = parentTaskBoardStore;
        if (this.agentKey == null || "master".equals(this.agentKey)) {
            this.agentKey = this.name;
        }
    }

    /**
     * 设置父调用溯源（master 的 session_id 与派生本 subagent 的 toolCall id）。由 SubAgentTool 在委派前调用。
     */
    public void configureSubAgentParent(String parentSessionId, String parentToolCallId) {
        this.parentSessionId = parentSessionId;
        this.parentToolCallId = parentToolCallId;
    }

    public ChatClient getChatClient() {
        return chatClient;
    }

    public ChatModel getChatModel() {
        return chatModel;
    }

    public String getInstructions() {
        return instructions;
    }

    public List<Advisor> getAdvisors() {
        return advisors;
    }

    public List<ToolCallback> getTools() {
        return tools;
    }

    public AgentTaskManager getTaskManager() {
        return taskManager;
    }

    public int getMaxRounds() {
        return maxRounds;
    }

    /**
     * 合并多个工具数组，按工具名称去重。
     * 委托给 {@link ToolMergeUtil#mergeTools}。
     *
     * @param toolArrays 工具数组
     * @return 合并并去重后的工具数组
     */
    @SafeVarargs
    public static ToolCallback[] mergeTools(ToolCallback[]... toolArrays) {
        return ToolMergeUtil.mergeTools(toolArrays);
    }

    /**
     * Builder 模式构建 ReactAgent
     */
    public static class Builder {
        private String name;
        private String description;
        private String agentKey = "master";
        private ChatModel chatModel;
        private final List<ToolCallback> tools = new ArrayList<>();
        private final List<Advisor> advisors = new ArrayList<>();
        private int maxRounds = 100;
        private AgentTaskManager taskManager;
        private String instructions;
        private DataSource dataSource;
        private LongTermMemoryConfig longTermMemoryConfig;
        private boolean enableSession = true;
        private boolean askUser = false;
        private final List<AgentHook> hooks = new ArrayList<>();
        private ThinkingMode thinkingMode = ThinkingMode.DISABLED;
        private int maxRetries = 3;
        private ContextPolicy contextPolicy;
        private SandboxConfig sandboxConfig;
        private DeferredToolRegistry deferredToolRegistry;
        private boolean enableTrace = true;
        private ObservationRegistry observationRegistry;
        private Tracer tracer;
        private TaskBoardStore taskBoardStore;
        private PauseStateStore stateStore;
        private long backgroundStageTimeoutMs = 0;
        private boolean backgroundWaitTool = true;
        private BiConsumer<String, Flux<AgentStreamEvent>> backgroundWakeup;
        private BackgroundTaskRegistry backgroundRegistry;
        private BackgroundTaskStore backgroundStore;
        private final List<Supplier<ReactAgent>> subAgentProviders = new ArrayList<>();

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public String getName() {
            return name;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        /**
         * 设置 agent 归属标识（agent_key）。master 为默认值，动态派生的子 Agent 用此区分
         * trace/session 分区。通常无需手动设置，预定义子 Agent 会由 build() 自动注入。
         */
        public Builder agentKey(String agentKey) {
            this.agentKey = agentKey;
            return this;
        }

        public Builder chatModel(ChatModel chatModel) {
            this.chatModel = chatModel;
            return this;
        }

        /**
         * 注入 ObservationRegistry，使 ChatClient/Advisor 层 observation 生效
         * （配合宿主的 micrometer-tracing + OTel 导出器，如 Opik/Tempo/Jaeger）。
         * 默认不注入（NOOP，不产生观测数据）。
         */
        public Builder observationRegistry(ObservationRegistry observationRegistry) {
            this.observationRegistry = observationRegistry;
            return this;
        }

        public Builder tracer(Tracer tracer) {
            this.tracer = tracer;
            return this;
        }

        /**
         * 启用会话级任务黑板：委派结果自动落行（查询工具由调用方注册，见 {@code TaskBoardTools.create()}）。
         * 传 null（默认）则完全不启用，零配置零侵入。
         */
        public Builder taskBoardStore(TaskBoardStore taskBoardStore) {
            this.taskBoardStore = taskBoardStore;
            return this;
        }

        public Builder tools(ToolCallback... tools) {
            if (tools != null) {
                for (ToolCallback tool : tools) {
                    this.tools.add(tool);
                }
            }
            return this;
        }

        public Builder tools(List<ToolCallback> tools) {
            if (tools != null) {
                this.tools.addAll(tools);
            }
            return this;
        }

        public Builder advisors(Advisor... advisors) {
            this.advisors.addAll(List.of(advisors));
            return this;
        }

        public Builder advisors(List<Advisor> advisors) {
            if (advisors != null) {
                this.advisors.addAll(advisors);
            }
            return this;
        }

        public Builder maxRounds(int maxRounds) {
            this.maxRounds = maxRounds;
            return this;
        }

        public Builder taskManager(AgentTaskManager taskManager) {
            this.taskManager = taskManager;
            return this;
        }

        public Builder instructions(String instructions) {
            this.instructions = instructions;
            return this;
        }

        public String getInstructions() {
            return instructions;
        }

        /**
         * 配置 DataSource，框架自动管理会话存储与追踪存储。
         * <p>
         * 框架将自动创建：
         * - SessionMessageStore：当前会话三态（agentx_session 表）
         * - ConversationStore：调用边界（agentx_conversation 表）
         * - TraceStore：LLM 调用审计（agentx_trace 表）
         * <p>
         * 长期记忆是独立维度，通过 {@link #longTermMemory(LongTermMemoryConfig)} 单独控制。
         * <p>
         * 依赖要求：spring-jdbc（或 spring-boot-starter-jdbc）
         *
         * @param dataSource 数据源
         */
        public Builder dataSource(DataSource dataSource) {
            this.dataSource = dataSource;
            return this;
        }

        /**
         * 启用长期记忆。传入 {@link LongTermMemoryConfig} 即启用，不调用即不启用。
         * <p>
         * 配置内封装了独立的 PgVector DataSource 与 EmbeddingModel，
         * 与 {@link #dataSource(DataSource)} 指向的关系型库互不相关。
         * <p>
         * 启用后，框架会：
         * <ul>
         *   <li>每次调用开始时按 userId + query 语义检索相关记忆，注入 system prompt</li>
         *   <li>调用终态（completed）后异步抽取本次 transcript 的可跨会话事实，写入向量库</li>
         *   <li>命中相似记忆时通过 LLM 合并，避免冲突</li>
         * </ul>
         *
         * @param config 长期记忆配置
         */
        public Builder longTermMemory(LongTermMemoryConfig config) {
            this.longTermMemoryConfig = config;
            return this;
        }

        /**
         * 是否启用会话历史记录（agentx_session）。
         * <p>
         * 禁用后，框架不保存对话历史到数据库，适用于 SubAgent 等无状态场景。
         * 默认启用。
         *
         * @param enabled true 启用（默认），false 禁用
         */
        public Builder enableSession(boolean enabled) {
            this.enableSession = enabled;
            return this;
        }

        /**
         * 启用 Human-in-the-Loop：Agent 可主动向用户提问。
         * <p>
         * 启用后框架自动：
         * - 注册 AskUserTool（LLM 可调用 ask_user 工具）
         * - 创建 PauseAdvisor 拦截 ask_user，暂停循环等待外部回答
         * <p>
         * 使用 callForResult / streamForResult 获取 AgentResult.Paused，
         * 然后调用 resume 继续对话。
         * <p>
         * 默认 false。需要自定义用户输入工具时，通过 {@code tools()} 注册工具，
         * 并通过 {@link PauseAdvisor.Builder#askUserTool(String)} 配置。
         *
         * @param askUser true 启用
         */
        public Builder askUser(boolean askUser) {
            this.askUser = askUser;
            return this;
        }

        /**
         * 注册 Hook，在 Agent 生命周期关键节点被调用。
         *
         * <p>示例：
         * <pre>{@code
         * .hooks(
         *     new SandboxHook(),
         *     new CompressionHook()
         * )
         * }</pre>
         *
         * @param hooks Hook 实例
         */
        public Builder hooks(AgentHook... hooks) {
            if (hooks != null) {
                this.hooks.addAll(List.of(hooks));
            }
            return this;
        }

        /**
         * 注册 Hook（List 形式）。
         *
         * @param hooks Hook 列表
         */
        public Builder hooks(List<AgentHook> hooks) {
            if (hooks != null) {
                this.hooks.addAll(hooks);
            }
            return this;
        }

        /**
         * 启用后，LLM 输出中的 &lt;think&gt;...&lt;/think&gt; 内容会被拆分为
         * {@link AgentStreamEvent.Thinking} 事件，标签外的内容为 {@link AgentStreamEvent.Text} 事件。
         * <p>
         * 适用于 MiniMax M2.7 <think>标签的模型。
         * 默认 false。
         *
         * @param enabled true 启用
         * @deprecated 使用 {@link #thinkingMode(ThinkingMode)} 替代，如 {@code thinkingMode(ThinkingMode.THINK_TAG)}
         */
        @Deprecated
        public Builder thinkTagEnabled(boolean enabled) {
            this.thinkingMode = enabled ? ThinkingMode.THINK_TAG : ThinkingMode.DISABLED;
            return this;
        }

        /**
         * 配置思考模型的输出格式。
         * <p>
         * 不同厂商的思考模型通过不同方式返回推理过程，调用方需根据模型类型选择对应模式：
         * <ul>
         *   <li>{@link ThinkingMode#THINK_TAG} - 思考内容嵌入 content 中的 &lt;think/&gt; 标签（MiniMax等）</li>
         *   <li>{@link ThinkingMode#REASONING_CONTENT} - 思考内容通过独立 reasoning_content 字段返回（DeepSeek、Qwen3.6 等）</li>
         * </ul>
         * <p>
         * 默认 {@link ThinkingMode#DISABLED}，不处理思考内容。
         *
         * @param thinkingMode 思考模式
         */
        public Builder thinkingMode(ThinkingMode thinkingMode) {
            this.thinkingMode = thinkingMode != null ? thinkingMode : ThinkingMode.DISABLED;
            return this;
        }

        /**
         * 配置 LLM 调用的最大重试次数。
         * <p>
         * 当 LLM 调用失败（网络异常、服务端错误等）时，框架自动重试。
         * 所有异常统一重试，不区分类型。
         * <p>
         * 流式模式下，重试时会发出 {@link AgentStreamEvent.Error} 事件通知调用方。
         * <p>
         * 默认 3 次。设为 0 禁用重试。
         *
         * @param maxRetries 最大重试次数
         */
        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        /**
         * 配置上下文压缩策略，启用后 Agent 在每轮 LLM 调用前自动压缩历史消息。
         * <p>
         * 压缩策略包括：
         * <ul>
         *   <li>micro_compact: 替换旧工具结果和长参数为占位符</li>
         *   <li>auto_compact: token 超阈值时用 LLM 摘要替换旧消息</li>
         * </ul>
         * <p>
         * 不配置时上下文压缩不启用，Agent 行为完全不变。
         *
         * <p>示例：
         * <pre>{@code
         * // 默认配置
         * .contextPolicy(ContextPolicy.defaults())
         *
         * // 自定义配置（32K 窗口模型，阈值按窗口比例自动派生）
         * .contextPolicy(ContextPolicy.builder()
         *     .contextWindowTokens(32_768)
         *     .lastKeep(80)
         *     .build())
         * }</pre>
         *
         * @param contextPolicy 压缩策略
         */
        public Builder contextPolicy(ContextPolicy contextPolicy) {
            this.contextPolicy = contextPolicy;
            return this;
        }

        /**
         * 配置沙箱，启用隔离执行。
         * <p>
         * 沙箱后端与专属配置在 {@code SandboxConfig.backend(...)} 中显式指定：
         * <pre>{@code
         * .sandbox(SandboxConfig.builder()
         *         .backend(DockerBackend.builder()
         *                 .image("ubuntu:22.04")
         *                 .build())
         *         .snapshotDir(Path.of("/data/agentx-snapshots"))
         *         .strictMode(true)
         *         .build())
         * }</pre>
         * <p>
         * 默认模式下后端不可用时自动退化为宿主执行；strictMode(true) 时构建直接失败，
         * 运行期获取失败时工具调用报错，均不降级。
         */
        public Builder sandbox(SandboxConfig sandboxConfig) {
            this.sandboxConfig = sandboxConfig;
            return this;
        }

        /**
         * 配置延迟加载工具，启用 ToolSearch 能力。
         * <p>
         * 启用后，这些工具不会一次性注入 ChatClient，而是由 LLM 按需搜索和加载。
         * LLM 在需要更多工具时调用 {@code tool_search} 元工具进行搜索。
         * <p>
         * 搜索模式：
         * <ul>
         *   <li>KEYWORD: 纯关键词匹配（Jieba 分词 + 打分排序）</li>
         *   <li>LLM: 纯 LLM 选择（构建精简 catalog，一次 LLM 调用）</li>
         *   <li>HYBRID: 先关键词匹配，无结果时 LLM 兜底（默认）</li>
         * </ul>
         * <p>
         * 不调用此方法时 ToolSearch 不启用，所有工具一次性注入，行为完全不变。
         *
         * <p>示例：
         * <pre>{@code
         * ReactAgent agent = ReactAgent.builder()
         *     .chatModel(chatModel)
         *     .tools(bashTool, readFileTool)              // alwaysLoad
         *     .deferredTools(ToolSearchConfig.defaults(),  // 搜索配置
         *         slackTool, emailTool, calendarTool)      // 延迟加载
         *     .build();
         * }</pre>
         *
         * @param config 搜索配置
         * @param tools  延迟加载的工具
         */
        public Builder deferredTools(ToolSearchConfig config, ToolCallback... tools) {
            if (tools != null && tools.length > 0) {
                this.deferredToolRegistry = DeferredToolRegistry.create(
                        config, List.of(tools), this.chatModel);
            }
            return this;
        }

        /**
         * 注册子 Agent。
         * <p>
         * 子 Agent 会被包装为 {@code call_{name}} 工具，主 Agent 的 LLM 根据描述自动决定是否委派。
         * 子 Agent 在独立 context window 中运行，只使用显式指定的工具，不与用户交互。
         *
         * <p>build() 时会调用一次 supplier 提取 name/description 元数据，后续每次实际调用再创建新实例。
         *
         * <p>约束（Phase 1）：
         * <ul>
         *   <li>子 Agent 必须设置 name 和 description</li>
         *   <li>禁止嵌套：子 Agent 不能再包含 SubAgentTool</li>
         *   <li>禁止 AskUser：子 Agent 不能与用户直接交互</li>
         *   <li>禁止 PauseAdvisor：子 Agent 不能暂停等人工</li>
         * </ul>
         *
         * <p>示例：
         * <pre>{@code
         * ReactAgent agent = ReactAgent.builder()
         *     .chatModel(chatModel)
         *     .tools(bashTool, readTool)
         *     .subAgent(() -> ReactAgent.builder()
         *         .name("expert")
         *         .description("领域专家，处理专业问题")
         *         .chatModel(chatModel)
         *         .instructions("你是领域专家...")
         *         .tools(readTool, grepTool)
         *         .build())
         *     .build();
         * }</pre>
         *
         * @param agentProvider 子 Agent 工厂（每次调用创建新实例，保证线程安全）
         */
        public Builder subAgent(Supplier<ReactAgent> agentProvider) {
            this.subAgentProviders.add(agentProvider);
            return this;
        }

        /**
         * 启用 LLM 调用审计（内置 {@link RequestLoggingAdvisor}）。
         * <p>
         * 启用后，每次 LLM 调用前会打印入参 JSON，并将请求/响应记录到 {@code agentx_trace} 表。
         * 需要同时配置 {@link #dataSource(DataSource)} 才会入库；仅有 dataSource 或仅有 enableTrace 均不满足。
         * <p>
         * 默认 true。
         *
         * @param enableTrace true 启用（默认），false 禁用
         */
        public Builder enableTrace(boolean enableTrace) {
            this.enableTrace = enableTrace;
            return this;
        }

        /**
         * 向后兼容：等同于 {@link #enableTrace(boolean)}。
         */
        public Builder requestLogging(boolean requestLogging) {
            this.enableTrace = requestLogging;
            return this;
        }

        /**
         * 配置 Agent 状态存储，启用用户主动中断的断点重连能力。
         * <p>
         * 未配置时默认使用 {@link InMemoryPauseStateStore}（单节点、进程内、TTL 7 天）。
         * 生产环境跨进程持久化请传入 JDBC / Redis 实现。
         *
         * @param stateStore 状态存储实例
         */
        public Builder stateStore(PauseStateStore stateStore) {
            this.stateStore = stateStore;
            return this;
        }

        /**
         * 全局阶段阈值（可选）：工具执行超过 {@code stageTimeoutMs} 毫秒仍未返回时，
         * 主路径以占位结果闭合协议并继续推进，工具移交后台线程继续执行，结果不丢失。
         * 作用于未在工具上单独声明的工具；可省略——省略时仅工具自身声明了策略
         * （{@link com.agentx.ai.core.background.BackgroundPolicy} 注解或
         * {@link com.agentx.ai.core.background.BackgroundAwareTool} 接口）的工具启用后台化。
         * <p>
         * 启用后（全局阈值 &gt; 0 或任一工具声明了策略）框架自动注册 {@code wait_tasks}
         * （模型可主动阻塞等待）与 {@code list_background_tasks}（只读溯源回查）
         * 内置工具，并在每轮对话开始时自动注入
         * 已完成未投递的任务结果（开场检查兜底）。
         * <p>
         * 不调用此方法且无工具声明策略时行为完全不变：工具同步执行直至完成。
         *
         * @param stageTimeoutMs 阶段阈值毫秒数（如 30_000），&gt; 0 启用全局默认值
         * @return Builder
         */
        public Builder backgroundTasks(long stageTimeoutMs) {
            this.backgroundStageTimeoutMs = Math.max(0, stageTimeoutMs);
            return this;
        }

        /**
         * 是否注入 {@code wait_tasks} 内置工具（默认注入）：模型可主动阻塞等待后台任务结果。
         * 关闭后框架只注册 {@code list_background_tasks}（只读溯源回查），任务结果仅通过
         * 开场检查 / 唤醒轮投递——适合模型等待会拖慢响应、结果本就无需即时消费的场景。
         * <p>
         * 关闭时转后台的占位提示词不再建议模型调用 wait_tasks，不会出现引用不存在工具的情况。
         *
         * @param enabled false 关闭 wait_tasks 注入
         * @return Builder
         */
        public Builder backgroundWaitTool(boolean enabled) {
            this.backgroundWaitTool = enabled;
            return this;
        }

        /**
         * 注入外部登记表（可选）：多 Agent 实例共用一个登记表，适用于每请求重建 Agent
         * 的宿主——不注入时登记表随 Agent 实例创建，任务无法跨实例补投递。
         * 与共享 taskManager / stateStore 同一模式。注入后后台化即启用（等价于配置了阈值）。
         *
         * @param registry 登记表（宿主持有并共享）
         * @return Builder
         */
        public Builder backgroundRegistry(BackgroundTaskRegistry registry) {
            this.backgroundRegistry = registry;
            return this;
        }

        /**
         * 配置后台任务存储（可选）：未注入共享登记表时，框架用它创建登记表，
         * 登记结果写入穿透持久化、构造时恢复已完成未投递的任务（服务重启后结果不丢）。
         * 框架内置 {@link com.agentx.ai.core.background.InMemoryBackgroundTaskStore}
         * （进程内）与 {@link com.agentx.ai.core.background.JdbcBackgroundTaskStore}
         * （数据库表）两种实现，不配置即纯内存。
         * <p>注入了 {@link #backgroundRegistry(BackgroundTaskRegistry)} 时本配置不生效
         * （登记表由宿主自建，存储在建表时指定）。
         *
         * @param store 后台任务存储
         * @return Builder
         */
        public Builder backgroundStore(BackgroundTaskStore store) {
            this.backgroundStore = store;
            return this;
        }

        /**
         * 注册后台任务唤醒回调（选配）：任务完成且会话空闲时，框架自动发起唤醒轮
         * （等价于框架替用户发了一条"后台任务完成"的消息），并把事件流交给宿主消费。
         * <p>
         * 分工边界：框架负责"发现任务完成、开轮、产生事件流"；事件流如何送达前端
         * （如转发到宿主的 WebSocket）是宿主的架构决定。宿主不订阅返回的 Flux 时
         * 唤醒轮不执行，结果仍由开场检查兜底投递，行为安全退化。
         * <p>
         * 需后台任务能力处于启用状态（配置了 {@link #backgroundTasks(long)}，
         * 或任一工具声明了后台化策略）才有意义。
         *
         * @param listener 回调：参数为会话 ID 与唤醒轮事件流
         * @return Builder
         */
        public Builder backgroundWakeup(BiConsumer<String, Flux<AgentStreamEvent>> listener) {
            this.backgroundWakeup = listener;
            return this;
        }

        public ReactAgent build() {
            Objects.requireNonNull(chatModel, "chatModel must not be null");

            SessionMessageStore sessionMessageStore = null;
            ConversationStore conversationStore = null;

            // 任务黑板启用判定：显式传入 store，或调用方注册了黑板查询工具（TaskBoardTools.create() 的实例）。
            // 按实例身份判定，调用方自定义的同名工具不会误开黑板。
            // 未启用时不创建任何存储、委派结果也不落行——不配置就不启用。
            boolean taskBoardEnabled = taskBoardStore != null
                    || tools.stream().anyMatch(TaskBoardTools::isTaskBoardTool);

            // 传入 DataSource 时，框架创建会话/调用边界/追踪存储；任务黑板仅在启用时建表
            TraceStore traceStore = null;
            if (dataSource != null) {
                sessionMessageStore = DataSourceStorageFactory.createSessionMessageStore(dataSource);
                conversationStore = DataSourceStorageFactory.createConversationStore(dataSource);
                traceStore = DataSourceStorageFactory.createTraceStore(dataSource);
                if (taskBoardStore == null && taskBoardEnabled) {
                    taskBoardStore = DataSourceStorageFactory.createTaskBoardStore(dataSource);
                }
            }

            // 未配 DataSource 时启用黑板走内存实现（测试与本地开发验证用，重启不保留）
            if (taskBoardStore == null && taskBoardEnabled) {
                taskBoardStore = new InMemoryTaskBoardStore();
                log.info("[TaskBoard] 未配置 DataSource，任务黑板使用内存实现（会话级共享，重启不保留）");
            }

            // 传入 LongTermMemoryConfig 时，启用长期记忆
            LongTermMemoryManager longTermMemoryManager = null;
            if (longTermMemoryConfig != null) {
                longTermMemoryManager = new LongTermMemoryManager(longTermMemoryConfig, chatModel, observationRegistry);
            }

            // taskManager 默认实例化：流式停止 / 用户主动中断都依赖它，
            // 不再要求调用方显式注入（与 stateStore 默认策略一致）
            if (taskManager == null) {
                taskManager = new AgentTaskManager();
            }

            // askUser=true 时自动注册内置 AskUserTool + 默认 ask_user 拦截器。
            // 若调用方已显式配置了会拦截 ask_user 的 PauseAdvisor，则视为覆盖默认行为，
            // 框架不再重复添加，避免同一个 ask_user 被双重拦截。
            if (askUser) {
                tools.addAll(List.of(AskUserTool.create()));

                boolean askUserCovered = advisors.stream()
                        .filter(a -> a instanceof PauseAdvisor)
                        .map(a -> (PauseAdvisor) a)
                        .anyMatch(pa -> pa.shouldIntercept("ask_user"));
                if (!askUserCovered) {
                    advisors.add(PauseAdvisor.builder().askUserTool("ask_user").build());
                }
            }

            // requestLogging=true 时自动注册内置 RequestLoggingAdvisor
            if (enableTrace) {
                advisors.add(new RequestLoggingAdvisor(chatModel));
            }

            // 处理 SubAgent：调一次 supplier 提取 name/description，注册为工具
            // wrap supplier：每次创建子 Agent 后自动配置为 SubAgent 模式
            // - 注入父 SessionMessageStore（复用同一张 agentx_session，按 agent_key 分区）
            // - 注入父 TraceStore（受父 enableTrace 控制，要开一起开）
            final TraceStore subAgentTraceStore = this.enableTrace ? traceStore : null;
            final SessionMessageStore parentSessionMessageStore = sessionMessageStore;
            final TaskBoardStore parentTaskBoardStore = this.taskBoardStore;

            // 任务黑板查询工具（list_tasks/get_task）不自动挂载：作为补充工具由调用方按需
            // 注册（TaskBoardTools.create()），注册即启用黑板（上方据此创建存储并落行）。
            // 未注册且未显式传入 store 时，黑板存储为 null，委派结果不落行。

            Set<String> seenSubAgentNames = new HashSet<>();
            for (Supplier<ReactAgent> provider : subAgentProviders) {
                ReactAgent prototype = provider.get();
                String agentName = prototype.getName();
                String agentDesc = prototype.getDescription();
                if (agentName == null || agentName.isBlank()) {
                    throw new IllegalArgumentException("SubAgent 必须设置 name");
                }
                if (!seenSubAgentNames.add(agentName)) {
                    throw new IllegalArgumentException("SubAgent 名称重复: " + agentName);
                }
                Supplier<ReactAgent> wrappedProvider = () -> {
                    ReactAgent agent = provider.get();
                    agent.configureAsSubAgent(subAgentTraceStore, parentSessionMessageStore,
                            this.tracer, parentTaskBoardStore);
                    return agent;
                };
                tools.add(SubAgentTool.create(agentName, agentDesc, wrappedProvider,
                        parentTaskBoardStore != null));
            }

            // 动态派生的子 Agent 工具（spawn_subagent）注入父 Tracer，复用产出可观测性
            for (ToolCallback tool : tools) {
                if (tool instanceof SubAgentTool.SubAgentToolCallback callback) {
                    callback.configureParentTracer(this.tracer);
                }
            }

            // 延迟工具后台化（可选）：注入共享登记表、全局阈值 >0，或任一工具主动声明了策略
            // （注解/接口）时启用，创建登记表并自动注册 list_background_tasks 内置工具
            // （wait_tasks 按开关注入，默认注册，可用 backgroundWaitTool(false) 关闭）
            boolean backgroundEnabled = backgroundRegistry != null
                    || backgroundStageTimeoutMs > 0
                    || tools.stream().anyMatch(BackgroundPolicies::hasPositivePolicy);
            if (backgroundEnabled) {
                if (this.backgroundRegistry == null) {
                    // 未注入共享登记表时按配置的存储创建（store 为 null 即纯内存）
                    this.backgroundRegistry = new BackgroundTaskRegistry(backgroundStore);
                }
                if (backgroundWaitTool) {
                    tools.add(ToolCallbacks.from(new WaitTasksTool())[0]);
                }
                tools.addAll(List.of(ToolCallbacks.from(new ListBackgroundTasksTool())));
            }

            return new ReactAgent(this, sessionMessageStore, conversationStore,
                    longTermMemoryManager, traceStore,
                    stateStore != null ? stateStore : new InMemoryPauseStateStore());
        }
    }
}
