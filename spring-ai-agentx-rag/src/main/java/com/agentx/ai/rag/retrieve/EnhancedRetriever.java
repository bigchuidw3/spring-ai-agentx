package com.agentx.ai.rag.retrieve;

import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import com.agentx.ai.rag.store.DocumentStore;
import com.agentx.ai.rag.store.KeywordStore;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;
import java.util.Objects;

/**
 * 增强检索器。
 *
 * 统一封装向量检索、关键词检索与父子召回：配置 keywordStore 即启用混合检索，
 * 两路召回在子块层融合（默认 RRF），命中子块按 parentChunkId 回查父块。
 * 调用方无需自行组装 HybridRetriever。
 *
 * <p>混合检索遵循漏斗形召回：各路先召回 recallTopK（默认 topK 的 3 倍），
 * 融合后再截断到 topK，扩大融合时的候选池。
 *
 * @author bigchui
 */
public final class EnhancedRetriever implements DocumentRetriever {

    private static final int DEFAULT_RECALL_MULTIPLIER = 3;

    private final DocumentRetriever delegate;

    private EnhancedRetriever(Builder builder) {
        int recallTopK = builder.keywordStore != null
                ? (builder.recallTopK > 0 ? builder.recallTopK : builder.topK * DEFAULT_RECALL_MULTIPLIER)
                : builder.topK;

        VectorStoreDocumentRetriever.Builder vectorBuilder = VectorStoreDocumentRetriever.builder()
                .vectorStore(builder.vectorStore)
                .topK(recallTopK);
        if (builder.similarityThreshold != null) {
            vectorBuilder.similarityThreshold(builder.similarityThreshold);
        }
        if (builder.filterExpression != null) {
            vectorBuilder.filterExpression(builder.filterExpression);
        }

        VectorStoreDocumentRetriever vectorRetriever = vectorBuilder.build();
        DocumentRetriever base = vectorRetriever;
        if (builder.keywordStore != null) {
            KeywordDocumentRetriever keywordRetriever =
                    new KeywordDocumentRetriever(builder.keywordStore, recallTopK, builder.filterExpression);
            FusionStrategy fusionStrategy = builder.fusionStrategy != null
                    ? builder.fusionStrategy
                    : new RrfFusionStrategy();
            base = new HybridRetriever(List.of(vectorRetriever, keywordRetriever), fusionStrategy, builder.topK);
        }
        if (builder.enableParentChild) {
            this.delegate = new ParentChildDocumentRetriever(base, builder.documentStore);
        } else {
            this.delegate = base;
        }
    }

    @Override
    public List<Document> retrieve(Query query) {
        return delegate.retrieve(query);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private VectorStore vectorStore;
        private DocumentStore documentStore;
        private KeywordStore keywordStore;
        private FusionStrategy fusionStrategy;
        private int topK = 5;
        private int recallTopK;
        private Double similarityThreshold;
        private Filter.Expression filterExpression;
        private boolean enableParentChild;

        public Builder vectorStore(VectorStore vectorStore) {
            this.vectorStore = vectorStore;
            return this;
        }

        public Builder documentStore(DocumentStore documentStore) {
            this.documentStore = documentStore;
            return this;
        }

        /**
         * 配置后启用混合检索：向量召回 + 关键词召回在子块层融合。
         */
        public Builder keywordStore(KeywordStore keywordStore) {
            this.keywordStore = keywordStore;
            return this;
        }

        /**
         * 融合策略，默认 RRF。需搭配 keywordStore 使用。
         */
        public Builder fusionStrategy(FusionStrategy fusionStrategy) {
            this.fusionStrategy = fusionStrategy;
            return this;
        }

        public Builder topK(int topK) {
            this.topK = topK;
            return this;
        }

        /**
         * 混合检索时每路的召回量，须不小于 topK；不传默认 topK 的 3 倍。
         * 纯向量检索不受此参数影响。
         */
        public Builder recallTopK(int recallTopK) {
            this.recallTopK = recallTopK;
            return this;
        }

        public Builder similarityThreshold(Double similarityThreshold) {
            this.similarityThreshold = similarityThreshold;
            return this;
        }

        public Builder filterExpression(Filter.Expression filterExpression) {
            this.filterExpression = filterExpression;
            return this;
        }

        /**
         * 开启父子召回：命中子块后回查父块完整小节。需同时配置 documentStore。
         */
        public Builder enableParentChild(boolean enableParentChild) {
            this.enableParentChild = enableParentChild;
            return this;
        }

        public EnhancedRetriever build() {
            Objects.requireNonNull(vectorStore, "vectorStore 为必填项");
            if (topK <= 0) {
                throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID,
                        "topK 必须大于 0: " + topK);
            }
            if (enableParentChild && documentStore == null) {
                throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID,
                        "开启父子召回时 documentStore 为必填项");
            }
            if (fusionStrategy != null && keywordStore == null) {
                throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID,
                        "fusionStrategy 需搭配 keywordStore 使用");
            }
            if (keywordStore != null && recallTopK > 0 && recallTopK < topK) {
                throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID,
                        "recallTopK 不能小于 topK: " + recallTopK + " < " + topK);
            }
            return new EnhancedRetriever(this);
        }
    }
}
