package com.agentx.ai.rag.retrieve;

import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import org.springframework.ai.document.Document;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion 融合策略。
 *
 * <p>融合分数 = 各路 1/(k + 排名) 之和，k 默认 60。只看排名不算分数，
 * 天然回避 BM25 与余弦相似度量纲不可比的问题。
 *
 * @author bigchui
 */
public final class RrfFusionStrategy implements FusionStrategy {

    private static final int DEFAULT_RANK_CONSTANT = 60;

    private final int rankConstant;

    public RrfFusionStrategy() {
        this(DEFAULT_RANK_CONSTANT);
    }

    public RrfFusionStrategy(int rankConstant) {
        if (rankConstant <= 0) {
            throw new RagException(RagErrorCode.RETRIEVER_CONFIG_INVALID,
                    "rankConstant 必须大于 0: " + rankConstant);
        }
        this.rankConstant = rankConstant;
    }

    @Override
    public List<Document> fuse(List<List<Document>> rankings, int topK) {
        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, Document> documents = new LinkedHashMap<>();
        for (List<Document> ranking : rankings) {
            for (int i = 0; i < ranking.size(); i++) {
                Document document = ranking.get(i);
                if (document == null || document.getId() == null) {
                    continue;
                }
                scores.merge(document.getId(), 1.0 / (rankConstant + i + 1), Double::sum);
                documents.putIfAbsent(document.getId(), document);
            }
        }
        return scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(topK)
                .map(entry -> documents.get(entry.getKey()))
                .toList();
    }
}
