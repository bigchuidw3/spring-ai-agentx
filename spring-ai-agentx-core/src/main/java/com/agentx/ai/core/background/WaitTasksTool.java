package com.agentx.ai.core.background;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 后台任务阻塞等待工具 — 与自动转后台互补的两个选择面：
 * 转后台是框架替模型做决定（等不起，先干别的），等待工具是模型自己做决定
 * （下一步必须用到结果，愿意阻塞等）。
 *
 * <p>设计护栏（对齐框架对长任务的实测经验）：
 * <ul>
 *   <li>单次等待上限 {@value #MAX_WAIT_MS} 毫秒（120 秒），防止模型无限期阻塞一轮对话</li>
 *   <li>连续空等 {@value #MAX_EMPTY_WAITS} 次后拒绝再等，提示模型去干别的——
 *       否则模型可能反复调本工具烧 token</li>
 *   <li>等待期间完成的任务结果随本次调用返回值进上下文，模型无需二次查询</li>
 * </ul>
 *
 * <p>本工具自管超时，ToolCallExecutor 阶段超时转后台对它豁免（否则等待工具自己会被转后台，套娃）。
 * 登记表经 ToolContext 注入（与 taskBoardStore 同模式），工具实例无会话状态，跨 Agent 共享安全。
 *
 * @author bigchui
 */
public class WaitTasksTool {

    /** 工具名：ToolCallExecutor 据此豁免阶段超时转后台。 */
    public static final String TOOL_NAME = "wait_tasks";

    /** 单次等待上限（毫秒）。 */
    private static final long MAX_WAIT_MS = 120_000;

    /** 连续空等（一次都没等到任务完成）次数上限，超过后拒绝继续等待。 */
    private static final int MAX_EMPTY_WAITS = 2;

    /** 每会话的连续空等计数：等到结果即清零。工具实例与 Agent 同生命周期。 */
    private final Map<String, AtomicInteger> emptyWaitCounts = new ConcurrentHashMap<>();

    // @formatter:off
    @Tool(name = "wait_tasks", description = """
            阻塞等待后台任务完成并直接返回其结果。仅用于等待已转入后台运行的工具任务（工具结果里标注了 task_id）。

            ## 使用场景
            1. 后续步骤依赖某个后台任务的产物（如构建完成后才能部署），愿意阻塞等待
            2. 用户明确要求等到任务结束再继续

            ## 返回格式
            每个目标任务一段状态：
            - 已完成：完整返回结果（含退出码/输出），本轮可直接使用，无需再查询
            - 仍在运行：当前状态与已运行时长，等待超时未完成时出现

            ## 注意
            - 单次最长等待 120 秒，超时未完成的任务可再次调用继续等，但连续两次一无所获后本工具会拒绝等待——此时应先处理其他工作或结束本轮，结果完成后会自动注入对话
            - 不要对已在结果中返回完成的任务重复调用
            - 只想查看任务进度/回查结果、不愿阻塞等待时，用 list_background_tasks
            - 不指定 task_ids 时等待当前会话所有运行中的后台任务

            ## 参数说明
            - task_ids：逗号分隔的任务号（如 "bg-3,bg-5"），来自转后台占位结果中的 task_id
            - timeout_ms：本次最长等待毫秒数，省略时默认 120000（上限同为 120000）
            """)
    public String waitTasks(
            @ToolParam(description = "逗号分隔的后台任务号，如 \"bg-3,bg-5\"；省略时等待当前会话所有运行中的任务", required = false) String taskIds,
            @ToolParam(description = "本次最长等待毫秒数，省略时默认 120000，上限 120000", required = false) Long timeoutMs,
            ToolContext toolContext) { // @formatter:on
        BackgroundTaskRegistry registry = extractRegistry(toolContext);
        if (registry == null) {
            return "[error] 后台任务能力未启用（未配置阶段超时转后台）";
        }
        String conversationId = extractConversationId(toolContext);
        if (conversationId == null) {
            return "[error] 缺少会话上下文，无法定位后台任务";
        }

        List<BackgroundTask> targets = resolveTargets(registry, conversationId, taskIds);
        if (targets.isEmpty()) {
            return "[not_found] 未找到匹配的后台任务"
                    + (taskIds == null || taskIds.isBlank() ? "（当前会话没有登记过后台任务）"
                    : "：" + taskIds.trim() + "。请核对占位结果里的 task_id");
        }

        long waitMs = timeoutMs == null ? MAX_WAIT_MS : Math.min(Math.max(timeoutMs, 1), MAX_WAIT_MS);
        long deadline = System.currentTimeMillis() + waitMs;
        if (finished(targets).isEmpty()) {
            // 全部在跑才等待：被任意任务完成唤醒后复查目标状态，直到全部完成或超时
            while (finished(targets).size() < targets.size() && System.currentTimeMillis() < deadline) {
                registry.awaitAnyCompletion(Math.max(1, deadline - System.currentTimeMillis()));
            }
        }

        List<BackgroundTask> finished = finished(targets);
        boolean emptyWait = finished.isEmpty();
        AtomicInteger counter = emptyWaitCounts.computeIfAbsent(conversationId, k -> new AtomicInteger());
        if (emptyWait) {
            int emptyCount = counter.incrementAndGet();
            if (emptyCount >= MAX_EMPTY_WAITS) {
                return "[wait_rejected] 已连续 " + emptyCount + " 次等待均无任务完成，不再继续等待。"
                        + "请先处理其他工作或结束本轮；任务完成后结果会自动注入后续对话，届时可直接使用。";
            }
        } else {
            counter.set(0);
        }

        String rendered = render(finished, running(targets), registry);
        if (rendered.isEmpty()) {
            // 目标任务均已完成且已被投递（结果已在上下文中）：明确告知，避免返回空串
            return "[info] 目标任务均已完成且结果已投递到对话上下文，可直接使用，无需等待。";
        }
        // 会话已无任何后台任务时清理空等计数，避免计数按会话只增不减
        if (registry.findAll(conversationId).isEmpty()) {
            emptyWaitCounts.remove(conversationId);
        }
        return rendered;
    }

    // ==================== 目标解析与渲染 ====================

    /** 解析目标任务：未指定 task_ids 时取该会话全部任务（含已完成，便于拿到此前结果）。 */
    private List<BackgroundTask> resolveTargets(BackgroundTaskRegistry registry, String conversationId, String taskIds) {
        if (taskIds == null || taskIds.isBlank()) {
            return registry.findAll(conversationId);
        }
        List<BackgroundTask> targets = new ArrayList<>();
        for (String id : Arrays.asList(taskIds.split("[,，\\s]+"))) {
            BackgroundTask task = registry.find(conversationId, id.trim());
            if (task != null) {
                targets.add(task);
            }
        }
        return targets;
    }

    private static List<BackgroundTask> finished(List<BackgroundTask> targets) {
        return targets.stream().filter(BackgroundTask::isFinished).toList();
    }

    private static List<BackgroundTask> running(List<BackgroundTask> targets) {
        return targets.stream().filter(t -> !t.isFinished()).toList();
    }

    /**
     * 渲染等待结果：已完成任务标记已投递（避免开场检查重复投递）后输出全文；
     * 已投递过的任务跳过（结果已在上下文，重复输出是浪费）；仍在运行的任务输出状态行。
     */
    private String render(List<BackgroundTask> finished, List<BackgroundTask> running,
                          BackgroundTaskRegistry registry) {
        StringBuilder sb = new StringBuilder();
        for (BackgroundTask task : finished) {
            if (registry.markDelivered(task)) {
                sb.append(registry.formatResults(List.of(task))).append('\n');
            }
        }
        for (BackgroundTask task : running) {
            sb.append("[运行中] task_id=").append(task.getTaskId())
                    .append(" tool=").append(task.getToolName())
                    .append("，已运行 ").append(task.elapsedSeconds()).append(" 秒，本次等待超时。")
                    .append("如需继续等待可再次调用本工具；结束后结果也会自动注入对话。\n");
        }
        return sb.toString().stripTrailing();
    }

    // ==================== ToolContext 提取（复用框架既有键） ====================

    private static BackgroundTaskRegistry extractRegistry(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object registry = toolContext.getContext().get(BackgroundTaskRegistry.REGISTRY_KEY);
        return registry instanceof BackgroundTaskRegistry taskRegistry ? taskRegistry : null;
    }

    private static String extractConversationId(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object conversationId = toolContext.getContext().get("conversationId");
        return conversationId != null ? conversationId.toString() : null;
    }
}
