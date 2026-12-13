package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.background.BackgroundPolicies;
import com.agentx.ai.core.background.BackgroundTask;
import com.agentx.ai.core.background.BackgroundTaskRegistry;
import com.agentx.ai.core.background.WaitTasksTool;
import com.agentx.ai.core.context.TokenEstimator;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.hook.AfterToolExecutionEvent;
import com.agentx.ai.core.hook.BeforeToolExecutionEvent;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.PauseState;
import com.agentx.ai.core.model.PendingToolCall;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.prompt.PromptConstants;
import com.agentx.ai.core.stage.AgentRuntimeContext;
import com.agentx.ai.core.task.TaskBoardStore;
import com.agentx.ai.core.task.TaskBoardTools;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具调用执行器 — 负责工具执行、结果收集、消息组装。
 *
 * <ul>
 *   <li>单个工具执行（含参数替换和错误处理）</li>
 *   <li>异步批量工具执行（保证顺序）</li>
 *   <li>暂停/恢复时的工具结果解析</li>
 *   <li>工具调用消息组装</li>
 * </ul>
 *
 * @author bigchui
 */
public class ToolCallExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolCallExecutor.class);

    private static final Set<String> APPROVAL_KEYWORDS = Set.of(
            "ok", "yes", "y", "好", "好的", "确认", "同意", "是", "是的", "approve", "confirm");

    /** 工具结果源头卸载时，首尾各保留的预览字符数。 */
    private static final int TOOL_RESULT_PREVIEW_CHARS = 1000;

    /** 不参与工具结果源头卸载的工具：自带分页或返回天然小，卸载反而造成「读 → 卸载 → 取回」循环。 */
    private static final Set<String> EVICTION_EXCLUDED_TOOLS = Set.of(
            "context_reload", "read_file", "write_file", "edit_file",
            "list_files", "glob_files", "grep", "TodoWrite",
            "list_tasks", "get_task");

    private final Map<String, ToolCallback> toolMap;
    private final ObjectMapper objectMapper;
    private final String askUserToolName;
    private final HookManager hookManager;
    private final OffloadStore offloadStore;
    private final int toolResultEvictionTokens;
    private final TaskBoardStore taskBoardStore;
    /** 后台任务登记表（null 表示未启用延迟工具后台化）。 */
    private final BackgroundTaskRegistry backgroundRegistry;
    /** 阶段阈值（毫秒）：工具执行超过该时长未返回即转后台，0 表示不启用。 */
    private final long backgroundStageTimeoutMs;

    public ToolCallExecutor(Map<String, ToolCallback> toolMap, ObjectMapper objectMapper,
                            String askUserToolName, HookManager hookManager,
                            OffloadStore offloadStore, int toolResultEvictionTokens,
                            TaskBoardStore taskBoardStore) {
        this(toolMap, objectMapper, askUserToolName, hookManager, offloadStore,
                toolResultEvictionTokens, taskBoardStore, null, 0);
    }

    public ToolCallExecutor(Map<String, ToolCallback> toolMap, ObjectMapper objectMapper,
                            String askUserToolName, HookManager hookManager,
                            OffloadStore offloadStore, int toolResultEvictionTokens,
                            TaskBoardStore taskBoardStore,
                            BackgroundTaskRegistry backgroundRegistry, long backgroundStageTimeoutMs) {
        this.toolMap = toolMap;
        this.objectMapper = objectMapper;
        this.askUserToolName = askUserToolName;
        this.hookManager = hookManager;
        this.offloadStore = offloadStore;
        this.toolResultEvictionTokens = toolResultEvictionTokens;
        this.taskBoardStore = taskBoardStore;
        this.backgroundRegistry = backgroundRegistry;
        this.backgroundStageTimeoutMs = backgroundStageTimeoutMs;
    }

    /**
     * 执行单个工具调用（非流式路径，sink 和 runtimeCtx 为 null）。
     */
    public ToolExecutionResult executeSingleTool(AssistantMessage.ToolCall toolCall, RunnableParams params) {
        return executeSingleTool(toolCall, params, null, null);
    }

    /**
     * 执行单个工具调用。
     *
     * @param toolCall   工具调用信息
     * @param params     调用参数
     * @param sink       事件 Sink（流式路径不为 null，非流式路径为 null）
     * @param runtimeCtx 当前调用的运行时上下文（null 时不触发 Hook）
     */
    public ToolExecutionResult executeSingleTool(AssistantMessage.ToolCall toolCall, RunnableParams params,
                                                  Sinks.Many<AgentStreamEvent> sink,
                                                  AgentRuntimeContext runtimeCtx) {
        return executeSingleTool(toolCall, params, sink, runtimeCtx, null);
    }

    public ToolExecutionResult executeSingleTool(AssistantMessage.ToolCall toolCall, RunnableParams params,
                                                  Sinks.Many<AgentStreamEvent> sink,
                                                  AgentRuntimeContext runtimeCtx,
                                                  PauseState childSnapshot) {
        String toolName = toolCall.name();
        String argsJson = toolCall.arguments();
        long toolStart = System.currentTimeMillis();

        // 无参数工具：LLM 可能返回 null 或空字符串，默认为空 JSON 对象
        if (argsJson == null || argsJson.isBlank()) {
            argsJson = "{}";
        }

        ToolCallback callback = toolMap.get(toolName);

        if (callback == null) {
            String notFound = "不存在名为 '" + toolName + "' 的工具";
            traceToolSpan(runtimeCtx, toolCall, argsJson, null, false,
                    System.currentTimeMillis() - toolStart, notFound);
            return errorResult(toolName, notFound);
        }

        // 先按工具的 inputSchema 过滤，只注入该工具真实声明的字段（避免 MCP 服务端严格校验报错）
        argsJson = replaceToolParams(callback, argsJson, params);

        log.debug("Executing tool: {} with args: {}", toolName, argsJson);

        Object result;
        String effectiveArgs = argsJson;
        try {
            ToolContext toolContext = buildToolContext(params, sink, runtimeCtx, toolCall.id(), childSnapshot);

            if (runtimeCtx != null && !hookManager.isEmpty()) {
                BeforeToolExecutionEvent event = new BeforeToolExecutionEvent(
                        runtimeCtx, toolName, toolCall.id(), argsJson, toolContext);
                BeforeToolExecutionEvent processed = hookManager.fireEvent(event);
                effectiveArgs = processed.getArguments();
                toolContext = processed.getToolContext();
            }

            // Hook 处理后、工具执行前发射 ToolStart（携带 post-hook 入参，与工具真实执行一致）
            if (sink != null) {
                sink.tryEmitNext(new AgentStreamEvent.ToolStart(toolName, toolCall.id(), effectiveArgs));
            }

            result = executeWithStageTimeout(callback, effectiveArgs, toolContext, toolCall, params, sink, runtimeCtx);
        } catch (Exception e) {
            log.error("Tool '{}' execution failed: {}", toolName, e.getMessage(), e);
            String hint = buildErrorHint(toolName, e);
            traceToolSpan(runtimeCtx, toolCall, effectiveArgs, null, false,
                    System.currentTimeMillis() - toolStart, hint);
            return errorResult(toolName, hint);
        }

        String rawResult = result != null ? result.toString() : "{}";
        // 空/空白结果在协议层是非法的 tool content，兜底为明确占位，避免下一轮 LLM 调用 400
        if (rawResult.isBlank()) {
            rawResult = "（工具无返回内容）";
        }
        traceToolSpan(runtimeCtx, toolCall, effectiveArgs, rawResult, true,
                System.currentTimeMillis() - toolStart, null);
        // 超长工具结果源头卸载：offload 全文，上下文只留首尾预览 + context_reload 提示（trace 已记录完整结果）
        String contextResult = evictIfNeeded(toolName, toolCall.id(), rawResult, params, runtimeCtx);
        return new ToolExecutionResult(contextResult);
    }

    /**
     * 执行单次工具调用，启用后台任务时按阶段阈值控制主路径等待时长。
     *
     * <p>未启用（登记表为 null）、调用无会话归属（结果无处投递）或工具自管超时
     * （wait_tasks，转后台会造成套娃）时，保持原有同步执行，行为完全不变。
     * 工具的生效阈值 = 工具自身声明（{@link com.agentx.ai.core.background.BackgroundPolicy} 注解
     * 或 {@link com.agentx.ai.core.background.BackgroundAwareTool} 接口）优先，未声明时跟随全局；
     * 生效值 &lt;= 0（声明永不转后台，或全局未配置且工具未声明）时保持前台同步执行。
     *
     * <p>超过阈值仍未返回时不取消执行：把 Future 移交登记表的完成回调，本轮以占位结果闭合协议，
     * 真实结果后续经开场检查 / wait_tasks / 唤醒轮投递。等待期间被中断或执行异常，
     * 与同步路径语义一致——由外层统一转为错误占位。
     */
    private Object executeWithStageTimeout(ToolCallback callback, String effectiveArgs, ToolContext toolContext,
                                           AssistantMessage.ToolCall toolCall, RunnableParams params,
                                           Sinks.Many<AgentStreamEvent> sink, AgentRuntimeContext runtimeCtx) throws Exception {
        String conversationId = params != null ? params.getConversationId() : null;
        if (backgroundRegistry == null
                || conversationId == null || WaitTasksTool.TOOL_NAME.equals(toolCall.name())) {
            return callback.call(effectiveArgs, toolContext);
        }
        long stageTimeoutMs = BackgroundPolicies.resolveStageTimeout(callback, backgroundStageTimeoutMs);
        if (stageTimeoutMs <= 0) {
            // 工具声明永不转后台（-1），或全局未配置且工具未声明（0）：保持前台同步执行
            return callback.call(effectiveArgs, toolContext);
        }

        CompletableFuture<Object> future = new CompletableFuture<>();
        // 与 executeToolCallsAsync 一致：后台执行统一走 boundedElastic。
        // 捕获 Throwable 而非 Exception：Error 漏出去会让 future 永不完成，
        // 任务永久停在 RUNNING（既驱逐不掉也不投递）。
        Schedulers.boundedElastic().schedule(() -> {
            try {
                future.complete(callback.call(effectiveArgs, toolContext));
            } catch (Throwable ex) {
                future.completeExceptionally(ex);
            }
        });
        // 归属信息在转后台那一刻随登记写入任务记录（userId 来自调用参数，sessionId 来自运行时上下文）
        String userId = params != null ? params.getUserId() : null;
        long sessionId = runtimeCtx != null ? runtimeCtx.getSessionId() : 0;
        try {
            return future.get(stageTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return backgroundize(future, toolCall, effectiveArgs, conversationId, userId, sessionId,
                    sink, runtimeCtx, stageTimeoutMs);
        } catch (InterruptedException e) {
            // 主路径等待被打断：工具照常在后台跑完，结果照常落登记表，转后台投递而非丢弃
            Thread.currentThread().interrupt();
            return backgroundize(future, toolCall, effectiveArgs, conversationId, userId, sessionId,
                    sink, runtimeCtx, stageTimeoutMs);
        } catch (ExecutionException e) {
            // 还原为工具自身的异常，走外层统一的错误占位逻辑
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    /**
     * 超时转后台：登记任务、挂完成回调（结果落登记表，等待投递通道消费）、发射 ToolBackgrounded 事件，
     * 返回占位结果闭合本条 tool_call 的协议。
     * <p>完成回调同时补记一条 TOOL trace span：主路径 span 记录的是占位结果，
     * 真实输出以此补进审计链路（与主 span 同 toolCallId，凭完整结果区分）。
     */
    private Object backgroundize(CompletableFuture<Object> future, AssistantMessage.ToolCall toolCall,
                                 String effectiveArgs, String conversationId, String userId, long sessionId,
                                 Sinks.Many<AgentStreamEvent> sink,
                                 AgentRuntimeContext runtimeCtx, long stageTimeoutMs) {
        BackgroundTask task = backgroundRegistry.register(conversationId, userId, sessionId,
                toolCall.name(), toolCall.id());
        log.info("[BackgroundTask] 工具执行超过阶段阈值，转入后台: tool={}, taskId={}, threshold={}ms, conversationId={}",
                toolCall.name(), task.getTaskId(), stageTimeoutMs, conversationId);

        int round = runtimeCtx != null ? runtimeCtx.getTotalRounds() : 0;
        future.whenComplete((r, ex) -> {
            if (ex != null) {
                backgroundRegistry.complete(task, "工具执行异常：" + errorText(ex), false);
                traceBackgroundSpan(runtimeCtx, round, toolCall, effectiveArgs,
                        "工具执行异常：" + errorText(ex), false, task);
                return;
            }
            String raw = r != null ? r.toString() : "{}";
            if (raw.isBlank()) {
                raw = "（工具无返回内容）";
            }
            backgroundRegistry.complete(task, raw, true);
            traceBackgroundSpan(runtimeCtx, round, toolCall, effectiveArgs, raw, true, task);
        });

        if (sink != null) {
            sink.tryEmitNext(new AgentStreamEvent.ToolBackgrounded(toolCall.name(), toolCall.id(), task.getTaskId()));
        }
        // 占位提示词按本 Agent 实际工具集生成：wait_tasks 未注入时不再建议模型调用，
        // 避免模型引用不存在的工具
        return backgroundRegistry.buildPlaceholder(task, stageTimeoutMs,
                toolMap.containsKey(WaitTasksTool.TOOL_NAME));
    }

    /**
     * 补记后台任务的 TOOL trace span（真实结果，duration 为登记到完成的实际耗时，
     * 须在 {@code complete()} 写入 completedAt 之后计算）。trace 未启用时静默跳过。
     */
    private void traceBackgroundSpan(AgentRuntimeContext runtimeCtx, int round, AssistantMessage.ToolCall toolCall,
                                     String arguments, String result, boolean success, BackgroundTask task) {
        if (runtimeCtx == null || runtimeCtx.getTraceManager() == null) {
            return;
        }
        long durationMs = Math.max(0, task.getCompletedAt() - task.getCreatedAt());
        // 失败信息已并入 result 文案，此处不再单传 errorMessage
        runtimeCtx.getTraceManager().traceTool(round, toolCall.name(), toolCall.id(), arguments, result,
                success, durationMs, null);
    }

    /** 异常文案：message 为空时退化为异常类名，避免落库出现「工具执行异常：null」。 */
    private static String errorText(Throwable ex) {
        return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    }

    /**
     * 工具结果源头卸载：单条结果超过阈值时 offload 全文，上下文只留首尾预览 + context_reload 提示。
     * 与 ContextCompactor 正交——压缩管「深」（消息累积），这里管「宽」（单条超大）。
     * 仅在 trace 记录完整输出之后调用，审计链路保留完整结果。
     */
    private String evictIfNeeded(String toolName, String toolCallId, String rawResult,
                                 RunnableParams params, AgentRuntimeContext runtimeCtx) {
        if (toolResultEvictionTokens <= 0 || EVICTION_EXCLUDED_TOOLS.contains(toolName)
                || rawResult == null || TokenEstimator.estimateTokens(rawResult) <= toolResultEvictionTokens) {
            return rawResult;
        }
        int total = rawResult.length();
        int preview = Math.min(TOOL_RESULT_PREVIEW_CHARS, total / 2);

        String uuid = null;
        if (offloadStore != null) {
            String conversationId = params != null ? params.getConversationId() : null;
            String userId = params != null ? params.getUserId() : null;
            long sessionId = runtimeCtx != null ? runtimeCtx.getSessionId() : 0L;
            if (conversationId != null) {
                Message original = ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(toolCallId, toolName, rawResult)))
                        .build();
                uuid = offloadStore.offload(conversationId, sessionId, userId, original);
            }
        }

        String head = rawResult.substring(0, preview);
        String tail = rawResult.substring(total - preview);
        String placeholder;
        if (uuid != null) {
            placeholder = "[工具结果过大，已卸载] tool=" + toolName + "，原文 " + total + " 字符，已 offload（uuid="
                    + uuid + "）。如需完整内容，调用 context_reload(uuid=\"" + uuid + "\") 分页取回。\n\n"
                    + "== 开头 " + preview + " 字符 ==\n" + head
                    + "\n\n... 中间 " + (total - 2 * preview) + " 字符省略 ...\n\n"
                    + "== 结尾 " + preview + " 字符 ==\n" + tail;
        } else {
            placeholder = "[工具结果过大，已截断] tool=" + toolName + "，原文 " + total + " 字符（offload 不可用，全文未保留）。\n\n"
                    + "== 开头 " + preview + " 字符 ==\n" + head
                    + "\n\n... 中间 " + (total - 2 * preview) + " 字符省略 ...\n\n"
                    + "== 结尾 " + preview + " 字符 ==\n" + tail;
        }

        log.info("[ToolResultEviction] 工具结果过大已卸载: tool={}, chars={} -> {} (head+tail 各 {}), offloadUuid={}",
                toolName, total, placeholder.length(), preview, uuid);
        return placeholder;
    }

    /**
     * 写入工具执行 Span（TOOL trace）。在 {@link #executeSingleTool} 唯一汇聚点调用，
     * 同步/异步路径、工具不存在、执行异常均覆盖；round 取当前运行时轮次（即发起调用的 LLM 轮次）。
     * trace 未启用（TraceManager 为 null）或非流式路径（runtimeCtx 为 null）时静默跳过。
     */
    private void traceToolSpan(AgentRuntimeContext runtimeCtx, AssistantMessage.ToolCall toolCall,
                               String arguments, String result, boolean success,
                               long durationMs, String errorMessage) {
        if (runtimeCtx == null || runtimeCtx.getTraceManager() == null) {
            return;
        }
        runtimeCtx.getTraceManager().traceTool(
                runtimeCtx.getTotalRounds(), toolCall.name(), toolCall.id(),
                arguments, result, success, durationMs, errorMessage);
    }

    /**
     * 执行非拦截的工具调用（拦截的由 resume 处理）。
     */
    public void executeNonPendingTools(List<AssistantMessage.ToolCall> allToolCalls,
                                       List<PendingToolCall> pending,
                                       List<Message> messages,
                                       RunnableParams params,
                                       AgentRuntimeContext runtimeCtx) {
        Set<String> pendingIds = new HashSet<>();
        for (PendingToolCall ptc : pending) {
            pendingIds.add(ptc.id());
        }

        for (AssistantMessage.ToolCall tc : allToolCalls) {
            if (!pendingIds.contains(tc.id())) {
                ToolExecutionResult result = executeSingleTool(tc, params, null, runtimeCtx);
                List<Message> collected = collectToolCallMessages(tc, result);
                messages.addAll(collected);
                if (runtimeCtx != null) {
                    runtimeCtx.appendOriginalMessages(collected);
                }
            }
        }
    }

    /**
     * 异步执行工具调用（保证顺序）。
     * 多个工具并发执行，但结果按原始 toolCalls 顺序添加到 messages。
     */
    public void executeToolCallsAsync(Sinks.Many<AgentStreamEvent> sink,
                                      List<AssistantMessage.ToolCall> toolCalls,
                                      List<Message> messages,
                                      RunnableParams params,
                                      AgentRuntimeContext runtimeCtx,
                                      Runnable onComplete) {
        executeToolCallsAsync(sink, toolCalls, null, messages, params, runtimeCtx, onComplete);
    }

    /**
     * 异步执行工具调用（保证顺序），支持按 toolCallId 携带子 Agent 快照（恢复续跑时使用）。
     */
    public void executeToolCallsAsync(Sinks.Many<AgentStreamEvent> sink,
                                      List<AssistantMessage.ToolCall> toolCalls,
                                      Map<String, PauseState> childSnapshots,
                                      List<Message> messages,
                                      RunnableParams params,
                                      AgentRuntimeContext runtimeCtx,
                                      Runnable onComplete) {
        int total = toolCalls.size();
        AtomicInteger completedCount = new AtomicInteger(0);
        List<List<Message>> results = new ArrayList<>(total);
        for (int i = 0; i < total; i++) results.add(null);
        List<ToolExecDetail> execDetails = new ArrayList<>(total);
        for (int i = 0; i < total; i++) execDetails.add(null);

        for (int i = 0; i < toolCalls.size(); i++) {
            final int index = i;
            AssistantMessage.ToolCall tc = toolCalls.get(i);

            Schedulers.boundedElastic().schedule(() -> {
                long toolStart = System.currentTimeMillis();
                try {
                    PauseState child = childSnapshots != null ? childSnapshots.get(tc.id()) : null;
                    ToolExecutionResult toolResult = executeSingleTool(tc, params, sink, runtimeCtx, child);
                    results.set(index, collectToolCallMessages(tc, toolResult));
                    execDetails.set(index, new ToolExecDetail(tc, toolResult.rawResult(), null,
                            System.currentTimeMillis() - toolStart));
                } catch (Exception ex) {
                    log.error("Unexpected error in tool execution: {} - {}", tc.name(), ex.getMessage());
                    results.set(index, collectToolCallErrorMessages(tc, ex));
                    execDetails.set(index, new ToolExecDetail(tc, null, ex,
                            System.currentTimeMillis() - toolStart));
                } finally {
                    int completed = completedCount.incrementAndGet();
                    if (completed >= total) {
                        // 与中断回调互斥，避免中断补占位与工具结果双写消息链
                        synchronized (messages) {
                            appendResultsInOrder(results, messages);
                            if (runtimeCtx != null) {
                                for (List<Message> result : results) {
                                    runtimeCtx.appendOriginalMessages(result);
                                }
                            }
                        }

                        for (ToolExecDetail detail : execDetails) {
                            if (detail.error == null) {
                                sink.tryEmitNext(new AgentStreamEvent.ToolEnd(
                                        detail.toolCall.name(), detail.toolCall.id(), detail.rawResult));

                                if (runtimeCtx != null && !hookManager.isEmpty()) {
                                    hookManager.fireEvent(new AfterToolExecutionEvent(
                                            runtimeCtx,
                                            detail.toolCall.name(),
                                            detail.toolCall.id(),
                                            detail.toolCall.arguments(),
                                            detail.rawResult,
                                            true,
                                            detail.durationMs));
                                }
                            }
                        }

                        onComplete.run();
                    }
                }
            });
        }
    }

    /**
     * 解析 USER_INTERRUPT 中断恢复时的工具结果。
     *
     * <p>与 {@link #resolveResumeToolResult}（HITL 路径）不同：
     * <ul>
     *   <li>已知工具：直接重新执行，拿真实 ToolResponse</li>
     *   <li>外部工具（MCP 等）：注入占位 ToolResponse，引导 LLM 重新调用</li>
     * </ul>
     */
    public String resolveInterruptToolResult(PendingToolCall ptc,
                                             AssistantMessage.ToolCall toolCall,
                                             RunnableParams params) {
        if (toolMap.containsKey(ptc.name())) {
            ToolExecutionResult result = executeSingleTool(toolCall, params);
            return result.rawResult();
        }
        return "[工具执行被用户中断，请重新调用 " + ptc.name() + " 工具]";
    }

    /**
     * 解析恢复执行时工具调用的结果。
     */
    public String resolveResumeToolResult(PendingToolCall ptc,
                                          AssistantMessage.ToolCall toolCall,
                                          Map<String, String> toolResults,
                                          RunnableParams params) {
        // 用户输入工具：用户回答即工具结果，不需要执行
        if (askUserToolName != null && askUserToolName.equals(ptc.name())) {
            return toolResults.getOrDefault(ptc.id(), "");
        }
        String userResponse = toolResults.getOrDefault(ptc.id(), "");
        // 用户拒绝：不执行工具
        if (!isApproved(userResponse)) {
            return ptc.name() + " 工具被用户拒绝执行：" + userResponse;
        }
        // 用户确认：实际执行
        if (toolMap.containsKey(ptc.name())) {
            ToolExecutionResult result = executeSingleTool(toolCall, params);
            return result.rawResult();
        }
        return userResponse;
    }

    // ==================== 消息组装 ====================

    public void addToolCallMessages(AssistantMessage.ToolCall toolCall,
                                    ToolExecutionResult result,
                                    List<Message> messages) {
        addNormalToolMessage(toolCall, result.rawResult(), messages);
    }

    public void addNormalToolMessage(AssistantMessage.ToolCall toolCall,
                                     String rawResult, List<Message> messages) {
        ToolResponseMessage.ToolResponse tr = new ToolResponseMessage.ToolResponse(
                toolCall.id(), toolCall.name(), rawResult);
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(tr))
                .build());
    }

    /**
     * 闭合链尾未响应的 toolCall：中断/HITL 暂停落库前调用，
     * 为最后一个 assistant(tool_calls) 中缺失响应的调用补占位 ToolResponse，
     * 保证落库消息链满足每个 tool_call 必跟 tool 响应的协议。
     * 快照已在此之前落库，占位不会进入暂停快照（恢复时按快照自行补工具结果）。
     */
    public void closeDanglingToolCalls(List<Message> messages, AgentRuntimeContext runtimeCtx) {
        // 从链尾跳过连续的 ToolResponse，定位待闭合的 assistant(tool_calls)
        int idx = messages.size() - 1;
        while (idx >= 0 && messages.get(idx) instanceof ToolResponseMessage) {
            idx--;
        }
        if (idx < 0 || !(messages.get(idx) instanceof AssistantMessage am)
                || am.getToolCalls() == null || am.getToolCalls().isEmpty()) {
            return;
        }
        // 已响应的 tool_call_id（含中断瞬间恰好执行完成的工具，此时不补占位）
        Set<String> responded = new HashSet<>();
        for (int i = idx + 1; i < messages.size(); i++) {
            for (ToolResponseMessage.ToolResponse tr : ((ToolResponseMessage) messages.get(i)).getResponses()) {
                responded.add(tr.id());
            }
        }
        for (AssistantMessage.ToolCall tc : am.getToolCalls()) {
            if (responded.contains(tc.id())) {
                continue;
            }
            Message placeholder = ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse(
                            tc.id(), tc.name(),
                            PromptConstants.buildInterruptPlaceholderMessage(tc.name(), tc.arguments()))))
                    .build();
            messages.add(placeholder);
            if (runtimeCtx != null) {
                runtimeCtx.appendOriginalMessage(placeholder);
            }
        }
    }

    public List<Message> collectToolCallMessages(AssistantMessage.ToolCall toolCall,
                                                 ToolExecutionResult result) {
        List<Message> collected = new ArrayList<>();
        addToolCallMessages(toolCall, result, collected);
        return collected;
    }

    public List<Message> collectToolCallErrorMessages(AssistantMessage.ToolCall toolCall,
                                                      Exception ex) {
        log.error("Unexpected error in tool execution: {} - {}", toolCall.name(), ex.getMessage());
        ToolExecutionResult errorResult = errorResult(toolCall.name(), "内部错误：" + ex.getMessage());
        List<Message> collected = new ArrayList<>();
        addNormalToolMessage(toolCall, errorResult.rawResult(), collected);
        return collected;
    }

    private void appendResultsInOrder(List<List<Message>> results, List<Message> messages) {
        for (List<Message> result : results) {
            messages.addAll(result);
        }
    }

    // ==================== 参数替换 ====================

    /**
     * 把 RunnableParams.toolParams 合并进 LLM 生成的工具调用 args，**仅注入工具 inputSchema 真实声明的字段**。
     * <p>
     * 三种情况都覆盖：
     * <ul>
     *   <li>LLM 漏掉 {@code userId} → 增量补上（避免 LLM 偶发漏字段导致工具收到 null）</li>
     *   <li>LLM 乱填 {@code "userId":"xxx"} → 覆盖为真值（框架参数不该信 LLM）</li>
     *   <li>LLM 传了旧版占位值 {@code "userId":"default"} → 同样覆盖为真值</li>
     * </ul>
     * 用 JSON merge 而非正则替换：能正确处理非 String 类型（Number/Boolean），
     * 且不依赖 LLM 是否在 args 里写了字段名。
     * <p>
     * <b>白名单过滤</b>：本地 {@code @Tool} 注解工具（MethodToolCallback）会忽略未知字段，
     * 但 MCP 工具走远程 JSON-RPC，服务端常严格校验（如 Tavily 用 Pydantic，多字段即报
     * {@code unexpected_keyword_argument}）。因此从 callback 的 inputSchema 读出合法参数名清单，
     * 只注入该工具声明的字段，未声明的跳过。
     */
    private String replaceToolParams(ToolCallback callback, String argsJson, RunnableParams params) {
        if (params == null || params.getToolParams() == null || params.getToolParams().isEmpty()) {
            return argsJson;
        }
        if (argsJson == null || argsJson.isBlank()) {
            return argsJson;
        }

        Set<String> accepted = getAcceptedParamNames(callback);
        if (accepted.isEmpty()) {
            // 拿不到 schema（异常或无 properties）→ 保守起见不注入，避免污染 MCP 严格校验工具
            log.debug("工具 {} 的 inputSchema 无 properties，跳过 toolParams 注入", callback.getToolDefinition().name());
            return argsJson;
        }

        try {
            Map<String, Object> args = objectMapper.readValue(argsJson,
                    new TypeReference<Map<String, Object>>() {});
            for (Map.Entry<String, Object> entry : params.getToolParams().entrySet()) {
                if (accepted.contains(entry.getKey())) {
                    args.put(entry.getKey(), entry.getValue());
                } else {
                    log.debug("工具 {} 不接受参数 {}，跳过注入", callback.getToolDefinition().name(), entry.getKey());
                }
            }
            return objectMapper.writeValueAsString(args);
        } catch (Exception e) {
            log.error("替换工具参数失败（argsJson 不是合法 JSON，原样返回）: {}", argsJson, e);
            return argsJson;
        }
    }

    /**
     * 从 ToolCallback 的 inputSchema 读出合法参数名集合。
     * schema 形如 {"type":"object","properties":{"sql":{...},"userId":{...}}}。
     */
    private Set<String> getAcceptedParamNames(ToolCallback callback) {
        try {
            String schemaJson = callback.getToolDefinition().inputSchema();
            if (schemaJson == null || schemaJson.isBlank()) {
                return Set.of();
            }
            Map<String, Object> schema = objectMapper.readValue(schemaJson,
                    new TypeReference<Map<String, Object>>() {});
            Object properties = schema.get("properties");
            if (!(properties instanceof Map<?, ?> map)) {
                return Set.of();
            }
            Set<String> names = new HashSet<>(map.size());
            for (Object k : map.keySet()) {
                if (k != null) {
                    names.add(k.toString());
                }
            }
            return names;
        } catch (Exception e) {
            log.warn("解析工具 {} inputSchema 失败，跳过 toolParams 注入: {}",
                    callback.getToolDefinition().name(), e.getMessage());
            return Set.of();
        }
    }

    // ==================== 辅助方法 ====================

    private ToolContext buildToolContext(RunnableParams params, Sinks.Many<AgentStreamEvent> sink,
                                          AgentRuntimeContext runtimeCtx, String toolCallId,
                                          PauseState childSnapshot) {
        Map<String, Object> context = new HashMap<>();
        if (params != null) {
            if (params.getUserId() != null) {
                context.put("userId", params.getUserId());
            }
            if (params.getConversationId() != null) {
                context.put("conversationId", params.getConversationId());
            }
            context.put("runnableParams", params);
        }
        if (sink != null) {
            context.put("eventSink", sink);
        }
        if (runtimeCtx != null) {
            if (runtimeCtx.getSessionId() > 0) {
                context.put("parentSessionId", String.valueOf(runtimeCtx.getSessionId()));
            }
            if (runtimeCtx.getExecutionBackend() != null) {
                context.put(com.agentx.ai.core.sandbox.SandboxToolContexts.EXECUTION_BACKEND_KEY,
                        runtimeCtx.getExecutionBackend());
            } else if (runtimeCtx.isSandboxFailed()) {
                // 严格模式下沙箱获取失败：注入占位后端，拒绝降级到宿主机执行
                context.put(com.agentx.ai.core.sandbox.SandboxToolContexts.EXECUTION_BACKEND_KEY,
                        com.agentx.ai.core.sandbox.UnavailableExecutionBackend.INSTANCE);
            }
        }
        if (toolCallId != null) {
            context.put("parentToolCallId", toolCallId);
        }
        if (childSnapshot != null) {
            context.put("subAgentChildSnapshot", childSnapshot);
        }
        if (taskBoardStore != null) {
            context.put(TaskBoardTools.STORE_KEY, taskBoardStore);
        }
        if (backgroundRegistry != null) {
            context.put(BackgroundTaskRegistry.REGISTRY_KEY, backgroundRegistry);
        }
        return new ToolContext(context);
    }

    private String buildErrorHint(String toolName, Exception e) {
        if (e.getCause() instanceof JsonProcessingException
                || e instanceof JsonProcessingException) {
            return toolName + " 工具调用失败：参数 JSON 解析错误，可能是参数过长被截断。"
                    + "请尝试缩短参数或拆分为多步操作。";
        }
        return toolName + " 工具调用失败：" + e.getMessage();
    }

    private ToolExecutionResult errorResult(String toolName, String errorMessage) {
        try {
            Map<String, String> errorMap = new HashMap<>();
            errorMap.put("error", errorMessage);
            errorMap.put("tool", toolName);
            return new ToolExecutionResult(objectMapper.writeValueAsString(errorMap));
        } catch (JsonProcessingException ex) {
            return new ToolExecutionResult("{\"error\":\"" + errorMessage + "\"}");
        }
    }

    private boolean isApproved(String userResponse) {
        if (userResponse == null || userResponse.isBlank()) {
            return false;
        }
        return APPROVAL_KEYWORDS.contains(userResponse.trim().toLowerCase());
    }

    /**
     * 校验并修复工具调用参数。
     * 如果某个 tool call 的 arguments 不是合法 JSON，替换为 {@code {}}，避免后续 API 调用 400。
     * 全部合法时原样返回传入列表。
     */
    public List<AssistantMessage.ToolCall> sanitizeToolCalls(List<AssistantMessage.ToolCall> toolCalls) {
        boolean needsFix = false;
        for (AssistantMessage.ToolCall tc : toolCalls) {
            String args = tc.arguments();
            if (args != null && !args.isBlank() && !isValidJson(args)) {
                needsFix = true;
                break;
            }
        }
        if (!needsFix) {
            return toolCalls;
        }

        List<AssistantMessage.ToolCall> fixed = new ArrayList<>(toolCalls.size());
        for (AssistantMessage.ToolCall tc : toolCalls) {
            String args = tc.arguments();
            if (args == null || args.isBlank() || isValidJson(args)) {
                fixed.add(tc);
            } else {
                log.warn("工具 '{}' 的 arguments 不是合法 JSON，已替换为空对象: {}", tc.name(), args);
                fixed.add(new AssistantMessage.ToolCall(tc.id(), tc.type(), tc.name(), "{}"));
            }
        }
        return fixed;
    }

    private boolean isValidJson(String json) {
        try {
            JSON.parse(json);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== 内部记录 ====================

    record ToolExecutionResult(String rawResult) {
    }

    record ToolExecDetail(AssistantMessage.ToolCall toolCall, String rawResult, Exception error, long durationMs) {
    }
}
