package com.agentx.ai.core.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
/**
 * 任务黑板只读查询工具 — 子 Agent 与 master 统一通过 ToolContext 获取黑板能力。
 *
 * <p>黑板记录会话内每个子 Agent 的委派任务与执行结果（框架自动落行，append-only）。
 * master 与子 Agent 之间的结果传递由委派工具返回值完成；黑板补的是子 Agent 之间
 * 互相看不到对方执行结果的通道。本工具按需读取，无状态，无需构造参数。
 *
 * <p>写入路径不经过本工具：委派结果由 SubAgentTool 框架自动捕获，全员只读，写入方职责单一。
 *
 * <p>结果读取采用滑动窗口：get_task 单次只返回一窗，避免超大结果一次性进入上下文
 * （框架的工具结果源头卸载对此类分页工具不生效，见 ToolCallExecutor.EVICTION_EXCLUDED_TOOLS）。
 *
 * @author bigchui
 */
public class TaskBoardTools {

    private static final Logger log = LoggerFactory.getLogger(TaskBoardTools.class);

    /** ToolContext 中携带 TaskBoardStore 的键名（与 conversationId 等框架既有键同级）。 */
    public static final String STORE_KEY = "taskBoardStore";

    /**
     * 只读查询工具实例。工具本身无状态，跨 Agent 共享安全；{@link #create()} 恒定返回这批实例，
     * 使启用判定可以按实例身份比对，不依赖工具名。
     */
    private static final ToolCallback[] READ_ONLY_TOOLS = ToolCallbacks.from(new TaskBoardTools());

    /** get_task 结果滑动窗口大小（字符）：单窗恒小于工具结果卸载阈值，从源头避免超大结果撑爆上下文。 */
    private static final int RESULT_WINDOW_CHARS = 4000;

    /** list_tasks 概要里 content 的预览长度（字符），完整结果正文用 get_task 读取。 */
    private static final int LIST_CONTENT_PREVIEW_CHARS = 100;

    /** get_task 返回里 content 的预览长度：任务描述只用于辨认这条记录，正文读 result，避免 task 原文过长把窗口撑破。 */
    private static final int DETAIL_CONTENT_PREVIEW_CHARS = 500;

    /** 列表输出为 JSON，供 LLM 直接按字段取值，避免多行文本里串行。 */
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 列表里的时间格式：可直接排序，也便于 LLM 判断哪条最新。 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 黑板使用提示（可选）：工具 schema 已自带完整用法说明，框架不自动追加；调用方需要更强引导时可自行拼接到 instructions。 */
    public static final String PROMPT_HINT = """

            ## 任务黑板
            本会话启用了共享任务黑板：每个子 Agent 的委派任务与执行结果全文均自动记录在内。
            - 需要其他子 Agent 的产出（上游结论、兄弟任务的结果）时，先 list_tasks 找到对应记录，再用 get_task(taskKey) 读取结果，以原文为准。
            - 结果较长时 get_task 按窗口返回，按返回头的续读提示带 offset 继续读取。""";

    /** list_tasks 的 status 过滤参数合法值：从 {@link TaskBoardRecord.Status} 枚举派生，枚举是唯一事实源。 */
    private static final Set<String> VALID_STATUSES = Arrays.stream(TaskBoardRecord.Status.values())
            .map(Enum::name)
            .collect(Collectors.toUnmodifiableSet());

