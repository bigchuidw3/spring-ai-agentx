package com.agentx.ai.samples.rag;

import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.util.Map;

/**
 * Redis 向量索引诊断：核对索引定义、各前缀 key 数量与文档内容，
 * 用于定位「索引已建但检索为空」「自定义 metadata 未落库」一类问题。
 *
 * @author bigchui
 */
public class RedisIndexDiagnose {

    private static final String REDIS_HOST = "127.0.0.1";
    private static final int REDIS_PORT = 6379;
    private static final String REDIS_PASSWORD = "123456";
    private static final String INDEX_NAME = "agentx-rag-vector";

    public static void main(String[] args) {
        JedisPooled jedis = new JedisPooled(
                new HostAndPort(REDIS_HOST, REDIS_PORT),
                DefaultJedisClientConfig.builder()
                        .password(REDIS_PASSWORD)
                        .connectionTimeoutMillis(10000)
                        .socketTimeoutMillis(10000)
                        .build());

        try {
            diagnose(jedis);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    private static void diagnose(JedisPooled jedis) {
        System.out.println("========== 1. 索引列表 ==========");
        System.out.println("FT._LIST -> " + jedis.ftList());

        System.out.printf("%n========== 2. 索引定义 ==========%n");
        try {
            Map<String, Object> info = jedis.ftInfo(INDEX_NAME);
            System.out.println("index_definition = " + info.get("index_definition"));
            System.out.println("num_docs = " + info.get("num_docs"));
            System.out.println("attributes = " + info.get("attributes"));
        } catch (Exception e) {
            System.out.printf("FT.INFO 失败: %s%n", e.getMessage());
        }

        System.out.printf("%n========== 3. key 数量 ==========%n");
        long vectorKeys = countKeys(jedis, "agentx:rag:vector:*");
        long keywordKeys = countKeys(jedis, "agentx:rag:keyword:*");
        long parentKeys = countKeys(jedis, "agentx:rag:document:*");
        long parentIndexKeys = countKeys(jedis, "agentx:rag:document:index:*");
        System.out.printf("向量 key   : %d%n", vectorKeys);
        System.out.printf("关键词 key : %d%n", keywordKeys);
        System.out.printf("父块 key   : %d 个父块 + %d 个文档索引集合%n",
                parentKeys - parentIndexKeys, parentIndexKeys);

        System.out.printf("%n========== 4. 向量文档样例 ==========%n");
        ScanParams scanParams = new ScanParams().match("agentx:rag:vector:*").count(5);
        ScanResult<String> scan = jedis.scan(ScanParams.SCAN_POINTER_START, scanParams);
        if (scan.getResult().isEmpty()) {
            System.out.println("没有找到 agentx:rag:vector:* 的 key，数据未写入或前缀不一致");
            return;
        }
        String firstKey = scan.getResult().get(0);
        String json = String.valueOf(jedis.jsonGet(firstKey));
        System.out.println("key = " + firstKey);
        System.out.println("JSON 长度 = " + json.length());
        System.out.println("含 docType 字段: " + json.contains("docType"));
        System.out.println("JSON 片段 = " + json.substring(0, Math.min(300, json.length())));
    }

    private static long countKeys(JedisPooled jedis, String pattern) {
        long count = 0;
        String cursor = ScanParams.SCAN_POINTER_START;
        ScanParams params = new ScanParams().match(pattern).count(200);
        do {
            ScanResult<String> result = jedis.scan(cursor, params);
            cursor = result.getCursor();
            count += result.getResult().size();
        } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
        return count;
    }
}
