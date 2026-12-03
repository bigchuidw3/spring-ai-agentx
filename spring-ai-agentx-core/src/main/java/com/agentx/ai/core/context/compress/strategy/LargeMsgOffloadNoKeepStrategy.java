package com.agentx.ai.core.context.compress.strategy;

import com.agentx.ai.core.context.compress.CompressionContext;

/**
 * L3 大消息 offload（不保护 lastKeep）。
 * 扫描上界为「最新 UserMessage 之前」，即完整历史区：L2 受 lastKeep 保护只扫远端，
 * L3 放开保护覆盖整个历史区，两者构成渐进加压。当前任务区（最新 UserMessage 及之后）
 * 归 L4/L5 处理，本策略不越界。仅在 L2 未触发时执行（外层策略链顺序保证）。
 *
 * @author bigchui
 */
public class LargeMsgOffloadNoKeepStrategy extends AbstractLargeMsgOffloadStrategy {

    @Override
    protected int scanEnd(CompressionContext ctx) {
        int latestUser = ctx.latestUserMsgIndex();
        // 无 UserMessage 时不存在当前任务区，全部消息均视为历史区
        return latestUser < 0 ? ctx.messages().size() : latestUser;
    }

    @Override
    public String name() {
        return "L3-LargeMsgOffload-NoKeep";
    }
}
