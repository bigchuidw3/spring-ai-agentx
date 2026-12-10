package com.agentx.ai.samples.rag;

import com.agentx.ai.core.agent.ReactAgent;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.model.ThinkingMode;
import com.agentx.ai.rag.asset.MinioDocumentAssetStore;
import com.agentx.ai.rag.common.DocumentIdGenerator;
import com.agentx.ai.rag.parser.markdown.MarkdownDocumentParser;
import com.agentx.ai.rag.pipeline.DefaultRagPipeline;
import com.agentx.ai.rag.pipeline.RagPipeline;
import com.agentx.ai.rag.pipeline.RagRetrievalTool;
import com.agentx.ai.rag.reader.LocalDocumentReader;
import com.agentx.ai.rag.reader.RawDocument;
import com.agentx.ai.rag.retrieve.EnhancedRetriever;
import com.agentx.ai.rag.retrieve.reranker.HttpReranker;
import com.agentx.ai.rag.splitter.HeadingSplitter;
import com.agentx.ai.rag.store.RagDocumentStore;
import com.agentx.ai.rag.store.RedisDocumentStore;
import com.agentx.ai.rag.store.RedisKeywordStore;
import com.agentx.ai.rag.store.RedisVectorStores;
import com.agentx.ai.rag.tokenize.JiebaTokenizer;
import com.agentx.ai.samples.TestConfig;
import io.minio.MinioClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.redis.RedisVectorStore;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * RAG 混合检索完整链路测试（Redis 向量库 + Redis 关键词索引）：
 * Markdown 解析 → 父子分块 → 持久化（向量 + 父块 + 关键词倒排）→ 混合检索问答。
 *
 * <p>md 原文整体作为文本块保留，本地图片引用（相对路径按 md 所在目录解析）提取为图片块，
 * 落地 MinIO 资产并生成图片语义描述。图片引用若为远程 URL 则保持原样，不下载。
 *
 * <p>与 RagRedisRetrieveTest 的差别只在三处：JiebaTokenizer 注册自定义术语、
 * RagDocumentStore 多配 keywordStore、EnhancedRetriever 多配 keywordStore。
 *
 * @author bigchui
 */
public class RagRedisHybridRetrieveTest {

    private static final Path DEFAULT_SAMPLE_FILE = Path.of(System.getProperty("user.home"),
            "Downloads", "Claude Code Agent Skills 使用指南", "Claude Code Agent Skills 使用指南.md");

    private static final String REDIS_HOST = "127.0.0.1";
    private static final int REDIS_PORT = 6379;
    private static final String REDIS_PASSWORD = "123456";

    private static final String MINIO_ENDPOINT = "http://127.0.0.1:9000";
    private static final String MINIO_ACCESS_KEY = "minioadmin";
    private static final String MINIO_SECRET_KEY = "minioadmin";
    private static final String MINIO_BUCKET = "rag-assets";

