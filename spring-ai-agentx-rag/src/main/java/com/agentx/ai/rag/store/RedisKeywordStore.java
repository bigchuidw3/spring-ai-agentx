package com.agentx.ai.rag.store;

import com.agentx.ai.rag.common.MetadataKeys;
import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import com.agentx.ai.rag.tokenize.Tokenizer;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.Filter;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.search.FTCreateParams;
import redis.clients.jedis.search.FTSearchParams;
import redis.clients.jedis.search.IndexDataType;
import redis.clients.jedis.search.SearchResult;
import redis.clients.jedis.search.schemafields.SchemaField;
import redis.clients.jedis.search.schemafields.TagField;
import redis.clients.jedis.search.schemafields.TextField;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 基于 RediSearch 的关键词索引存储。
 *
 * <p>每个子块存为一个 Hash：content 是分词后的可检索文本（TEXT 字段），
 * text 是原文，metadata 整包 JSON 随结果回读；契约字段默认注册为 TAG 过滤字段，
 * 调用方自定义过滤字段通过 extraTagFields 追加。
 *
 * <p>filterExpression 支持 eq / ne / in / nin / and / or，数值比较与 not 不支持，
 * 需要数值过滤的场景由向量检索路径承担。
 *
 * <p>构造器面向写入侧，索引不存在时创建；静态 {@link #connect} 面向检索侧，只连已有索引，
 * 索引缺失直接报错，避免把建索引与整体回填压进检索请求。
 *
 * @author bigchui
 */
public final class RedisKeywordStore implements KeywordStore {

    public static final String DEFAULT_INDEX_NAME = "agentx-rag-keyword";
    public static final String DEFAULT_PREFIX = "agentx:rag:keyword:";

    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_TEXT = "text";
    private static final String FIELD_METADATA = "metadata";

    /**
     * 文档级 chunkId 集合键前缀，支撑按 documentId 级联删除。
     * 必须避开索引 prefix，否则 SET 键会落入索引扫描范围。
     */
    private static final String DOC_INDEX_KEY_PREFIX = "agentx:rag:keyword-doc-index:";

    /**
     * 默认注册为 TAG 过滤字段的契约字段。
     */
    private static final List<String> CONTRACT_TAG_FIELDS = List.of(
            MetadataKeys.DOCUMENT_ID,
            MetadataKeys.CHUNK_ID,
            MetadataKeys.PARENT_CHUNK_ID,
            MetadataKeys.CHUNK_ROLE,
            MetadataKeys.CHUNK_GROUP_ID,
            MetadataKeys.FILE_NAME,
            MetadataKeys.CONTENT_TYPE,
            MetadataKeys.CREATED_AT,
            MetadataKeys.HEADING,
            MetadataKeys.HEADING_PATH);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final JedisPooled jedis;
    private final Tokenizer tokenizer;
    private final String indexName;
    private final String prefix;
    private final Set<String> tagFields;

    public RedisKeywordStore(JedisPooled jedis, Tokenizer tokenizer) {
        this(jedis, tokenizer, DEFAULT_INDEX_NAME, DEFAULT_PREFIX);
    }

    public RedisKeywordStore(JedisPooled jedis, Tokenizer tokenizer,
                             String indexName, String prefix, String... extraTagFields) {
        this(jedis, tokenizer, indexName, prefix, true, extraTagFields);
    }

    /**
     * 检索侧默认连接：索引必须是写入侧已经建好的，缺失直接抛 {@link RagException}。
     */
    public static RedisKeywordStore connect(JedisPooled jedis, Tokenizer tokenizer) {
        return connect(jedis, tokenizer, DEFAULT_INDEX_NAME, DEFAULT_PREFIX);
    }

    /**
     * 检索侧自定义索引名与前缀，不创建索引。
     */
    public static RedisKeywordStore connect(JedisPooled jedis, Tokenizer tokenizer,
                                            String indexName, String prefix, String... extraTagFields) {
        return new RedisKeywordStore(jedis, tokenizer, indexName, prefix, false, extraTagFields);
    }

    private RedisKeywordStore(JedisPooled jedis, Tokenizer tokenizer, String indexName, String prefix,
                              boolean createIfMissing, String... extraTagFields) {
        this.jedis = Objects.requireNonNull(jedis, "jedis");
        this.tokenizer = Objects.requireNonNull(tokenizer, "tokenizer");
        this.indexName = Objects.requireNonNull(indexName, "indexName");
        this.prefix = Objects.requireNonNull(prefix, "prefix");
        java.util.Set<String> fields = new java.util.LinkedHashSet<>(CONTRACT_TAG_FIELDS);
        if (extraTagFields != null) {
            for (String field : extraTagFields) {
                if (field != null && !field.isBlank()) {
                    fields.add(field.trim());
                }
            }
        }
        this.tagFields = fields;
        if (createIfMissing) {
            ensureIndex();
        } else if (!jedis.ftList().contains(indexName)) {
            throw new RagException(RagErrorCode.KEYWORD_INIT_FAILED,
                    "Redis 关键词索引不存在: " + indexName + "，检索侧不建索引，请先完成写入侧建索引");
        }
    }

    @Override
    public void save(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        for (Document doc : documents) {
            if (doc == null || doc.getId() == null) {
                continue;
            }
            jedis.hset(key(doc.getId()), toHashFields(doc));
            String documentId = asString(doc.getMetadata().get(MetadataKeys.DOCUMENT_ID));
            if (documentId != null) {
                jedis.sadd(docIndexKey(documentId), doc.getId());
            }
        }
    }

    @Override
    public void deleteByDocumentId(String documentId) {
        if (documentId == null) {
            return;
        }
        String docIndexKey = docIndexKey(documentId);
        Set<String> chunkIds = jedis.smembers(docIndexKey);
        if (chunkIds != null && !chunkIds.isEmpty()) {
            jedis.del(chunkIds.stream().map(this::key).toArray(String[]::new));
        }
        jedis.del(docIndexKey);
    }

    @Override
    public List<Document> search(String query, int topK, Filter.Expression filterExpression) {
        String search = buildSearchQuery(query, filterExpression);
        if (search == null) {
            return List.of();
        }
        SearchResult result = jedis.ftSearch(indexName, search,
                FTSearchParams.searchParams().limit(0, topK).dialect(2));
        List<Document> documents = new ArrayList<>();
        for (redis.clients.jedis.search.Document hit : result.getDocuments()) {
            Document document = fromHashFields(hit);
            if (document != null) {
                documents.add(document);
            }
        }
        return documents;
    }

    private String buildSearchQuery(String query, Filter.Expression filterExpression) {
        List<String> clauses = new ArrayList<>();
        String terms = termQuery(query);
        if (terms != null) {
            clauses.add(terms);
        }
        String filter = toRediSearch(filterExpression);
        if (filter != null) {
            clauses.add(filter);
        }
        if (clauses.isEmpty()) {
            return null;
        }
        // RediSearch 多子句之间空格即交集（AND）
        return String.join(" ", clauses);
    }

    /**
     * 词元并集查询，词元加引号避免 -、@ 等字符被当查询语法解析。
     */
    private String termQuery(String query) {
        List<String> tokens = tokenizer.tokenize(query);
        if (tokens.isEmpty()) {
            return null;
        }
        StringBuilder builder = new StringBuilder();
        for (String token : tokens) {
            if (!builder.isEmpty()) {
                builder.append('|');
            }
            builder.append('"').append(escapePhrase(token)).append('"');
        }
        return builder.toString();
    }

    private void ensureIndex() {
        try {
            List<SchemaField> fields = new ArrayList<>();
            fields.add(TextField.of(FIELD_CONTENT));
            for (String field : tagFields) {
                fields.add(TagField.of(field));
            }
            jedis.ftCreate(indexName,
                    FTCreateParams.createParams().on(IndexDataType.HASH).prefix(prefix),
                    fields);
        } catch (Exception e) {
            if (isIndexExists(e)) {
                return;
            }
            throw new RagException(RagErrorCode.KEYWORD_INIT_FAILED, "关键词索引初始化失败: " + indexName, e);
        }
    }

    private static boolean isIndexExists(Exception e) {
        String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return message.contains("already exists");
    }

    private Map<String, String> toHashFields(Document doc) {
        Map<String, String> fields = new HashMap<>();
        List<String> tokens = tokenizer.tokenize(doc.getText());
        fields.put(FIELD_CONTENT, String.join(" ", tokens));
        fields.put(FIELD_TEXT, doc.getText());
        fields.put(FIELD_METADATA, toJson(doc.getMetadata()));
        for (String field : tagFields) {
            Object value = doc.getMetadata().get(field);
            if (value != null) {
                fields.put(field, String.valueOf(value));
            }
        }
        return fields;
    }

    private Document fromHashFields(redis.clients.jedis.search.Document hit) {
        String text = hit.getString(FIELD_TEXT);
        if (text == null) {
            return null;
        }
        String metadataJson = hit.getString(FIELD_METADATA);
        Map<String, Object> metadata = metadataJson == null
                ? new LinkedHashMap<>()
                : fromJson(metadataJson);
        return Document.builder()
                .id(hit.getId().substring(prefix.length()))
                .text(text)
                .metadata(metadata)
                .build();
    }

    /**
     * Spring AI 过滤表达式 → RediSearch TAG 过滤语法。
     */
    private String toRediSearch(Filter.Expression expression) {
        if (expression == null) {
            return null;
        }
        return switch (expression.type()) {
            case EQ -> tagClause(expression, "");
            case NE -> tagClause(expression, "-");
            case IN -> tagClause(expression, "");
            case NIN -> tagClause(expression, "-");
            case AND -> "(" + toRediSearch((Filter.Expression) expression.left())
                    + " " + toRediSearch((Filter.Expression) expression.right()) + ")";
            case OR -> "(" + toRediSearch((Filter.Expression) expression.left())
                    + "|" + toRediSearch((Filter.Expression) expression.right()) + ")";
            default -> throw new RagException(RagErrorCode.RETRIEVE_FAILED,
                    "关键词检索不支持该过滤操作符: " + expression.type());
        };
    }

    private String tagClause(Filter.Expression expression, String negative) {
        String field;
        List<Object> values;
        if (expression.type() == Filter.ExpressionType.EQ || expression.type() == Filter.ExpressionType.NE) {
            field = ((Filter.Key) expression.left()).key();
            values = List.of(((Filter.Value) expression.right()).value());
        } else {
            field = ((Filter.Key) expression.left()).key();
            values = ((Filter.Value) expression.right()).value() instanceof List<?> list
                    ? List.copyOf(list)
                    : List.of(((Filter.Value) expression.right()).value());
        }
        if (!tagFields.contains(field)) {
            throw new RagException(RagErrorCode.RETRIEVE_FAILED,
                    "过滤字段未在关键词索引注册，请通过 extraTagFields 声明: " + field);
        }
        String tagSet = values.stream()
                .map(value -> escapeTag(String.valueOf(value)))
                .reduce((a, b) -> a + "|" + b)
                .orElse("");
        return negative + "@" + field + ":{" + tagSet + "}";
    }

    /**
     * TAG 值转义：非字母数字下划线的字符全部反斜杠转义。
     */
    private static String escapeTag(String value) {
        return value.replaceAll("([^\\p{L}\\p{N}_])", "\\\\$1");
    }

    private static String escapePhrase(String token) {
        return token.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String key(String chunkId) {
        return prefix + chunkId;
    }

    private static String docIndexKey(String documentId) {
        return DOC_INDEX_KEY_PREFIX + documentId;
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static String toJson(Map<String, Object> metadata) {
        try {
            return MAPPER.writeValueAsString(metadata);
        } catch (Exception e) {
            throw new RagException(RagErrorCode.STORE_WRITE_FAILED, "子块 metadata 序列化失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fromJson(String json) {
        try {
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new RagException(RagErrorCode.STORE_READ_FAILED, "子块 metadata 反序列化失败", e);
        }
    }
}
