package com.agentx.ai.core.background;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 后台任务登记表 — 延迟工具后台化的中枢。
 *
 * <p>职责单一：登记转后台的工具执行、接收完成回调写入结果、
 * 为两条投递通道提供支撑——
 * <ul>
 *   <li><b>拉</b>：{@link #drainCompleted} 供每轮开场检查注入（任何宿主都可用，兜底）</li>
 *   <li><b>等</b>：{@link #awaitAnyCompletion} 供 wait_tasks 工具阻塞等待（模型主动选择）</li>
 *   <li><b>推</b>：{@link #onCompleted} 完成监听器供 ReactAgent 空闲触发唤醒轮（选配）</li>
 * </ul>
 *
 * <p>内存对象是运行时事实源（volatile 状态、CAS 恰好一次投递、完成唤醒等并发语义都在
 * {@link BackgroundTask} 上）；可选的 {@link BackgroundTaskStore} 承担写入穿透持久化与
 * 重启恢复（构造时加载已完成未投递的任务）。不传存储时为纯内存行为，重启不保留。
 * 存储只增不删：内存驱逐只释放运行时对象，落存记录作为执行档案保留。
 *
 * @author bigchui
 */
public class BackgroundTaskRegistry {

    private static final Logger log = LoggerFactory.getLogger(BackgroundTaskRegistry.class);

    /** ToolContext 中携带登记表的键名（与 taskBoardStore 等框架既有键同级）。 */
    public static final String REGISTRY_KEY = "backgroundTaskRegistry";

    /** 任务号前缀：占位结果与投递消息里统一使用，LLM 据此引用。 */
    private static final String TASK_ID_PREFIX = "bg-";

    /** 可选持久化存储：null 表示纯内存（重启不保留）。 */
    private final BackgroundTaskStore store;

    /** 已投递任务在登记表中的保留时长（毫秒）：期满驱逐，避免登记表只进不出造成内存无界增长。 */
    static final long DELIVERED_RETENTION_MS = 10 * 60_000;

    /** 已完成但未投递任务的兜底保留时长（毫秒）：会话被弃用后任务永远不会被投递，超时驱逐防泄漏。 */
    static final long UNDELIVERED_RETENTION_MS = 24 * 60 * 60_000;

    private final Map<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    private final AtomicLong idSeq = new AtomicLong(0);
    /** 完成通知的监视器对象：awaitAnyCompletion 等待 / complete 唤醒共用。 */
    private final Object lock = new Object();
    /** 完成监听器（最多一个，唤醒轮触发）。 */
    private volatile Consumer<BackgroundTask> completionListener;

    /**
     * 纯内存登记表（无持久化，重启不保留）。
     */
    public BackgroundTaskRegistry() {
        this(null);
    }

    /**
     * 带持久化的登记表：登记/完成/投递/驱逐写入穿透到存储，构造时恢复已完成未投递的任务
     * （服务重启后结果不丢，下一轮开场检查或唤醒轮照常投递）。
     */
    public BackgroundTaskRegistry(BackgroundTaskStore store) {
        this.store = store;
        if (store != null) {
            for (BackgroundTask task : store.loadUndelivered()) {
                tasks.putIfAbsent(task.getTaskId(), task);
            }
            // 续号：任务号不能从 bg-1 重来，否则重启后的新任务会 upsert 覆盖同号的历史记录
            idSeq.set(store.maxTaskSeq());
        }
    }

    /**
     * 从任务号（bg-N）解析序号，无法解析返回 0。
     */
    static long parseTaskSeq(String taskId) {
        if (taskId == null || !taskId.startsWith(TASK_ID_PREFIX)) {
            return 0;
        }
        try {
            return Long.parseLong(taskId.substring(TASK_ID_PREFIX.length()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 登记一个转后台的工具执行，返回任务记录（状态 RUNNING）。
     * 归属信息（userId / sessionId）随登记写入任务记录，任务属于哪一次调用查记录即可知。
     */
    public BackgroundTask register(String conversationId, String userId, long sessionId,
                                   String toolName, String toolCallId) {
        evictStale();
        BackgroundTask task = new BackgroundTask(
                TASK_ID_PREFIX + idSeq.incrementAndGet(), conversationId, userId, sessionId,
                toolName, toolCallId);
        tasks.put(task.getTaskId(), task);
        if (store != null) {
            store.save(task);
        }
        return task;
    }

    /**
     * 写入任务终态：结果落表、唤醒等待方、触发完成监听器。
     * 仅由后台完成回调调用；任务重复完成时以首次为准。
     */
    public void complete(BackgroundTask task, String result, boolean success) {
        if (task.isFinished()) {
            return;
        }
        task.finish(result, success);
        if (store != null) {
            store.save(task);
        }
        synchronized (lock) {
            lock.notifyAll();
        }
        log.info("[BackgroundTask] 后台任务完成: taskId={}, tool={}, conversationId={}, status={}",
                task.getTaskId(), task.getToolName(), task.getConversationId(), task.getStatus());
        Consumer<BackgroundTask> listener = this.completionListener;
        if (listener != null) {
            try {
                listener.accept(task);
            } catch (Exception e) {
                log.warn("[BackgroundTask] 完成监听器执行失败: taskId={}", task.getTaskId(), e);
            }
        }
    }

    /**
     * 取出该会话所有已完成且未投递的任务（取出即标记已投递，保证只投递一次）。
     * 供每轮开场检查调用，结果以 user 消息身份注入对话。
     */
    public List<BackgroundTask> drainCompleted(String conversationId) {
        List<BackgroundTask> drained = new ArrayList<>();
        for (BackgroundTask task : tasks.values()) {
            if (task.isFinished() && conversationId.equals(task.getConversationId())
                    && markDelivered(task)) {
                drained.add(task);
            }
        }
        drained.sort((a, b) -> Long.compare(a.getCompletedAt(), b.getCompletedAt()));
        evictStale();
        return drained;
    }

    /**
     * 驱逐过期任务，避免登记表只进不出：已投递的任务保留 10 分钟；
     * 已完成但一直无人投递（会话被弃用）的任务保留 24 小时兜底。
     * 保留期内 wait_tasks / list_background_tasks 仍可按 task_id 查到，期满后返回 not_found。
     * <p>
     * 只驱逐内存对象，不动存储：落存的任务记录是执行档案，由宿主按自身留存策略清理。
     */
    private void evictStale() {
        long now = System.currentTimeMillis();
        tasks.values().removeIf(task -> {
            if (!task.isFinished()) {
                return false;
            }
            long age = now - task.getCompletedAt();
            return task.isDelivered() ? age > DELIVERED_RETENTION_MS : age > UNDELIVERED_RETENTION_MS;
        });
    }

    /**
     * 该会话是否存在已完成未投递的任务（非破坏性检查，唤醒轮入口用）。
     */
    public boolean hasUndelivered(String conversationId) {
        for (BackgroundTask task : tasks.values()) {
            if (task.isFinished() && conversationId.equals(task.getConversationId())
                    && !task.isDelivered()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按任务号查询该会话的任务（wait_tasks 按 task_ids 等待时使用）。
     * 会话不匹配返回 null，防止跨会话探测他人任务。
     */
    public BackgroundTask find(String conversationId, String taskId) {
        BackgroundTask task = tasks.get(taskId);
        return task != null && conversationId.equals(task.getConversationId()) ? task : null;
    }

    /**
     * 该会话登记过的全部任务，按登记时间升序（wait_tasks / list_background_tasks
     * 省略 task_ids 时使用）。
     */
    public List<BackgroundTask> findAll(String conversationId) {
        List<BackgroundTask> all = new ArrayList<>();
        for (BackgroundTask task : tasks.values()) {
            if (conversationId.equals(task.getConversationId())) {
                all.add(task);
            }
        }
        all.sort((a, b) -> Long.compare(a.getCreatedAt(), b.getCreatedAt()));
        return all;
    }

    /**
     * 该会话最近一个任务的归属 userId（按登记时间倒序取第一个非空值），供宿主溯源：
     * 唤醒轮等宿主发起的调用需要以原调用的 userId 身份执行时直接取用，无需查会话表反推。
     * 会话无任务或任务未携带 userId 时返回 null。
     */
    public String findOwnerUserId(String conversationId) {
        List<BackgroundTask> all = findAll(conversationId);
        for (int i = all.size() - 1; i >= 0; i--) {
            String userId = all.get(i).getUserId();
            if (userId != null && !userId.isBlank()) {
                return userId;
            }
        }
        return null;
    }

    /**
     * 阻塞等待任意后台任务完成，最多等待 timeoutMs 毫秒。完成任务的是哪个会话不影响唤醒，
     * 调用方被唤醒后自行复查目标任务状态。
     * 供 wait_tasks 工具循环调用。
     */
    public void awaitAnyCompletion(long timeoutMs) {
        synchronized (lock) {
            try {
                lock.wait(timeoutMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 标记任务已投递（wait_tasks 返回结果时调用，避免开场检查重复投递）。
     * 返回是否由本次标记成功（false 表示已被投递过，调用方应跳过）。
     */
    public boolean markDelivered(BackgroundTask task) {
        if (!task.markDelivered()) {
            return false;
        }
        if (store != null) {
            store.save(task);
        }
        return true;
    }

    /**
     * 注册完成监听器（最多一个）。ReactAgent 启用唤醒轮时注册：
     * 回调线程内应自行判断会话忙闲并决定是否发起唤醒轮。
     */
    public void onCompleted(Consumer<BackgroundTask> listener) {
        this.completionListener = listener;
    }

    /**
     * 渲染投递消息：结果以 user 角色消息进入对话，用 XML 标记包裹便于模型识别来源。
     * 伪造 assistant 消息会让模型误认为自己的输出，协议语义就乱了——通知一律走 user 侧。
     */
    public String formatResults(List<BackgroundTask> tasks) {
        StringBuilder sb = new StringBuilder();
        for (BackgroundTask task : tasks) {
            sb.append("<background_task_result task=\"").append(task.getTaskId())
                    .append("\" tool=\"").append(task.getToolName())
                    .append("\" status=\"").append(task.getStatus().name().toLowerCase())
                    .append("\" elapsed=\"").append(task.elapsedSeconds()).append("s\">\n")
                    .append(task.getResult() == null ? "（无返回内容）" : task.getResult())
                    .append("\n</background_task_result>\n");
        }
        return sb.toString().stripTrailing();
    }

    /**
     * 转后台时返回给 LLM 的占位结果：闭合本条 tool_call 的协议，并明确告知模型
     * 不要等待轮询（这句提示词是机制的一部分，不是客套话）。
     * {@code waitToolAvailable} 为 false 时（Agent 未注入 wait_tasks 工具）不出现等待建议，
     * 避免模型调用不存在的工具。
     */
    public String buildPlaceholder(BackgroundTask task, long stageTimeoutMs, boolean waitToolAvailable) {
        String base = "[后台任务] 工具 " + task.getToolName() + " 执行超过 " + (stageTimeoutMs / 1000)
                + " 秒尚未完成，已转入后台继续运行（task_id=" + task.getTaskId() + "），进程不会被中断，结果不会丢失。"
                + "本轮不要等待或轮询该任务，可先处理其他工作或直接结束本轮；"
                + "任务完成后结果会自动注入后续对话。";
        String waitHint = waitToolAvailable
                ? "如后续步骤依赖该结果，可调用 wait_tasks(task_ids=\"" + task.getTaskId() + "\") 阻塞等待（单次最长 120 秒）；"
                : "";
        return base + waitHint
                + "只想查看进度不等待，可调用 list_background_tasks(task_ids=\"" + task.getTaskId() + "\")。";
    }
}
