package com.agentx.ai.core.task;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 任务黑板内存实现 — 未配置 DataSource 时的默认兜底（与 {@code InMemoryPauseStateStore} 同一策略）。
 *
 * <p>调用方注册黑板查询工具或显式传入存储时启用；未配置 DataSource 时框架选用本实现，
 * 保证子 Agent 结果共享机制开箱即得。数据仅存于当前 JVM 内存（按会话分区），
 * 重启不保留、多节点不共享；需要持久化时配置 DataSource 即自动切换为 {@link JdbcTaskBoardStore}。
 *
 * <p>并发模型：master 一轮可并行委派多个子 Agent，「分配 taskKey + 追加」以分区记录列表自身为锁串行化；
 * 读路径无锁（{@link CopyOnWriteArrayList} 保证遍历安全）。
 *
 * <p>会话 ID 缺失（无会话管理的裸调用）时退化为单一默认分区，
 * 保证同一请求内并行委派的多个子 Agent 仍能互相看到执行结果。
 *
 * @author bigchui
 * @see TaskBoardStore
 * @see JdbcTaskBoardStore
 */
public class InMemoryTaskBoardStore implements TaskBoardStore {

    private static final Logger log = LoggerFactory.getLogger(InMemoryTaskBoardStore.class);

    /** conversationId 缺失时的兜底分区键（写读两路统一走此映射，保证可见）。 */
    private static final String DEFAULT_PARTITION = "__default__";

    /** 分区：conversationId → 该会话的执行记录（追加序）。写少读多，CopyOnWriteArrayList 保证并行委派下的无锁读安全。 */
    private final Map<String, List<TaskBoardRecord>> partitions = new ConcurrentHashMap<>();

    @Override
    public TaskBoardRecord recordDelegationResult(String conversationId, String agentName,
                                                  String content, String result, TaskBoardRecord.Status status) {
        try {
            String partition = partitionOf(conversationId);
            List<TaskBoardRecord> records = partitions.computeIfAbsent(partition, k -> new CopyOnWriteArrayList<>());
            synchronized (records) {
                String taskKey = nextKey(records);
                TaskBoardRecord record = TaskBoardRecord.of(partition, taskKey, agentName, content, status, result)
                        .withId(IdWorker.getId());
                records.add(record);
                return record;
            }
        } catch (Exception e) {
            // 黑板写入失败不影响委派结果返回
            log.warn("[TaskBoard] 委派结果写入失败: conversationId={}, agent={}", conversationId, agentName, e);
            return null;
        }
    }

    @Override
    public List<TaskBoardRecord> findByConversation(String conversationId) {
        List<TaskBoardRecord> records = partitions.get(partitionOf(conversationId));
        return records != null ? List.copyOf(records) : List.of();
    }

    @Override
    public TaskBoardRecord findByTaskKey(String conversationId, String taskKey) {
        List<TaskBoardRecord> records = partitions.get(partitionOf(conversationId));
        if (records == null || taskKey == null) {
            return null;
        }
        for (TaskBoardRecord record : records) {
            if (taskKey.equals(record.taskKey())) {
                return record;
            }
        }
        return null;
    }

    // ==================== 内部实现 ====================

    private String partitionOf(String conversationId) {
        return conversationId != null && !conversationId.isBlank() ? conversationId : DEFAULT_PARTITION;
    }

    /** 分配下一个 task_key（纯数字、单调递增）。必须在分区锁内调用。 */
    private String nextKey(List<TaskBoardRecord> records) {
        if (records.isEmpty()) {
            return "1";
        }
        String last = records.get(records.size() - 1).taskKey();
        return String.valueOf(Long.parseLong(last) + 1);
    }
}
