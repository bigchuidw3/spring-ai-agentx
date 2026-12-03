package com.agentx.ai.core.context.compress.strategy;

import com.agentx.ai.core.context.compress.CompressionContext;

/**
 * L4 当前任务区大消息 offload（不调 LLM）。
 * 与 L2/L3 共用 {@link AbstractLargeMsgOffloadStrategy} 骨架，扫描区为当前任务区：
 * 最新 UserMessage 之后的所有消息。单条 > largePayloadTokens 的消息替换为
 * 预览 + offload 引用，原文可经 context_reload 工具取回。
 *
 * <p>语义浓缩不在此层做：可逆预览优先（业界共识：原始内容 > 压缩 > 摘要），
 * 需要语义摘要的旧账统一交 L5 全局兜底。
 *
 * @author bigchui
 */
public class CurrentRoundLargeMsgStrategy extends AbstractLargeMsgOffloadStrategy {

    @Override
    protected int scanStart(CompressionContext ctx) {
        int userIdx = ctx.latestUserMsgIndex();
        // 无 UserMessage 时不存在当前任务区：返回 size 形成空区间，本层跳过
        return userIdx < 0 ? ctx.messages().size() : userIdx + 1;
    }

    @Override
    protected int scanEnd(CompressionContext ctx) {
        return ctx.messages().size();
    }

    @Override
    public String name() {
        return "L4-CurrentRoundLargeMsg";
    }
}