    // @formatter:off
    @Tool(name = "list_tasks", description = """
            查询当前会话的共享任务黑板，返回所有执行记录的概要列表。

            ## 黑板里有什么
            - 会话内每个子 Agent 被委派的任务及其执行状态（框架自动记录）
            - 其他子 Agent 已完成任务的执行结果状态

            ## 使用场景
            1. 接到委派后、开始干活前：先看一遍黑板，了解哪些任务已有产出，避免重复劳动或与兄弟任务冲突
            2. 需要其他任务的产出时：先 list_tasks 找到对应记录的 task_key，再用 get_task 读取结果

            ## 返回格式
            一段 JSON：{"total": 记录总数, "records": [...]}
            每条记录：{"taskKey": 任务ID, "status": completed/failed, "owner": 子Agent名, "createdAt": 完成时间, "content": 任务描述摘要}
            - records 按时间先后排列（taskKey 升序，与 createdAt 一致），最后一条是最新完成的记录
            - 需要「上一步/最新一条」的结果时，取最后一条；需要更早的记录按位置往前找
            - content 只是任务描述摘要，不含执行结果正文
            - 返回全部记录，不做截断

            ## 注意
            - 列表只含概要，执行结果正文用 get_task 读取（结果较长时 get_task 分窗返回）
            - 本工具只读，黑板由框架自动写入

            ## 参数说明
            - status：可选，按状态过滤（completed / failed）
            """)
    public String listTasks(
            @ToolParam(description = "按状态过滤，可选：completed（已完成）、failed（失败）", required = false) String status,
            ToolContext toolContext) { // @formatter:on
        TaskBoardStore store = extractStore(toolContext);
        String conversationId = extractConversationId(toolContext);
        if (store == null) {
            return "[error] 任务黑板不可用（未启用 taskBoardStore）";
        }
        try {
            if (status != null && !status.isBlank() && !VALID_STATUSES.contains(status.trim())) {
                return "[invalid_status] 未知状态 \"" + status + "\"，可用值：completed / failed";
            }
            List<TaskBoardRecord> records = store.findByConversation(conversationId);
            return renderList(records, status);
        } catch (Exception e) {
            log.warn("[TaskBoard] list_tasks 执行失败: conversationId={}", conversationId, e);
            return "[error] 查询任务黑板失败：" + e.getMessage();
        }
    }

    // @formatter:off
    @Tool(name = "get_task", description = """
            按 task_key 查询单条执行记录的完整内容，含执行结果（result）。

            ## 使用场景
            1. list_tasks 里发现某个任务的产出与你的工作相关，需要它的结果作为依据
            2. 需要确认某个子 Agent 的最终结论、产出内容

            ## 结果分窗
            - 结果较长时按窗口返回（每次约 4000 字符），返回头部带总长度、当前区间和续读提示
            - 未读到「已到末尾」时，按续读提示调用 get_task(taskKey, offset=下一窗起点) 继续读取

            ## 参数说明
            - taskKey：任务 ID，纯整数（如 1、2），来自 list_tasks 返回，禁止携带 # 等前缀
            - offset：可选，结果正文的字符偏移。首次调用不传；续读时传上一窗返回头里的偏移值
            """)
    public String getTask(
            @ToolParam(description = "任务 ID，纯整数（如 \"2\"）") String taskKey,
            @ToolParam(description = "续读偏移量（结果正文的字符位置），首次调用不传，续读时传上一窗返回头里的偏移值", required = false) Integer offset,
            ToolContext toolContext) { // @formatter:on
        TaskBoardStore store = extractStore(toolContext);
        String conversationId = extractConversationId(toolContext);
        if (store == null) {
            return "[error] 任务黑板不可用（未启用 taskBoardStore）";
        }
        if (taskKey == null || taskKey.isBlank()) {
            return "[invalid_param] taskKey 不能为空，请先调用 list_tasks 获取任务 ID";
        }
        String key = taskKey.trim();
        if (!key.matches("\\d+")) {
            return "[invalid_param] taskKey 必须为纯整数（如 1、2），收到：\"" + taskKey
                    + "\"。请去掉 # 等前缀后重试，或调用 list_tasks 确认任务 ID。";
        }
        try {
            TaskBoardRecord record = store.findByTaskKey(conversationId, key);
            if (record == null) {
                return "[not_found] 未找到任务 taskKey=" + key + "，请调用 list_tasks 确认任务 ID";
            }
            return renderDetail(record, offset);
        } catch (Exception e) {
            log.warn("[TaskBoard] get_task 执行失败: conversationId={}, taskKey={}", conversationId, taskKey, e);
            return "[error] 查询任务详情失败：" + e.getMessage();
        }
    }

    // ==================== 工厂方法 ====================

    /**
     * 创建只读查询工具（list_tasks / get_task）。
     * store 与 conversationId 均从 ToolContext 获取，工具实例无状态。
     *
     * <p>每次返回同一批实例，ReactAgent 据此按身份判定调用方是否注册了黑板工具。
     */
    public static ToolCallback[] create() {
        return READ_ONLY_TOOLS.clone();
    }

    /**
     * 判断给定工具是否为黑板查询工具（按实例身份比对）。
     *
     * <p>供 ReactAgent 在 build 期检测调用方是否注册了黑板查询工具：注册了才创建存储并落行，
     * 未注册则完全零开销（不建表、不写入）。比对实例而非工具名，调用方自定义的同名工具不会被误判为启用黑板。
     */
    public static boolean isTaskBoardTool(ToolCallback callback) {
        if (callback == null) {
            return false;
        }
        for (ToolCallback tool : READ_ONLY_TOOLS) {
            if (tool == callback) {
                return true;
            }
        }
        return false;
    }