    private static final String DOC_TYPE = "docType";
    private static final String DOC_TYPE_VALUE = "demo";

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));

        Path sampleFile = args.length > 0 ? Path.of(args[0]) : DEFAULT_SAMPLE_FILE;

        int testNumber = 2;
        if (testNumber == 1) {
            indexDocuments(sampleFile);
        } else {
            retrieve(sampleFile);
        }
        System.exit(0);
    }

    /**
     * 建索引：解析 → 父子分块 → 持久化（子块进向量库与关键词索引，父块进父块库）。
     */
    static void indexDocuments(Path sampleFile) throws Exception {
        TestConfig.printTestHeader("RAG Redis Hybrid Index");

        RawDocument rawDocument = new LocalDocumentReader(sampleFile).read();
        List<Document> sourceDocuments = MarkdownDocumentParser.builder()
                .enableImageUnderstanding(true)
                .assetStore(new MinioDocumentAssetStore(createMinioClient(), MINIO_BUCKET, MINIO_ENDPOINT))
                .imageChatModel(TestConfig.createMultimodalChatModel())
                .imageWorkers(4)
                .build()
                .parseToDocuments(rawDocument);
        System.out.printf("解析完成：可分块文本块 %d 个%n", sourceDocuments.size());

        List<Document> chunks = HeadingSplitter.builder()
                .maxHeadingLevel(2).chunkSize(600).overlap(80)
                .enableParentChild(true).build()
                .split(sourceDocuments);
        System.out.printf("分块完成：共 %d 个块%n", chunks.size());

        JedisPooled jedis = createJedis();
        // 写入侧：索引不存在则创建
        VectorStore vectorStore = RedisVectorStores.create(jedis, TestConfig.createEmbeddingModel(),
                RedisVectorStores.DEFAULT_INDEX_NAME, RedisVectorStores.DEFAULT_PREFIX,
                RedisVectorStore.MetadataField.tag(DOC_TYPE));
        RedisKeywordStore keywordStore = new RedisKeywordStore(jedis, hybridTokenizer(),
                RedisKeywordStore.DEFAULT_INDEX_NAME, RedisKeywordStore.DEFAULT_PREFIX, DOC_TYPE);
        RagDocumentStore documentStore = RagDocumentStore.builder()
                .vectorStore(vectorStore)
                .documentStore(new RedisDocumentStore(createStringRedisTemplate()))
                .keywordStore(keywordStore)
                .build();
        documentStore.index(DocumentIdGenerator.getDocId(rawDocument.content()), chunks,
                Map.of(DOC_TYPE, DOC_TYPE_VALUE));
        System.out.printf("持久化完成%n%n");
    }

    /**
     * 混合检索问答：向量 + 关键词双路召回 RRF 融合，再父子回查、精排。
     */
    static void retrieve(Path sampleFile) throws Exception {
        TestConfig.printTestHeader("RAG Redis Hybrid Retrieve");

        JedisPooled jedis = createJedis();
        // 检索侧：只连已有索引，缺失直接报错，不在检索请求里建索引
        VectorStore vectorStore = RedisVectorStores.connect(jedis, TestConfig.createEmbeddingModel(),
                RedisVectorStores.DEFAULT_INDEX_NAME, RedisVectorStores.DEFAULT_PREFIX,
                RedisVectorStore.MetadataField.tag(DOC_TYPE));
        RedisKeywordStore keywordStore = RedisKeywordStore.connect(jedis, hybridTokenizer(),
                RedisKeywordStore.DEFAULT_INDEX_NAME, RedisKeywordStore.DEFAULT_PREFIX, DOC_TYPE);

        ChatModel queryChatModel = TestConfig.createChatModel();
        FilterExpressionBuilder fb = new FilterExpressionBuilder();
        Filter.Expression filter = fb.eq(DOC_TYPE, DOC_TYPE_VALUE).build();

        RagPipeline pipeline = DefaultRagPipeline.builder()
                .documentRetriever(EnhancedRetriever.builder()
                        .vectorStore(vectorStore)
                        .documentStore(new RedisDocumentStore(createStringRedisTemplate()))
                        .keywordStore(keywordStore)
                        .topK(10)
                        .recallTopK(15)
                        .filterExpression(filter)
                        .enableParentChild(true)
                        .build())
                .reranker(new HttpReranker(
                        "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank",
                        TestConfig.secret("dashscope.api.key"), "qwen3.7-text-rerank", 5,
                        HttpReranker.RequestFormat.DASHSCOPE))
                .build();

        ReactAgent agent = ReactAgent.builder()
                .chatModel(TestConfig.createDeepSeekV4ChatModel())
                .thinkingMode(ThinkingMode.REASONING_CONTENT)
                .tools(RagRetrievalTool.of(pipeline))
                .instructions("""
                        你是一个文档知识助手。基于检索到的文档内容回答用户问题。
                        回答要求：
                        1. 使用标准的 Markdown 格式输出
                        2. 如果文档内容包含图片引用（形如 ![](url)），用标准 Markdown 图片语法原样渲染，输出图文并茂的内容
                        3. 如果检索结果不足以回答问题，说明信息不足，不要编造，委婉告知用户没有检索到相关内容即可
                        4. 当用户问题不明确，或者与检索出的结果存在冲突、或者匹配上多个不同的说明的时候，请主动像用户提问，要求输入明确的问题。
                        """)
                .build();

        String question = "如何验证claude code是否安装成功";
        System.out.println("Q: " + question);
        agent.streamForResult(question, RunnableParams.empty())
                .doOnNext(TestConfig::printEvent)
                .doOnError(e -> System.err.println("Stream Error: " + e.getMessage()))
                .blockLast();
    }

    /**
     * 混合检索分词器：业务术语注册进词典，整词保留不被切碎，写入与查询共用同一实例。
     */
    private static JiebaTokenizer hybridTokenizer() {
        return JiebaTokenizer.builder()
                .terms("TraceAudit", "Skill")
                .build();
    }

    private static JedisPooled createJedis() {
        DefaultJedisClientConfig jedisConfig = DefaultJedisClientConfig.builder()
                .password(REDIS_PASSWORD)
                .connectionTimeoutMillis(10000)
                .socketTimeoutMillis(30000)
                .build();
        return new JedisPooled(new HostAndPort(REDIS_HOST, REDIS_PORT), jedisConfig);
    }

    private static StringRedisTemplate createStringRedisTemplate() {
        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration(REDIS_HOST, REDIS_PORT);
        redisConfig.setPassword(RedisPassword.of(REDIS_PASSWORD));
        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory(redisConfig);
        connectionFactory.afterPropertiesSet();
        return new StringRedisTemplate(connectionFactory);
    }

    private static MinioClient createMinioClient() {
        return MinioClient.builder()
                .endpoint(MINIO_ENDPOINT)
                .credentials(MINIO_ACCESS_KEY, MINIO_SECRET_KEY)
                .build();
    }
}
