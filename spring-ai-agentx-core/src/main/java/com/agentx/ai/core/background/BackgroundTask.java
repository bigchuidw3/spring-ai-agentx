package com.agentx.ai.core.background;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 后台任务记录 — 工具执行超过阶段阈值转入后台后的一次登记。
 * <p>
 * 生命周期：{@link #register} 创建（RUNNING）→ 后台线程执行完成 →
 * {@link BackgroundTaskRegistry#complete} 写入结果（COMPLETED / FAILED）→
 * 被投递进对话（开场检查注入或 wait_tasks 返回，标记 delivered）。
 * <p>
 * 归属字段（userId / sessionId）在登记时随调用参数写入，任务属于哪一次调用
 * 直接查记录即可，宿主无需再经会话表反查。
 * <p>
 * 状态字段使用 volatile：写入方是后台完成回调线程，读取方是主循环与等待工具线程。
 *
 * @author bigchui
 */
public class BackgroundTask {

    public enum Status { RUNNING, COMPLETED, FAILED }

    private final String taskId;
    private final String conversationId;
    /** 归属用户 ID（来自原调用的 params.userId，未传时为 null）。 */
    private final String userId;
    /** 归属调用的 session ID（原调用的 sessionId，未知时为 0）。 */
    private final long sessionId;
    private final String toolName;
    private final String toolCallId;
    private final long createdAt;
    private volatile Status status = Status.RUNNING;
    private volatile String result;
    private volatile long completedAt;
    private final AtomicBoolean delivered = new AtomicBoolean(false);

    BackgroundTask(String taskId, String conversationId, String userId, long sessionId,
                   String toolName, String toolCallId) {
        this(taskId, conversationId, userId, sessionId, toolName, toolCallId, System.currentTimeMillis());
    }

    BackgroundTask(String taskId, String conversationId, String userId, long sessionId,
                   String toolName, String toolCallId, long createdAt) {
        this.taskId = taskId;
        this.conversationId = conversationId;
        this.userId = userId;
        this.sessionId = sessionId;
        this.toolName = toolName;
        this.toolCallId = toolCallId;
        this.createdAt = createdAt;
    }

    /**
     * 从存储重建任务记录（{@link BackgroundTaskStore} 实现恢复数据时使用，同包可见）。
     * delivered 直接置位：能从存储读出的投递状态即为事实，无需 CAS。
     */
    static BackgroundTask restore(String taskId, String conversationId, String userId, long sessionId,
                                  String toolName, String toolCallId, long createdAt,
                                  Status status, String result, long completedAt, boolean delivered) {
        BackgroundTask task = new BackgroundTask(
                taskId, conversationId, userId, sessionId, toolName, toolCallId, createdAt);
        task.status = status;
        task.result = result;
        task.completedAt = completedAt;
        if (delivered) {
            task.delivered.set(true);
        }
        return task;
    }

    public String getTaskId() {
        return taskId;
    }

    public String getConversationId() {
        return conversationId;
    }

    public String getUserId() {
        return userId;
    }

    public long getSessionId() {
        return sessionId;
    }

    public String getToolName() {
        return toolName;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public Status getStatus() {
        return status;
    }

    public String getResult() {
        return result;
    }

    public long getCompletedAt() {
        return completedAt;
    }

    /** 已运行时长（秒）：已完成按实际耗时，运行中按至今。 */
    public long elapsedSeconds() {
        long end = isFinished() ? completedAt : System.currentTimeMillis();
        return Math.max(0, (end - createdAt) / 1000);
    }

    public boolean isFinished() {
        return status != Status.RUNNING;
    }

    public boolean isDelivered() {
        return delivered.get();
    }

    /** 标记已投递（CAS 保证只投递一次），返回是否由本次标记成功。 */
    boolean markDelivered() {
        return delivered.compareAndSet(false, true);
    }

    /** 写入终态（仅由登记表在完成回调中调用一次）。 */
    void finish(String result, boolean success) {
        this.result = result;
        this.status = success ? Status.COMPLETED : Status.FAILED;
        this.completedAt = System.currentTimeMillis();
    }
}