    // ==================== ToolContext 提取（复用框架既有键） ====================

    private static TaskBoardStore extractStore(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object store = toolContext.getContext().get(STORE_KEY);
        return store instanceof TaskBoardStore taskBoardStore ? taskBoardStore : null;
    }

    private static String extractConversationId(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object conversationId = toolContext.getContext().get("conversationId");
        return conversationId != null ? conversationId.toString() : null;
    }

    // ==================== 渲染（LLM 面向的纯文本） ====================

    /** 概要列表：JSON 输出，一条记录一个对象，content 只留预览；key 统一裸数字格式，避免 LLM 照抄 "#" 前缀。 */
    private static String renderList(List<TaskBoardRecord> records, String statusFilter) {
        List<TaskBoardRecord> filtered = new ArrayList<>();
        for (TaskBoardRecord record : records) {
            if (statusFilter == null || statusFilter.isBlank()
                    || record.status().name().equals(statusFilter.trim())) {
                filtered.add(record);
            }
        }
        ObjectNode root = JSON.createObjectNode();
        root.put("total", filtered.size());
        ArrayNode items = root.putArray("records");
        for (TaskBoardRecord record : filtered) {
            ObjectNode item = items.addObject();
            item.put("taskKey", record.taskKey());
            item.put("status", record.status().name());
            item.put("owner", record.ownerAgentKey());
            item.put("createdAt", record.createdAt() == null ? null : TIME_FORMAT.format(record.createdAt()));
            item.put("content", preview(record.content(), LIST_CONTENT_PREVIEW_CHARS));
        }
        return root.toString();
    }

    /**
     * 单条详情：含 result。结果超过窗口大小时按滑动窗口切片返回，
     * 头部带导航元信息（总长度/当前区间/续读 offset），读完全文可能需要多次调用。
     */
    private static String renderDetail(TaskBoardRecord record, Integer offsetParam) {
        StringBuilder sb = new StringBuilder();
        sb.append("任务 taskKey=").append(record.taskKey())
                .append("\n内容：").append(preview(record.content(), DETAIL_CONTENT_PREVIEW_CHARS))
                .append("\n状态：").append(record.status().name())
                .append("\n归属：").append(record.ownerAgentKey())
                .append('\n');
        String result = record.result();
        if (result == null || result.isBlank()) {
            sb.append("结果：（暂无执行结果）");
            return sb.toString();
        }
        int total = result.length();
        int start = offsetParam == null ? 0 : Math.max(0, Math.min(offsetParam, total));
        if (start >= total) {
            sb.append("结果：共 ").append(total).append(" 字符，请求的 offset 已超出末尾。")
                    .append("如需重读请不传 offset 从头开始。");
            return sb.toString();
        }
        int end = Math.min(start + RESULT_WINDOW_CHARS, total);
        if (end < total) {
            end = alignToLineBreak(result, start, end);
        }
        if (start == 0 && end >= total) {
            sb.append("结果：\n").append(result);
        } else {
            sb.append("结果：[共 ").append(total).append(" 字符 | 当前 ")
                    .append(start + 1).append('-').append(end)
                    .append(end >= total ? " | 已到末尾" : " | 续读：get_task(\"" + record.taskKey() + "\", offset=" + end + ")")
                    .append("]\n")
                    .append(result, start, end);
        }
        return sb.toString();
    }

    /**
     * 软边界：窗口末端尽量回退到最近的换行符之后，避免把一行内容劈成两半；
     * 找不到换行（如超长单行）时保持原硬边界。
     */
    private static int alignToLineBreak(String text, int start, int end) {
        int softFloor = start + RESULT_WINDOW_CHARS * 3 / 4;
        for (int i = end; i > softFloor && i > start; i--) {
            if (text.charAt(i - 1) == '\n') {
                return i;
            }
        }
        return end;
    }

    /** 概要预览：超长截断加省略号。 */
    private static String preview(String text, int max) {
        if (text == null) {
            return "";
        }
        String stripped = text.strip();
        return stripped.length() <= max ? stripped : stripped.substring(0, max) + "…";
    }
}
