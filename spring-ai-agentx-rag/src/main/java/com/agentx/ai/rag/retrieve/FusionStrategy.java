package com.agentx.ai.rag.retrieve;

import org.springframework.ai.document.Document;

import java.util.List;

/**
 * 多路召回融合策略 SPI。
 *
 * <p>输入各召回源的排名列表，输出融合去重后的文档列表。默认实现
 * {@link RrfFusionStrategy} 只依赖排名不比较分数，适配分数量纲不同的召回源；
 * 新融合算法（加权分数等）实现本接口即可接入。
 *
 * @author bigchui
 */
public interface FusionStrategy {

    /**
     * 融合各路排名，按相关度降序返回，最多 topK 条。
     */
    List<Document> fuse(List<List<Document>> rankings, int topK);
}
