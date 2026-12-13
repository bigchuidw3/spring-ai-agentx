package com.agentx.ai.core.background;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.List;

/**
 * 基于 JDBC 的 {@link BackgroundTaskStore} 实现，将任务全量快照持久化到
 * {@code agentx_background_task} 表。
 *
 * <p>与框架其他 DataSource 驱动组件（{@code JdbcPauseStateStore}、{@code TraceStore}）
 * 共享同一数据源。登记、完成、投递全量写入穿透，服务重启后登记表构造时
 * 恢复已完成未投递的任务，结果不因重启丢失。
 *
 * <p>表内记录是执行档案：只增不删，内存登记表驱逐任务时不删除历史行。
 *
 * <p>时间列统一用 {@code TIMESTAMP(3)}（与 {@code TraceStore}、{@code JdbcTaskBoardStore} 一致），
 * 毫秒精度，直接可读；Java 侧仍以毫秒时间戳运算，只在落库/读取时转换。
 *
 * <h2>表结构</h2>
 * <pre>
 * CREATE TABLE IF NOT EXISTS agentx_background_task (
 *     id              BIGINT       NOT NULL AUTO_INCREMENT  COMMENT '主键',
 *     task_id         VARCHAR(64)  NOT NULL                 COMMENT '任务号（bg-N）',
 *     conversation_id VARCHAR(100) NOT NULL                 COMMENT '会话ID',
 *     user_id         VARCHAR(64)  DEFAULT NULL             COMMENT '归属用户ID（原调用的userId）',
 *     session_id      BIGINT       DEFAULT NULL             COMMENT '归属调用的session ID（原调用的sessionId）',
 *     tool_name       VARCHAR(255) DEFAULT NULL             COMMENT '工具名',
 *     tool_call_id    VARCHAR(128) DEFAULT NULL             COMMENT '工具调用ID',
 *     status          VARCHAR(20)  NOT NULL                 COMMENT '状态 RUNNING/COMPLETED/FAILED',
 *     result          LONGTEXT                              COMMENT '执行结果',
 *     delivered       TINYINT      NOT NULL DEFAULT 0       COMMENT '是否已投递 0/1',
 *     created_at      TIMESTAMP(3) NOT NULL                 COMMENT '登记时间',
 *     completed_at    TIMESTAMP(3) DEFAULT NULL             COMMENT '完成时间',
 *     PRIMARY KEY (id),
 *     UNIQUE KEY uk_task_id (task_id),
 *     INDEX idx_bg_task_conversation (conversation_id),
 *     INDEX idx_bg_task_user (user_id),
 *     INDEX idx_bg_task_status (status, delivered)
 * ) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='AgentX 后台任务登记表'
 * </pre>
 *
 * @author bigchui
 */
