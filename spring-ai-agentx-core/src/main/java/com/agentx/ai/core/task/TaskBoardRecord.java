package com.agentx.ai.core.task;

import java.time.LocalDateTime;

/**
 * 任务黑板记录 — 会话级共享任务区域的一行事实（agentx_task_board 表）。
 *
 * <p>黑板上只有一种记录：委派执行记录。子 Agent 委派执行结束后由框架自动写入
 * （ownerAgentKey=子Agent名，result=结果原文），append-only，框架是唯一写入方。
 *
 * <p>{@code taskKey} 是会话内自增的纯整数序号（LLM 友好的引用锚点），
 * (conversationId, taskKey) 唯一，是只读查询（get_task）的定位依据。
 *
 * @author bigchui
 */
public record TaskBoardRecord(
        Long id,
        String conversationId,
        String taskKey,
        String ownerAgentKey,
        String content,
        Status status,
        String result,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {

    /** 执行终态：委派执行记录落盘时即已结束。 */
    public enum Status {
        completed, failed;

        public static Status fromCode(String code) {
            if (code == null) {
                return null;
            }
            for (Status s : values()) {
                if (s.name().equals(code)) {
                    return s;
                }
            }
            throw new IllegalArgumentException("未知任务状态: " + code);
        }
    }

    /** 创建一条新记录（入库前用，id/时间戳由 Store 填充）。 */
    public static TaskBoardRecord of(String conversationId, String taskKey, String ownerAgentKey,
                                     String content, Status status, String result) {
        return new TaskBoardRecord(null, conversationId, taskKey, ownerAgentKey,
                content, status, result, null, null);
    }

    /** 填充主键与时间戳（内存实现落行时用；JDBC 实现的时间戳由数据库列写入）。 */
    public TaskBoardRecord withId(Long id) {
        LocalDateTime now = LocalDateTime.now();
        return new TaskBoardRecord(id, conversationId, taskKey, ownerAgentKey,
                content, status, result, now, now);
    }
}
