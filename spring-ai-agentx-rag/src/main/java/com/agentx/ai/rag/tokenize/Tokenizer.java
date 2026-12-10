package com.agentx.ai.rag.tokenize;

import java.util.List;

/**
 * 分词器 SPI。
 *
 * <p>关键词索引的写入与查询共用同一个分词器实例，两侧词表一致才能保证字面命中。
 * 中文场景建议 {@link JiebaTokenizer}；纯英文/代码场景可用 {@link WhitespaceTokenizer}。
 *
 * @author bigchui
 */
public interface Tokenizer {

    /**
     * 把文本切分为词元，词元统一小写化，空文本返回空列表。
     */
    List<String> tokenize(String text);
}
