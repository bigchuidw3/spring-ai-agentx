package com.agentx.ai.rag.retrieve;

import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 混合检索器。
 *
 * <p>串行执行多个召回源（向量、关键词等），把各路排名交给融合策略合并去重。
 * 融合发生在召回层，输出仍是普通 Document 列表，可继续被父子回查装饰。
 *
 * @author bigchui
 */
public final class HybridRetriever implements DocumentRetriever {

    private final List<DocumentRetriever> retrievers;
    private final FusionStrategy fusionStrategy;
    private final int topK;

    public HybridRetriever(List<DocumentRetriever> retrievers, FusionStrategy fusionStrategy, int topK) {
        Objects.requireNonNull(retrievers, "retrievers");
        Objects.requireNonNull(fusionStrategy, "fusionStrategy");
        if (retrievers.isEmpty()) {
            throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID, "至少需要一个召回源");
        }
        if (topK <= 0) {
            throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID, "topK 必须大于 0: " + topK);
        }
        this.retrievers = List.copyOf(retrievers);
        this.fusionStrategy = fusionStrategy;
        this.topK = topK;
    }

    @Override
    public List<Document> retrieve(Query query) {
        List<List<Document>> rankings = new ArrayList<>();
        for (DocumentRetriever retriever : retrievers) {
            List<Document> documents = retriever.retrieve(query);
            if (documents != null && !documents.isEmpty()) {
                rankings.add(documents);
            }
        }
        if (rankings.isEmpty()) {
            return List.of();
        }
        // 只有一路召回时无需融合，但仍按 topK 截断，保持与融合路径一致的输出规模
        if (rankings.size() == 1) {
            List<Document> documents = rankings.get(0);
            return documents.size() > topK
                    ? List.copyOf(documents.subList(0, topK))
                    : documents;
        }
        return fusionStrategy.fuse(rankings, topK);
    }
}
