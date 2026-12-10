package com.agentx.ai.rag.store;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;

/**
 * 关键词倒排索引存储 SPI，与向量库构成混合检索的两路召回。
 *
 * <p>实现类自行选择分词方式，写入与查询必须共用同一份词典，两侧分词一致才有字面命中。
 * 典型实现：Redis（RediSearch）、内存（测试/样例）。检索时 filterExpression
 * 只支持实现方索引里注册过的字段。
 *
 * @author bigchui
 */
public interface KeywordStore {

    /**
     * 保存子块并建立倒排索引，chunkId 作为唯一键。
     */
    void save(List<Document> documents);

    /**
     * 按 documentId 删除该文档下的所有倒排数据。
     */
    void deleteByDocumentId(String documentId);

    /**
     * 关键词检索，按相关度降序返回，最多 topK 条。
     */
    List<Document> search(String query, int topK, Filter.Expression filterExpression);
}
