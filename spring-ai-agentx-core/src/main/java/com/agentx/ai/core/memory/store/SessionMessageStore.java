package com.agentx.ai.core.memory.store;

import com.agentx.ai.core.model.TimedMessage;
import com.agentx.ai.core.utils.MessageJsonSerializer;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 会话消息链存储 — agentx_session 表的 CRUD。
 * 每条消息一行，按 conversation_id + state_key 聚合，item_index 保留顺序。
 * 终态时批量追加本次调用新增的消息，ReAct 循环中不触碰 DB。
 *
 * @author bigchui
 */
public class SessionMessageStore {

    private static final Logger log = LoggerFactory.getLogger(SessionMessageStore.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private static final String CREATE_TABLE_SQL = """
            CREATE TABLE agentx_session (
                id              BIGINT       NOT NULL  COMMENT '主键ID',
                conversation_id VARCHAR(100) NOT NULL  COMMENT '会话窗口ID',
                session_id      VARCHAR(100) NOT NULL  COMMENT '会话ID（master=本次调用，subagent=子会话句柄，雪花long）',
                agent_key       VARCHAR(100) NOT NULL DEFAULT 'master' COMMENT '消息归属：master / 子agent名',
                parent_session_id VARCHAR(100) DEFAULT NULL COMMENT '父master调用的session_id',
                parent_tool_call_id VARCHAR(100) DEFAULT NULL COMMENT '派生出本subagent调用的ToolCall id',
                user_id         VARCHAR(100) DEFAULT NULL COMMENT '用户ID',
                state_key       VARCHAR(255) NOT NULL  COMMENT '状态键: original_messages / working_messages / offload_context',
                item_index      INT          NOT NULL DEFAULT 0 COMMENT '消息在状态键内的序号',
                state_data      LONGTEXT     NOT NULL  COMMENT '消息JSON（MessageJsonSerializer 序列化）',
                created_at      TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
                updated_at      TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
                PRIMARY KEY (id)
            ) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='AgentX会话消息链表'
            """;

    private static final String CREATE_IDX_SESSION_SQL = """
            CREATE INDEX idx_session_state ON agentx_session (session_id, state_key)
            """;

    private static final String CREATE_IDX_CONV_SQL = """
            CREATE INDEX idx_conv_state ON agentx_session (conversation_id, state_key)
            """;

    private static final String CREATE_IDX_AGENT_SQL = """
            CREATE INDEX idx_conv_agent_state ON agentx_session (conversation_id, agent_key, state_key)
            """;

    private static final String INSERT_SQL = """
            INSERT INTO agentx_session (id, conversation_id, session_id, agent_key, parent_session_id, parent_tool_call_id, user_id, state_key, item_index, state_data, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_SQL = """
            SELECT state_data FROM agentx_session
            WHERE conversation_id = ? AND agent_key = ? AND state_key = ?
            ORDER BY item_index ASC, id ASC
            """;

    private static final String MAX_INDEX_SQL = """
            SELECT COALESCE(MAX(item_index), -1) FROM agentx_session
            WHERE conversation_id = ? AND agent_key = ? AND state_key = ?
            """;

    private static final String DELETE_BY_CONV_KEY_SQL = """
            DELETE FROM agentx_session
            WHERE conversation_id = ? AND agent_key = ? AND state_key = ?
            """;

    private static final String SELECT_OFFLOAD_SQL = """
            SELECT state_data FROM agentx_session
            WHERE conversation_id = ? AND agent_key = ? AND state_key = 'offload_context'
            ORDER BY item_index ASC, id ASC
            """;

    private static final String SELECT_OFFLOAD_BY_UUID_SQL = """
            SELECT state_data FROM agentx_session
            WHERE state_key = 'offload_context' AND state_data LIKE ?
            LIMIT 1
            """;

    private final JdbcTemplate jdbcTemplate;
    private volatile boolean initialized = false;

    public SessionMessageStore(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public void initialize() {
        ensureInitialized();
    }

    private void ensureInitialized() {
        if (!initialized) {
            synchronized (this) {
                if (!initialized) {
                    try {
                        jdbcTemplate.execute(CREATE_TABLE_SQL);
                    } catch (Exception e) {
                        log.debug("Table agentx_session creation skipped (may already exist): {}", e.getMessage());
                    }
                    try {
                        jdbcTemplate.execute(CREATE_IDX_SESSION_SQL);
                    } catch (Exception e) {
                        log.debug("Index idx_session_state skipped: {}", e.getMessage());
                    }
                    try {
                        jdbcTemplate.execute(CREATE_IDX_CONV_SQL);
                    } catch (Exception e) {
                        log.debug("Index idx_conv_state skipped: {}", e.getMessage());
                    }
                    try {
                        jdbcTemplate.execute(CREATE_IDX_AGENT_SQL);
                    } catch (Exception e) {
                        log.debug("Index idx_conv_agent_state skipped: {}", e.getMessage());
                    }
                    migrateColumns();
                    initialized = true;
                    log.info("agentx_session table initialized");
                }
            }
        }
    }

    /**
     * 为存量表补齐 agent 维度列（幂等，列已存在则静默跳过）。
     */
    private void migrateColumns() {
        String[] ddl = {
                "ALTER TABLE agentx_session ADD COLUMN agent_key VARCHAR(100) NOT NULL DEFAULT 'master'",
                "ALTER TABLE agentx_session ADD COLUMN parent_session_id VARCHAR(100) DEFAULT NULL",
                "ALTER TABLE agentx_session ADD COLUMN parent_tool_call_id VARCHAR(100) DEFAULT NULL"
        };
        for (String sql : ddl) {
            try {
                jdbcTemplate.execute(sql);
            } catch (Exception e) {
                log.debug("Column migration skipped (may already exist): {}", e.getMessage());
            }
        }
    }

    /**
     * 加载某会话窗口指定状态键的全部消息，按 item_index 顺序合并。
     * 用于多轮对话加载历史上下文。
     */
    public List<Message> getMessages(String conversationId, String stateKey) {
        return getMessages(conversationId, "master", stateKey);
    }

    /**
     * 加载某会话窗口指定 agent 分区、指定状态键的全部消息。
     */
    public List<Message> getMessages(String conversationId, String agentKey, String stateKey) {
        if (conversationId == null || agentKey == null || stateKey == null) {
            return new ArrayList<>();
        }
        ensureInitialized();
        List<String> jsonList = jdbcTemplate.queryForList(
                SELECT_SQL, String.class, conversationId, agentKey, stateKey);

        List<Message> all = new ArrayList<>(jsonList.size() * 2);
        for (String json : jsonList) {
            if (json != null && !json.isBlank()) {
                all.addAll(MessageJsonSerializer.fromJson(json));
            }
        }
        return all;
    }

    /**
     * 批量追加消息。item_index 从当前最大值 +1 起递增。
     * 终态时调用：一次调用新增的消息一次性写入，避免 ReAct 循环中频繁 DB I/O。
     * system 消息属于运行时外部上下文，不进入 agentx_session。
     */
    public void appendMessages(String conversationId, String agentKey, long sessionId, String userId,
                               String stateKey, List<TimedMessage> messages,
                               String parentSessionId, String parentToolCallId) {
        if (conversationId == null || agentKey == null || stateKey == null
                || messages == null || messages.isEmpty()) {
            return;
        }
        ensureInitialized();

        List<TimedMessage> persisted = new ArrayList<>(messages.size());
        for (TimedMessage timed : messages) {
            if (!(timed.message() instanceof SystemMessage)) {
                persisted.add(timed);
            }
        }
        if (persisted.isEmpty()) {
            return;
        }

        Integer maxIndex = jdbcTemplate.queryForObject(MAX_INDEX_SQL, Integer.class,
                conversationId, agentKey, stateKey);
        int startIndex = (maxIndex == null ? -1 : maxIndex) + 1;

        String sessionIdStr = String.valueOf(sessionId);
        List<Object[]> batchArgs = new ArrayList<>(persisted.size());
        for (int i = 0; i < persisted.size(); i++) {
            TimedMessage timed = persisted.get(i);
            String data = MessageJsonSerializer.toJson(List.of(timed.message()));
            batchArgs.add(new Object[]{
                    IdWorker.getId(), conversationId, sessionIdStr, agentKey,
                    parentSessionId, parentToolCallId, userId, stateKey, startIndex + i, data,
                    timed.createdAt(), timed.createdAt()
            });
        }
        jdbcTemplate.batchUpdate(INSERT_SQL, batchArgs);
        log.debug("Appended {} messages: conversationId={}, agentKey={}, sessionId={}, stateKey={}, startIndex={}",
                persisted.size(), conversationId, agentKey, sessionId, stateKey, startIndex);
    }

    /**
     * 覆盖写（会话级滚动视图）：先删除 conversationId+agentKey+stateKey 下【全部】行（不区分 session_id），
     * 再以写入时的 sessionId 批量插入。用于 working_messages 等只关心"会话当前形态"的状态。
     *
     * <p>语义注意：state 行上的 session_id 表示"最后写入者"而非归属关系——同一会话下
     * 只有最后一次写入的 session 持有该状态，此前 session 的行已被清除。
     * 读取方（如 LoopMessageBuilder）必须按 conversationId 读取，不得按 session_id 过滤；
     * 需要逐 session 的原始历史请用 {@code original_messages}（append-only，逐 session 独立）。
     */
    public void replaceMessages(String conversationId, long sessionId, String userId,
                                String stateKey, List<Message> messages) {
        replaceMessages(conversationId, "master", sessionId, userId, stateKey, messages, null, null,
                LocalDateTime.now());
    }

    public void replaceMessages(String conversationId, String agentKey, long sessionId, String userId,
                                String stateKey, List<Message> messages,
                                String parentSessionId, String parentToolCallId,
                                LocalDateTime createdAt) {
        if (conversationId == null || agentKey == null || stateKey == null) {
            return;
        }
        ensureInitialized();
        jdbcTemplate.update(DELETE_BY_CONV_KEY_SQL, conversationId, agentKey, stateKey);
        List<TimedMessage> timed = new ArrayList<>(messages.size());
        for (Message message : messages) {
            timed.add(new TimedMessage(message, createdAt));
        }
        appendMessages(conversationId, agentKey, sessionId, userId, stateKey, timed,
                parentSessionId, parentToolCallId);
        log.debug("Replaced state: conversationId={}, agentKey={}, stateKey={}",
                conversationId, agentKey, stateKey);
    }

    /**
     * 追加单条 offload 消息到 offload_context 状态键。
     * state_data 格式：{"uuid":"...","message":[{...}]}
     * 用于保存各压缩层替换下来的原文，配合 context_reload 工具按需取回。
     */
    public void appendOffload(String conversationId, long sessionId, String userId,
                              String uuid, Message message) {
        if (message == null) {
            return;
        }
        appendOffloadMessages(conversationId, sessionId, userId, uuid, List.of(message));
    }

    public void appendOffloadMessages(String conversationId, long sessionId, String userId,
                                      String uuid, List<Message> messages) {
        appendOffloadMessages(conversationId, "master", sessionId, userId, uuid, messages);
    }

    public void appendOffloadMessages(String conversationId, String agentKey, long sessionId, String userId,
                                      String uuid, List<Message> messages) {
        if (conversationId == null || agentKey == null || uuid == null || messages == null || messages.isEmpty()) {
            return;
        }
        ensureInitialized();
        Integer maxIndex = jdbcTemplate.queryForObject(MAX_INDEX_SQL, Integer.class,
                conversationId, agentKey, "offload_context");
        int nextIndex = (maxIndex == null ? -1 : maxIndex) + 1;

        String data;
        try {
            data = objectMapper.writeValueAsString(Map.of(
                    "uuid", uuid,
                    "message", MessageJsonSerializer.toMaps(messages)
            ));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize offload payload", e);
        }
        jdbcTemplate.update(INSERT_SQL,
                IdWorker.getId(), conversationId, String.valueOf(sessionId), agentKey, null, null,
                userId, "offload_context", nextIndex, data, LocalDateTime.now(), LocalDateTime.now());
        log.debug("Offloaded messages: conversationId={}, agentKey={}, uuid={}, itemIndex={}, count={}",
                conversationId, agentKey, uuid, nextIndex, messages.size());
    }

    /**
     * 按 UUID 从 offload_context 取回原文。不存在返回空列表。
     */
    public List<Message> getOffloaded(String conversationId, String uuid) {
        return getOffloaded(conversationId, "master", uuid);
    }

    public List<Message> getOffloaded(String conversationId, String agentKey, String uuid) {
        if (conversationId == null || agentKey == null || uuid == null) {
            return List.of();
        }
        ensureInitialized();
        List<String> jsonList = jdbcTemplate.queryForList(
                SELECT_OFFLOAD_SQL, String.class, conversationId, agentKey);
        return findUuidInRows(jsonList, uuid);
    }

    /**
     * 仅按 UUID 全局取回原文（不限定 conversationId）。
     * 供 context_reload 工具使用：LLM 调用时只知道 uuid。
     * uuid 必须为标准 UUID 格式，避免 SQL 注入。
     */
    public List<Message> getOffloadedByUuid(String uuid) {
        if (uuid == null || !isStandardUuid(uuid)) {
            return List.of();
        }
        ensureInitialized();
        String pattern = "%\"uuid\":\"" + uuid + "\"%";
        List<String> jsonList = jdbcTemplate.queryForList(
                SELECT_OFFLOAD_BY_UUID_SQL, String.class, pattern);
        return findUuidInRows(jsonList, uuid);
    }

    private List<Message> findUuidInRows(List<String> jsonList, String uuid) {
        for (String json : jsonList) {
            if (json == null || json.isBlank()) continue;
            if (!json.contains("\"uuid\":\"" + uuid + "\"")) continue;
            try {
                Map<String, Object> row = objectMapper.readValue(json, new TypeReference<>() {});
                Object rawMessages = row.get("message");
                if (!(rawMessages instanceof List<?> list) || list.isEmpty()) {
                    continue;
                }
                String msgJson = objectMapper.writeValueAsString(list);
                List<Message> parsed = MessageJsonSerializer.fromJson(msgJson);
                if (!parsed.isEmpty()) {
                    return parsed;
                }
            } catch (Exception e) {
                log.warn("Failed to parse offloaded message uuid={}: {}", uuid, e.getMessage());
            }
        }
        return List.of();
    }

    private static boolean isStandardUuid(String uuid) {
        if (uuid.length() < 8 || uuid.length() > 80) return false;
        for (int i = 0; i < uuid.length(); i++) {
            char c = uuid.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '-')) {
                return false;
            }
        }
        return true;
    }
}
