package com.agentx.ai.core.background;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 后台任务查询工具 — 只读溯源回查：列出当前会话的后台任务及其状态与结果，不阻塞、
 * 不改变投递状态（与 wait_tasks 的本质区别：wait_tasks 是「等」并取走结果，
 * 本工具是「查」，任务结果仍留给开场检查/唤醒轮按恰好一次语义投递）。
 *
 * <p>典型用法：模型结束后想确认某个 task_id 的任务现在什么状态；或用户追问
 * 「之前那个扫描跑完了吗」时回查结果全文。
 *
 * <p>登记表经 ToolContext 注入（与 wait_tasks 同模式），工具实例无会话状态，跨 Agent 共享安全。
 *
 * @author bigchui
 */
public class ListBackgroundTasksTool {

    /** 工具名：前端/宿主识别用。 */
    public static final String TOOL_NAME = "list_background_tasks";

    // @formatter:off
    @Tool(name = "list_background_tasks", description = """
            查询当前会话的后台任务列表（状态、耗时、结果全文）。只读查询，不阻塞等待。

            ## 使用场景
            1. 用户追问某个后台任务的进展（"刚才那个扫描跑完了吗"）
            2. 需要回查某个已完成任务的完整输出（结果投递消息已被压缩/淘汰时尤其有用）
            3. 结束本轮前确认还有哪些任务在运行

            ## 返回格式
            每个任务一段：task_id、工具名、状态（running/completed/failed）、已运行/耗时，
            已完成的任务附完整结果全文。

            ## 注意
            - 本工具只查询不等待：任务未完成时返回当前状态，需等结果请用 wait_tasks
            - 查询不会改变结果的自动投递：已完成的任务结果仍会在下一轮开场时自动注入
            - 不指定 task_ids 时返回当前会话全部任务（含已完成，可回查历史结果）
            """)
    public String listBackgroundTasks(
            @ToolParam(description = "逗号分隔的后台任务号，如 \"bg-1,bg-3\"；省略时返回当前会话全部任务", required = false) String taskIds,
            ToolContext toolContext) { // @formatter:on
        BackgroundTaskRegistry registry = extractRegistry(toolContext);
        if (registry == null) {
            return "[error] 后台任务能力未启用（未配置阶段超时转后台）";
        }
        String conversationId = extractConversationId(toolContext);
        if (conversationId == null) {
            return "[error] 缺少会话上下文，无法定位后台任务";
        }

        List<BackgroundTask> targets;
        if (taskIds == null || taskIds.isBlank()) {
            targets = registry.findAll(conversationId);
        } else {
            targets = new ArrayList<>();
            for (String id : Arrays.asList(taskIds.split("[,，\\s]+"))) {
                BackgroundTask task = registry.find(conversationId, id.trim());
                if (task != null) {
                    targets.add(task);
                }
            }
        }
        if (targets.isEmpty()) {
            return "[not_found] 未找到匹配的后台任务"
                    + (taskIds == null || taskIds.isBlank() ? "（当前会话没有登记过后台任务）"
                    : "：" + taskIds.trim() + "。请核对 task_id");
        }
        return render(targets);
    }

    // ==================== 渲染 ====================

    private static String render(List<BackgroundTask> targets) {
        StringBuilder sb = new StringBuilder();
        for (BackgroundTask task : targets) {
            sb.append("task_id=").append(task.getTaskId())
                    .append(" tool=").append(task.getToolName())
                    .append(" status=").append(task.getStatus().name().toLowerCase())
                    .append(" elapsed=").append(task.elapsedSeconds()).append("s");
            if (task.isFinished()) {
                sb.append('\n').append(task.getResult() == null ? "（无返回内容）" : task.getResult());
            } else {
                sb.append("（仍在运行）");
            }
            sb.append("\n\n");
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
