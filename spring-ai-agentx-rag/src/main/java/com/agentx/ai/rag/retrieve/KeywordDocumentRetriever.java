package com.agentx.ai.rag.retrieve;

import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import com.agentx.ai.rag.store.KeywordStore;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;
import java.util.Objects;

/**
 * 关键词检索器，把 KeywordStore 适配成 Spring AI 的 DocumentRetriever，
 * 使其可进入 HybridRetriever 的召回源列表。
 *
 * @author bigchui
 */
public final class KeywordDocumentRetriever implements DocumentRetriever {

    private final KeywordStore keywordStore;
    private final int topK;
    private final Filter.Expression filterExpression;

    public KeywordDocumentRetriever(KeywordStore keywordStore, int topK, Filter.Expression filterExpression) {
        this.keywordStore = Objects.requireNonNull(keywordStore, "keywordStore");
        if (topK <= 0) {
            throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID, "topK 必须大于 0: " + topK);
        }
        this.topK = topK;
        this.filterExpression = filterExpression;
    }

    @Override
    public List<Document> retrieve(Query query) {
        return keywordStore.search(query.text(), topK, filterExpression);
    }
}
