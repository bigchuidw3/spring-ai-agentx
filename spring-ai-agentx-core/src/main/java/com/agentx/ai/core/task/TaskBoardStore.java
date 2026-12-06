package com.agentx.ai.core.task;

import java.util.List;

/**
 * 任务黑板存储接口 — 会话级共享任务区域，风格对齐 {@code SessionMessageStore}。
 *
 * <p>定位：子 Agent 执行结果的共享日志。master 与子 Agent 之间的结果传递由委派工具返回值
 * （tool result）天然完成；黑板补的是断掉的那条通道 —— 子 Agent 之间互相看不到对方的执行结果。
 * 因此写入方只有框架一处：子 Agent 委派执行结束，框架自动落一条执行记录
 * （owner=子Agent名、result=结果原文），append-only，无任何 LLM 写路径。
 *
 * <p>实现选择由框架自动完成（黑板启用后）：
 * <ul>
 *   <li>配置了 DataSource：{@link JdbcTaskBoardStore}（agentx_task_board 表，持久化）；</li>
 *   <li>未配置 DataSource：{@link InMemoryTaskBoardStore}（内存兜底，重启不保留）。</li>
 * </ul>
 *
 * <p>并发约束：master 一轮可并行委派多个子 Agent（每个 tool call 独立线程），
 * 「分配 taskKey + 写入」必须按会话维度串行化，否则并行委派会撞 (conversation_id, task_key) 唯一性。
 *
 * @author bigchui
 */
public interface TaskBoardStore {

    /**
     * 子 Agent 委派执行结束后由框架调用：自动落一条执行记录（owner=子Agent名，result=结果原文）。
     * append-only，框架是黑板的唯一写入方。
     *
     * @param conversationId 会话 ID（为 null 时内置实现统一退化为默认分区，保证读写命中同一处）
     * @param agentName      执行的子 Agent 名称
     * @param content        委派的任务描述（spawn 的 task 参数原文）
     * @param result         子 Agent 执行结果原文（tool 返回值）
     * @param status         执行终态（completed / failed）
     * @return 落库后的记录（失败静默返回 null，不影响委派主流程）
     */
    TaskBoardRecord recordDelegationResult(String conversationId, String agentName,
                                           String content, String result, TaskBoardRecord.Status status);

    /** 按会话查全部任务记录，按写入顺序（即 task_key 顺序）返回。 */
    List<TaskBoardRecord> findByConversation(String conversationId);

    /** 按 taskKey 查单条记录，不存在返回 null（key 须为合法纯数字，由查询工具校验）。 */
    TaskBoardRecord findByTaskKey(String conversationId, String taskKey);
}
