package com.agentx.ai.core.task;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 任务黑板 JDBC 实现 — agentx_task_board 表，随 DataSource 持久化。
 *
 * <p>配置了 DataSource 时框架自动选择本实现（建表前先判断表是否存在，不存在才创建），
 * 重启、中断恢复、多节点天然安全。由 {@code DataSourceStorageFactory.createTaskBoardStore} 创建。
 *
 * <p>并发模型：按会话 id 的 striped lock 串行化「分配 taskKey + 插入」临界区，
 * 保护 (conversation_id, task_key) 唯一键不被并行委派撞穿。锁在单节点内有效；
 * 多节点共享同一份数据，同一会话的跨节点并行委派仍有唯一键冲突可能，
 * 冲突的写入静默丢弃（告警日志），不影响委派主流程。
 *
 * @author bigchui
 * @see TaskBoardStore
 * @see InMemoryTaskBoardStore
 */
public class JdbcTaskBoardStore implements TaskBoardStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcTaskBoardStore.class);

    /** conversationId 缺失时的兜底分区键（与 InMemoryTaskBoardStore 一致），保证裸调用场景读写命中同一分区。 */
    private static final String DEFAULT_PARTITION = "__default__";

    /** 会话维度 striped lock 数量：固定对象池按会话 id 哈希取模，避免每个会话常驻一个锁对象。 */
    private static final int LOCK_STRIPES = 64;

    private static final String CREATE_TABLE_SQL = """
            CREATE TABLE agentx_task_board (
                id              BIGINT       NOT NULL  COMMENT '主键ID（雪花）',
                conversation_id VARCHAR(100) NOT NULL  COMMENT '会话窗口ID',
                task_key        VARCHAR(20)  NOT NULL  COMMENT '任务ID：会话内自增纯整数序号，LLM 引用锚点',
                owner_agent_key VARCHAR(100) NOT NULL COMMENT '执行者：子agent名',
                content         LONGTEXT     NOT NULL COMMENT '委派的任务描述（task 参数原文）',
                status          VARCHAR(20)  NOT NULL  COMMENT '状态：completed/failed',
                result          LONGTEXT              COMMENT '执行结果正文（子 Agent 结果原文）',
                created_at      TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
                updated_at      TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
                PRIMARY KEY (id)
            ) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='AgentX任务黑板（会话级子Agent执行结果共享区）'
            """;

    private static final String CREATE_UNIQUE_IDX_SQL = """
            CREATE UNIQUE INDEX uk_task_board ON agentx_task_board (conversation_id, task_key)
            """;

    private static final String INSERT_SQL = """
            INSERT INTO agentx_task_board
                (id, conversation_id, task_key, owner_agent_key, content, status, result, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    /** 建表前先查表是否存在，存在即跳过，不靠异常驱动建表。 */
    private static final String TABLE_EXISTS_SQL = """
            SELECT COUNT(*) FROM information_schema.TABLES
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agentx_task_board'
            """;

    private static final String SELECT_BY_CONVERSATION_SQL = """
            SELECT id, conversation_id, task_key, owner_agent_key, content, status, result, created_at, updated_at
            FROM agentx_task_board WHERE conversation_id = ? ORDER BY CAST(task_key AS UNSIGNED)
            """;

    private static final String SELECT_BY_KEY_SQL = """
            SELECT id, conversation_id, task_key, owner_agent_key, content, status, result, created_at, updated_at
            FROM agentx_task_board WHERE conversation_id = ? AND task_key = ?
            """;

    /** 取会话内最大的 task_key（按数值比较，不依赖主键 id 的生成顺序）。 */
    private static final String SELECT_LAST_KEY_SQL = """
            SELECT COALESCE(MAX(CAST(task_key AS UNSIGNED)), 0) FROM agentx_task_board WHERE conversation_id = ?
            """;

    private static final RowMapper<TaskBoardRecord> ROW_MAPPER = (rs, rowNum) -> new TaskBoardRecord(
            rs.getLong("id"),
            rs.getString("conversation_id"),
            rs.getString("task_key"),
            rs.getString("owner_agent_key"),
            rs.getString("content"),
            TaskBoardRecord.Status.fromCode(rs.getString("status")),
            rs.getString("result"),
            toLocalDateTime(rs.getTimestamp("created_at")),
            toLocalDateTime(rs.getTimestamp("updated_at")));

    private final JdbcTemplate jdbcTemplate;

    /** 操作前自动建表（幂等）：与框架其他 DataSource 驱动组件一致，宿主无需显式初始化。 */
    private void ensureInitialized() {
        if (!initialized) {
            initialize();
        }
    }

    /** 会话维度 striped lock：只串行化「分配 taskKey + 插入」的临界区。 */
    private final Object[] conversationLocks = new Object[LOCK_STRIPES];

    private volatile boolean initialized;

    public JdbcTaskBoardStore(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        for (int i = 0; i < conversationLocks.length; i++) {
            conversationLocks[i] = new Object();
        }
    }

    public void initialize() {
        if (!initialized) {
            synchronized (this) {
                if (!initialized) {
                    if (tableExists()) {
                        log.debug("agentx_task_board already exists, skip creation");
                    } else {
                        try {
                            jdbcTemplate.execute(CREATE_TABLE_SQL);
                            jdbcTemplate.execute(CREATE_UNIQUE_IDX_SQL);
                            log.info("agentx_task_board table initialized");
                        } catch (Exception e) {
                            // 多节点同时启动时可能已被其他节点建好，重复建表报错不影响使用；
                            // 权限等其它原因导致建表失败也不阻断 Agent 构建，后续写入会单独告警
                            log.warn("[TaskBoard] 建表跳过（可能已存在或无 DDL 权限）: {}", e.getMessage());
                        }
                    }
                    initialized = true;
                }
            }
        }
    }

    private boolean tableExists() {
        Long count = jdbcTemplate.queryForObject(TABLE_EXISTS_SQL, Long.class);
        return count != null && count > 0;
    }

    // ==================== 写路径：委派结果自动捕获（唯一写入方） ====================

    @Override
    public TaskBoardRecord recordDelegationResult(String conversationId, String agentName,
                                                  String content, String result, TaskBoardRecord.Status status) {
        ensureInitialized();
        String partition = partitionOf(conversationId);
        try {
            synchronized (lockFor(partition)) {
                TaskBoardRecord record = TaskBoardRecord.of(partition, allocateNextKey(partition),
                        agentName, content, status, result);
                insert(record);
                return record;
            }
        } catch (Exception e) {
            // 黑板写入失败不影响委派结果返回
            log.warn("[TaskBoard] 委派结果写入失败: conversationId={}, agent={}", conversationId, agentName, e);
            return null;
        }
    }

    // ==================== 读路径 ====================

    @Override
    public List<TaskBoardRecord> findByConversation(String conversationId) {
        ensureInitialized();
        return jdbcTemplate.query(SELECT_BY_CONVERSATION_SQL, ROW_MAPPER, partitionOf(conversationId));
    }

    @Override
    public TaskBoardRecord findByTaskKey(String conversationId, String taskKey) {
        ensureInitialized();
        List<TaskBoardRecord> records = jdbcTemplate.query(SELECT_BY_KEY_SQL, ROW_MAPPER,
                partitionOf(conversationId), taskKey);
        return records.isEmpty() ? null : records.get(0);
    }

    // ==================== 内部实现 ====================

    private void insert(TaskBoardRecord record) {
        LocalDateTime now = LocalDateTime.now();
        long id = IdWorker.getId();
        jdbcTemplate.update(INSERT_SQL, id, record.conversationId(), record.taskKey(), record.ownerAgentKey(),
                record.content(), record.status().name(), record.result(),
                Timestamp.valueOf(now), Timestamp.valueOf(now));
    }

    /**
     * 分配会话内下一个 task_key（纯数字、随入库单调递增）。必须在会话锁内调用。
     */
    private String allocateNextKey(String partition) {
        Long last = jdbcTemplate.queryForObject(SELECT_LAST_KEY_SQL, Long.class, partition);
        return String.valueOf(last == null ? 1 : last + 1);
    }

    private Object lockFor(String partition) {
        return conversationLocks[Math.floorMod(partition.hashCode(), LOCK_STRIPES)];
    }

    private static String partitionOf(String conversationId) {
        return conversationId != null && !conversationId.isBlank() ? conversationId : DEFAULT_PARTITION;
    }

    private static LocalDateTime toLocalDateTime(Timestamp timestamp) {
        return timestamp != null ? timestamp.toLocalDateTime() : null;
    }
}
