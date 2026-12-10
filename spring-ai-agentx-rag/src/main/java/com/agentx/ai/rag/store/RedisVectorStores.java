package com.agentx.ai.rag.store;

import com.agentx.ai.rag.common.MetadataKeys;
import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.redis.RedisVectorStore;
import redis.clients.jedis.JedisPooled;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * RedisVectorStore 工厂。
 *
 * Redis 的 metadata 平铺存储，只有建索引时注册的字段才能跟随检索结果返回 metadata。
 * 本工厂默认注册全部契约字段，调用方自定义 metadata 如需回读或过滤，通过 extraFields 追加注册。
 *
 * 建索引与检索走两个入口：{@link #create} 面向写入侧，索引不存在时创建；
 * {@link #connect} 面向检索侧，只连接已存在的索引，索引缺失直接报错，
 * 避免把建索引与文档回填压进检索请求。
 *
 * @author bigchui
 */
public final class RedisVectorStores {

    public static final String DEFAULT_INDEX_NAME = "agentx-rag-vector";
    public static final String DEFAULT_PREFIX = "agentx:rag:vector:";

    /**
     * 契约字段注册清单：按类型映射到 RediSearch 字段。
     * TAG 用于精确匹配，NUMERIC 用于数值过滤。
     */
    private static final RedisVectorStore.MetadataField[] CONTRACT_FIELDS = {
            // 父子检索链路
            RedisVectorStore.MetadataField.tag(MetadataKeys.DOCUMENT_ID),
            RedisVectorStore.MetadataField.tag(MetadataKeys.PARENT_CHUNK_ID),
            RedisVectorStore.MetadataField.tag(MetadataKeys.CHUNK_ROLE),
            RedisVectorStore.MetadataField.tag(MetadataKeys.CHUNK_GROUP_ID),
            // 溯源
            RedisVectorStore.MetadataField.tag(MetadataKeys.CHUNK_ID),
            RedisVectorStore.MetadataField.tag(MetadataKeys.FILE_NAME),
            RedisVectorStore.MetadataField.tag(MetadataKeys.CONTENT_TYPE),
            RedisVectorStore.MetadataField.tag(MetadataKeys.CREATED_AT),
            // 标题结构
            RedisVectorStore.MetadataField.tag(MetadataKeys.HEADING),
            RedisVectorStore.MetadataField.tag(MetadataKeys.HEADING_PATH),
            // 多模态标记
            RedisVectorStore.MetadataField.tag(MetadataKeys.IMG_URLS),
            RedisVectorStore.MetadataField.tag(MetadataKeys.OVERSIZED_IMG_REF),
            RedisVectorStore.MetadataField.tag(MetadataKeys.OVERSIZED_TABLE_REF),
            RedisVectorStore.MetadataField.tag(MetadataKeys.CONTAINS_IMG),
            RedisVectorStore.MetadataField.tag(MetadataKeys.CONTAINS_TABLE),
            // 数值字段
            RedisVectorStore.MetadataField.numeric(MetadataKeys.CHUNK_INDEX),
            RedisVectorStore.MetadataField.numeric(MetadataKeys.CHUNK_TOTAL),
            RedisVectorStore.MetadataField.numeric(MetadataKeys.SKIP_EMBEDDING),
            RedisVectorStore.MetadataField.numeric(MetadataKeys.HEADING_LEVEL),
            RedisVectorStore.MetadataField.numeric(MetadataKeys.TABLE_COUNT)
    };

    private RedisVectorStores() {
    }

    /**
     * 写入侧默认构建：契约字段全量注册，索引名 agentx-rag-vector，前缀 agentx:rag:vector:。
     */
    public static RedisVectorStore create(JedisPooled jedis, EmbeddingModel embeddingModel) {
        return create(jedis, embeddingModel, DEFAULT_INDEX_NAME, DEFAULT_PREFIX);
    }

    /**
     * 写入侧自定义索引名与前缀，契约字段仍然全量注册。
     */
    public static RedisVectorStore create(JedisPooled jedis, EmbeddingModel embeddingModel,
                                          String indexName, String prefix) {
        return build(jedis, embeddingModel, indexName, prefix, true, new RedisVectorStore.MetadataField[0]);
    }

    /**
     * 写入侧完整构建：契约字段 + 调用方追加的自定义字段。
     */
    public static RedisVectorStore create(JedisPooled jedis, EmbeddingModel embeddingModel,
                                          String indexName, String prefix,
                                          RedisVectorStore.MetadataField... extraFields) {
        return build(jedis, embeddingModel, indexName, prefix, true, extraFields);
    }

    /**
     * 检索侧默认连接：索引必须是写入侧已经建好的，缺失直接抛 {@link RagException}。
     */
    public static RedisVectorStore connect(JedisPooled jedis, EmbeddingModel embeddingModel) {
        return connect(jedis, embeddingModel, DEFAULT_INDEX_NAME, DEFAULT_PREFIX);
    }

    /**
     * 检索侧自定义索引名与前缀，契约字段仍然全量注册，不创建索引。
     */
    public static RedisVectorStore connect(JedisPooled jedis, EmbeddingModel embeddingModel,
                                           String indexName, String prefix) {
        return build(jedis, embeddingModel, indexName, prefix, false, new RedisVectorStore.MetadataField[0]);
    }

    /**
     * 检索侧完整连接：契约字段 + 调用方追加的自定义字段，不创建索引。
     */
    public static RedisVectorStore connect(JedisPooled jedis, EmbeddingModel embeddingModel,
                                           String indexName, String prefix,
                                           RedisVectorStore.MetadataField... extraFields) {
        return build(jedis, embeddingModel, indexName, prefix, false, extraFields);
    }

    private static RedisVectorStore build(JedisPooled jedis, EmbeddingModel embeddingModel,
                                          String indexName, String prefix, boolean createIfMissing,
                                          RedisVectorStore.MetadataField... extraFields) {
        Objects.requireNonNull(jedis, "jedis");
        Objects.requireNonNull(embeddingModel, "embeddingModel");
        // Spring AI 的 metadataFields() 是覆盖语义而非追加，必须合并后一次性传入
        List<RedisVectorStore.MetadataField> allFields =
                new ArrayList<>(List.of(CONTRACT_FIELDS));
        if (extraFields != null) {
            for (RedisVectorStore.MetadataField field : extraFields) {
                if (field != null) {
                    allFields.add(field);
                }
            }
        }
        RedisVectorStore vectorStore = RedisVectorStore.builder(jedis, embeddingModel)
                .indexName(indexName)
                .prefix(prefix)
                .metadataFields(allFields)
                .initializeSchema(createIfMissing)
                .build();
        if (createIfMissing) {
            try {
                vectorStore.afterPropertiesSet();
            } catch (Exception e) {
                throw new RagException(RagErrorCode.VECTOR_INDEX_INIT_FAILED,
                        "Redis 向量索引初始化失败: " + indexName, e);
            }
        } else if (!jedis.ftList().contains(indexName)) {
            throw new RagException(RagErrorCode.VECTOR_INDEX_INIT_FAILED,
                    "Redis 向量索引不存在: " + indexName + "，检索侧不建索引，请先完成写入侧建索引");
        }
        return vectorStore;
    }
}