public class JdbcBackgroundTaskStore implements BackgroundTaskStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcBackgroundTaskStore.class);

    static final String CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS agentx_background_task (
                id              BIGINT       NOT NULL AUTO_INCREMENT  COMMENT '主键',
                task_id         VARCHAR(64)  NOT NULL                 COMMENT '任务号（bg-N）',
                conversation_id VARCHAR(100) NOT NULL                 COMMENT '会话ID',
                user_id         VARCHAR(64)  DEFAULT NULL             COMMENT '归属用户ID（原调用的userId）',
                session_id      BIGINT       DEFAULT NULL             COMMENT '归属调用的session ID（原调用的sessionId）',
                tool_name       VARCHAR(255) DEFAULT NULL             COMMENT '工具名',
                tool_call_id    VARCHAR(128) DEFAULT NULL             COMMENT '工具调用ID',
                status          VARCHAR(20)  NOT NULL                 COMMENT '状态 RUNNING/COMPLETED/FAILED',
                result          LONGTEXT                              COMMENT '执行结果',
                delivered       TINYINT      NOT NULL DEFAULT 0       COMMENT '是否已投递 0/1',
                created_at      TIMESTAMP(3) NOT NULL                 COMMENT '登记时间',
                completed_at    TIMESTAMP(3) DEFAULT NULL             COMMENT '完成时间',
                PRIMARY KEY (id),
                UNIQUE KEY uk_task_id (task_id),
                INDEX idx_bg_task_conversation (conversation_id),
                INDEX idx_bg_task_user (user_id),
                INDEX idx_bg_task_status (status, delivered)
            ) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='AgentX 后台任务登记表'
            """;

    /** 旧版本表缺列时自动补列（幂等）：已存在的表不会因 CREATE TABLE IF NOT EXISTS 而升级结构。 */
    private static final String[] MIGRATION_COLUMNS = {
            "user_id    VARCHAR(64) DEFAULT NULL COMMENT '归属用户ID（原调用的userId）'",
            "session_id BIGINT      DEFAULT NULL COMMENT '归属调用的session ID（原调用的sessionId）'"
    };

    /** 旧版本表缺索引时自动补齐（幂等）：与新建表结构保持一致。 */
    private static final String[] MIGRATION_INDEXES = {
            "idx_bg_task_user (user_id)"
    };

    private static final String COLUMN_EXISTS_SQL = """
            SELECT COUNT(*) FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agentx_background_task' AND COLUMN_NAME = ?
            """;

    private static final String INDEX_EXISTS_SQL = """
            SELECT COUNT(*) FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agentx_background_task' AND INDEX_NAME = ?
            """;

    private static final String COLUMN_TYPE_SQL = """
            SELECT DATA_TYPE FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agentx_background_task' AND COLUMN_NAME = ?
            """;

    /** 旧表的时间列是毫秒时间戳（BIGINT）：加临时列按 FROM_UNIXTIME 转换后替换原列。 */
    private static final String ADD_TIMESTAMP_COLUMNS_SQL = """
            ALTER TABLE agentx_background_task
                ADD COLUMN created_at_dt   TIMESTAMP(3) NULL,
                ADD COLUMN completed_at_dt TIMESTAMP(3) NULL
            """;

    private static final String CONVERT_TIMESTAMP_SQL = """
            UPDATE agentx_background_task
            SET created_at_dt = FROM_UNIXTIME(created_at / 1000),
                completed_at_dt = IF(completed_at IS NULL OR completed_at = 0,
                                     NULL, FROM_UNIXTIME(completed_at / 1000))
            """;

    private static final String REPLACE_TIMESTAMP_COLUMNS_SQL = """
            ALTER TABLE agentx_background_task
                DROP COLUMN created_at,
                DROP COLUMN completed_at,
                CHANGE COLUMN created_at_dt   created_at   TIMESTAMP(3) NOT NULL,
                CHANGE COLUMN completed_at_dt completed_at TIMESTAMP(3) NULL
            """;

    /** 全量快照 upsert：除登记时间外所有列都随保存更新，避免出现「半行」记录。 */
    private static final String UPSERT_SQL = """
            INSERT INTO agentx_background_task
                (task_id, conversation_id, user_id, session_id, tool_name, tool_call_id,
                 status, result, delivered, created_at, completed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                conversation_id = VALUES(conversation_id),
                user_id = VALUES(user_id),
                session_id = VALUES(session_id),
                tool_name = VALUES(tool_name),
                tool_call_id = VALUES(tool_call_id),
                status = VALUES(status),
                result = VALUES(result),
                delivered = VALUES(delivered),
                completed_at = VALUES(completed_at)
            """;

    private static final String SELECT_UNDELIVERED_SQL = """
            SELECT task_id, conversation_id, user_id, session_id, tool_name, tool_call_id,
                   status, result, delivered, created_at, completed_at
            FROM agentx_background_task
            WHERE status <> 'RUNNING' AND delivered = 0 AND completed_at >= ?
            ORDER BY completed_at ASC
            """;

    /** 任务号形如 bg-N，N 为从 4 个字符之后开始的序号。 */
    private static final String MAX_TASK_SEQ_SQL = """
            SELECT COALESCE(MAX(CAST(SUBSTRING(task_id, 4) AS UNSIGNED)), 0) FROM agentx_background_task
            """;

    private static final RowMapper<BackgroundTask> ROW_MAPPER = (rs, rowNum) -> {
        Timestamp completedAt = rs.getTimestamp("completed_at");
        return BackgroundTask.restore(
                rs.getString("task_id"),
                rs.getString("conversation_id"),
                rs.getString("user_id"),
                rs.getLong("session_id"),
                rs.getString("tool_name"),
                rs.getString("tool_call_id"),
                rs.getTimestamp("created_at").getTime(),
                BackgroundTask.Status.valueOf(rs.getString("status")),
                rs.getString("result"),
                completedAt == null ? 0 : completedAt.getTime(),
                rs.getInt("delivered") == 1);
    };

    private final JdbcTemplate jdbcTemplate;
    private volatile boolean initialized;

    public JdbcBackgroundTaskStore(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    /** 建表与补列（幂等）。所有读写操作前自动调用，宿主无需显式初始化。 */
    public void initialize() {
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            jdbcTemplate.execute(CREATE_TABLE_SQL);
            migrateSchema();
            migrateTimestamps();
            initialized = true;
            log.info("[BackgroundTask] 后台任务存储表就绪: agentx_background_task");
        }
    }

    private void ensureTable() {
        if (!initialized) {
            initialize();
        }
    }

    /** 旧表缺列/缺索引时逐项补齐（按 information_schema 探测，已存在则跳过）。 */
    private void migrateSchema() {
        for (String definition : MIGRATION_COLUMNS) {
            String column = definition.strip().split("\\s+")[0];
            Integer count = jdbcTemplate.queryForObject(COLUMN_EXISTS_SQL, Integer.class, column);
            if (count != null && count == 0) {
                jdbcTemplate.execute("ALTER TABLE agentx_background_task ADD COLUMN " + definition);
                log.info("[BackgroundTask] 表结构升级: agentx_background_task 补列 {}", column);
            }
        }
        for (String definition : MIGRATION_INDEXES) {
            String index = definition.strip().split("\\s+")[0];
            Integer count = jdbcTemplate.queryForObject(INDEX_EXISTS_SQL, Integer.class, index);
            if (count != null && count == 0) {
                jdbcTemplate.execute("ALTER TABLE agentx_background_task ADD INDEX " + definition);
                log.info("[BackgroundTask] 表结构升级: agentx_background_task 补索引 {}", index);
            }
        }
    }

    /**
     * 旧表时间列类型升级：BIGINT 毫秒时间戳 → TIMESTAMP(3)（幂等）。
     * 已是 TIMESTAMP 的表直接跳过。
     */
    private void migrateTimestamps() {
        String type = jdbcTemplate.query(COLUMN_TYPE_SQL,
                rs -> rs.next() ? rs.getString(1) : null, "created_at");
        if (type == null || !"bigint".equalsIgnoreCase(type)) {
            return;
        }
        jdbcTemplate.execute(ADD_TIMESTAMP_COLUMNS_SQL);
        jdbcTemplate.update(CONVERT_TIMESTAMP_SQL);
        jdbcTemplate.execute(REPLACE_TIMESTAMP_COLUMNS_SQL);
        log.info("[BackgroundTask] 表结构升级: agentx_background_task 时间列转为 TIMESTAMP(3)");
    }

    @Override
    public void save(BackgroundTask task) {
        ensureTable();
        jdbcTemplate.update(UPSERT_SQL, task.getTaskId(), task.getConversationId(), task.getUserId(),
                task.getSessionId() > 0 ? task.getSessionId() : null,
                task.getToolName(), task.getToolCallId(), task.getStatus().name(), task.getResult(),
                task.isDelivered() ? 1 : 0, new Timestamp(task.getCreatedAt()),
                task.getCompletedAt() > 0 ? new Timestamp(task.getCompletedAt()) : null);
    }

    @Override
    public List<BackgroundTask> loadUndelivered() {
        ensureTable();
        // 只恢复兜底保留期内的任务：更早的未投递记录作为档案留在表里，不再回灌进运行时
        return jdbcTemplate.query(SELECT_UNDELIVERED_SQL, ROW_MAPPER,
                new Timestamp(System.currentTimeMillis() - BackgroundTaskRegistry.UNDELIVERED_RETENTION_MS));
    }

    @Override
    public long maxTaskSeq() {
        ensureTable();
        Long max = jdbcTemplate.queryForObject(MAX_TASK_SEQ_SQL, Long.class);
        return max == null ? 0 : max;
    }
}
