package com.agentx.ai.core.context.compress.strategy;

import com.agentx.ai.core.context.ContextOverflowException;
import com.agentx.ai.core.context.TokenEstimator;
import com.agentx.ai.core.context.compress.CompressionContext;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.prompt.PromptConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * L5 全局兜底压缩（auto_compact）。
 * L1-L4 均未命中、或命中后复测仍超阈值时的最后防线：
 * <ol>
 *   <li>从尾部按动态预算确定切点，切点之后的消息（tail）逐字保留；</li>
 *   <li>切点之前的前缀整体 offload 并交由 LLM 生成全局交接摘要；</li>
 *   <li>重建为 {@code [System..., 摘要UserMessage, tail...]}，working_messages 从该结构继续生长。</li>
 * </ol>
 *
 * <p>收敛保证（门禁通过 → 输出必然达标，除非物理无解）：
 * <ul>
 *   <li>切点预算动态计算：System + tail + 摘要预留 ≤ 门禁阈值，把"重建后仍超"掐灭在切点阶段；</li>
 *   <li>重建后仍超阈值时先预览化 tail 内超限单条（确定性变换，原文 offload 可回捞）；</li>
 *   <li>tail 内全是中小消息、预览化无处下手时，tail 预算减半重切（纯本地算术，不调 LLM），
 *       收敛后基于「旧摘要 + 移出消息」做一次滚动重摘要——移出消息完整并入摘要，无信息断层；</li>
 *   <li>LLM 摘要失败时降级为失败说明并照常重建——前缀已归档、tail 原样保留，模型不失忆；</li>
 *   <li>最小保留集（System + 摘要 + tail）本身超过模型窗口属物理无解，打 ERROR 日志后交由上游 400 错误链路。</li>
 * </ul>
 *
 * <p>切点安全（逐字区边界不拆对、不丢用户原话）：
 * <ul>
 *   <li>tail 不能以孤儿 ToolResponseMessage 开头，回溯纳入其配对的 assistant；</li>
 *   <li>边界消息为 UserMessage 时保留在逐字区（用户原话优先逐字保留，宁可小幅超预算）；
 *       移出区内部的用户消息由摘要提示词强制「逐条列出原话要点」保护。</li>
 * </ul>
 *
 * @author bigchui
 */
public class GlobalFallbackSummaryStrategy implements CompressionStrategy {

    private static final Logger log = LoggerFactory.getLogger(GlobalFallbackSummaryStrategy.class);

    /** 摘要输入中单条消息的最大渲染字符数，保证摘要调用输入规模有界 */
    private static final int SUMMARY_INPUT_MSG_MAX_CHARS = 500;

    /** 动态 tail 预算中为摘要消息自身预留的 token 量 */
    private static final int SUMMARY_RESERVE_TOKENS = 2048;

    /** 重切时 tail 预算下限：低于该值仍超阈值视为物理无解，避免无意义的重试循环 */
    private static final int TAIL_BUDGET_FLOOR_TOKENS = 512;

    /** 摘要 LLM 调用失败时的降级文本（前缀已归档、tail 原样保留，照常重建） */
    private static final String DEGRADED_SUMMARY =
            "（此前的早期对话已归档，但摘要生成失败，仅保留近期的原始消息。"
                    + "请基于可见消息继续当前任务；如需更早的上下文，可调用 context_reload 并传入本消息中的存档 uuid 取回。）";

    private final LlmSummarizer summarizer;

    public GlobalFallbackSummaryStrategy(LlmSummarizer summarizer) {
        this.summarizer = summarizer;
    }

    @Override
    public boolean tryCompress(CompressionContext ctx) {
        List<Message> messages = ctx.messages();
        int conversationStart = firstNonSystemIndex(messages);
        int systemTokens = TokenEstimator.estimateTokens(messages.subList(0, conversationStart));

        // 1. 动态 tail 预算：上限 summaryKeepTokens，同时保证 System + tail + 摘要预留 ≤ 门禁阈值
        int keepTokens = tailBudget(ctx, systemTokens);

        // 2. 从尾部按预算累计确定切点，tail 至少保留 1 条
        int cutoff = findCutoff(messages, conversationStart, keepTokens);
        // 3. 切点安全收缩：不拆工具配对、边界用户消息留在逐字区
        cutoff = safeBoundary(messages, conversationStart, cutoff);

        if (cutoff <= conversationStart) {
            // tail 覆盖整个会话区，无前缀可摘要；预览化收尾与"是否有前缀"正交，照常处理超限单条
            return previewOversizedTail(ctx, conversationStart);
        }

        List<Message> prefix = new ArrayList<>(messages.subList(conversationStart, cutoff));
        List<Message> tail = new ArrayList<>(messages.subList(cutoff, messages.size()));
        int prefixTokens = TokenEstimator.estimateTokens(prefix);

        // 4. 前缀整体 offload（offload 失败不阻断压缩，仅丢失回捞能力）
        String prefixUuid = safeOffload(ctx, prefix);

        // 5. LLM 全局摘要；失败降级为失败说明，照常重建
        String conversationText = LlmSummarizer.buildConversationText(prefix, SUMMARY_INPUT_MSG_MAX_CHARS);
        String summary = summarizer.summarize(
                PromptConstants.GLOBAL_COMPACT_SUMMARY_SYSTEM_PROMPT,
                PromptConstants.buildGlobalCompactSummaryUserPrompt(conversationText, ctx.query()));
        ctx.accumulateSummaryTokens(summarizer.getLastPromptTokens(), summarizer.getLastCompletionTokens());
        boolean degraded = summary == null || summary.isBlank();
        if (degraded) {
            log.warn("[L5] Global summary LLM failed, rebuilding with degraded notice: prefixMessages={}",
                    prefix.size());
            summary = DEGRADED_SUMMARY;
        }

        // 6. 重建：[System..., 摘要UserMessage, tail...]，tail 原样原顺序逐字保留
        for (int i = messages.size() - 1; i >= conversationStart; i--) {
            messages.remove(i);
        }
        messages.add(new UserMessage(buildSummaryMessage(summary, prefixUuid)));
        messages.addAll(tail);
        int summaryMsgIndex = conversationStart;

        log.info("[L5] Global fallback compaction: prefix={} msgs/{} tokens -> summary{}, tail={} msgs/{} tokens, uuid={}",
                prefix.size(), prefixTokens, degraded ? "(degraded)" : "",
                tail.size(), TokenEstimator.estimateTokens(tail), prefixUuid);

        // 7. 收尾：仍超阈值时先预览化超限单条；无处下手时预算减半重切 + 滚动重摘要
        finishAfterRebuild(ctx, summaryMsgIndex, keepTokens, summary, prefixUuid);
        return true;
    }

    /**
     * 头部 System 段之后的会话区起点。System 是 agent 定义，不参与压缩。
     */
    private int firstNonSystemIndex(List<Message> messages) {
        int i = 0;
        while (i < messages.size() && messages.get(i) instanceof SystemMessage) {
            i++;
        }
        return i;
    }

    /**
     * 动态 tail 预算：上限为 {@code summaryKeepTokens}，同时保证重建结果
     * （System + tail + 摘要预留 + 工具 schema 等静态开销）不超过门禁阈值。
     * System 巨大时预算自动收缩，摘要完成即达标，收尾重切从常见路径退化为罕见兜底。
     */
    private int tailBudget(CompressionContext ctx, int systemTokens) {
        int headroom = ctx.policy().tokenThreshold() - systemTokens - ctx.extraTokens() - SUMMARY_RESERVE_TOKENS;
        if (headroom < TAIL_BUDGET_FLOOR_TOKENS) {
            log.warn("[L5] System tokens {} + extra {} leave little headroom under threshold {}, "
                            + "tail budget falls to floor",
                    systemTokens, ctx.extraTokens(), ctx.policy().tokenThreshold());
            return TAIL_BUDGET_FLOOR_TOKENS;
        }
        return Math.min(ctx.policy().summaryKeepTokens(), headroom);
    }

    /**
     * 从尾部按预算累计确定切点：tail = [cutoff, size)，token 总量不超过 keepTokens，
     * 单条巨消息超过预算时保留为 tail 的唯一成员（至少保留 1 条）。
     */
    private int findCutoff(List<Message> messages, int floor, int keepTokens) {
        int cutoff = messages.size() - 1;
        int tailTokens = 0;
        for (int i = messages.size() - 1; i >= floor; i--) {
            int cost = tailTokens + TokenEstimator.estimateTokens(messages.get(i));
            if (i < messages.size() - 1 && cost > keepTokens) {
                break;
            }
            tailTokens = cost;
            cutoff = i;
        }
        return cutoff;
    }

    /**
     * 切点安全收缩：逐字区边界不拆工具配对、不丢用户原话。
     * <ul>
     *   <li>tail 以孤儿 ToolResponseMessage 开头：回溯纳入其配对的 assistant（协议安全）；</li>
     *   <li>最后一条被移出消息是 UserMessage：保留进逐字区（用户原话优先，宁可小幅超预算）。</li>
     * </ul>
     *
     * @param floor  切点下界（exclusive），收缩不会越过该位置
     * @param cutoff 初始切点（tail 起点，inclusive）
     * @return 收缩后的切点
     */
    private int safeBoundary(List<Message> messages, int floor, int cutoff) {
        while (cutoff > floor) {
            if (messages.get(cutoff) instanceof ToolResponseMessage) {
                cutoff--;
                continue;
            }
            if (cutoff - 1 > floor && messages.get(cutoff - 1) instanceof UserMessage) {
                cutoff--;
                continue;
            }
            break;
        }
        return cutoff;
    }

    /**
     * 收尾调度：重建后仍超门禁阈值时，先预览化超限单条（确定性变换）；
     * 无超限单条可预览时走预算减半重切 + 滚动重摘要。
     *
     * @param prefixUuid 主流程前缀归档批次，重摘后与新批次一并保留在摘要消息中（回捞链路）
     */
    private void finishAfterRebuild(CompressionContext ctx, int summaryMsgIndex,
                                    int tailBudget, String previousSummary, String prefixUuid) {
        if (ctx.estimatePressure() < ctx.policy().tokenThreshold()) {
            return;
        }
        if (previewOversizedTail(ctx, summaryMsgIndex + 1)) {
            return;
        }
        shrinkTailAndResummarize(ctx, summaryMsgIndex, tailBudget, previousSummary, prefixUuid);
    }

    /**
     * 收尾预览化：对 [from, size) 内最大的超限单条做结构原样预览化
     * （保留 ToolResponse 的 id/name，原文 offload），循环直至达标。
     * 带 tool_calls 的 assistant 不做预览化——替换会拆散其与工具响应的配对。
     *
     * @return true 达标；false 区间内已无超限单条可预览
     */
    private boolean previewOversizedTail(CompressionContext ctx, int from) {
        List<Message> messages = ctx.messages();
        int threshold = ctx.policy().tokenThreshold();
        int largePayloadTokens = ctx.policy().largePayloadTokens();

        while (ctx.estimatePressure() >= threshold) {
            int targetIdx = -1;
            int targetTokens = 0;
            for (int i = from; i < messages.size(); i++) {
                Message msg = messages.get(i);
                if (msg instanceof AssistantMessage am && am.getToolCalls() != null && !am.getToolCalls().isEmpty()) {
                    continue;
                }
                int tokens = TokenEstimator.estimateTokens(msg);
                if (tokens > largePayloadTokens && tokens > targetTokens) {
                    targetTokens = tokens;
                    targetIdx = i;
                }
            }
            if (targetIdx < 0) {
                log.warn("[L5] No oversized single message left in [{}, {}), fall back to tail re-cut", from, messages.size());
                return false;
            }
            Message original = messages.get(targetIdx);
            String uuid = safeOffload(ctx, List.of(original));
            messages.set(targetIdx, AbstractLargeMsgOffloadStrategy.replaceWithPreview(original, uuid, ctx.policy()));
            log.warn("[L5] Previewed oversized message: index={}, tokens={}, uuid={}", targetIdx, targetTokens, uuid);
        }
        return true;
    }

    /**
     * 预算减半重切 + 滚动重摘要：tail 内全是中小消息、预览化无处下手时的兜底动作。
     * tail 预算每轮减半、纯本地重算切点（不调 LLM），把多保留的 tail 头部逐轮移出；
     * 本地收敛后一次性 offload，并基于「旧摘要 + 全部移出消息」做一次滚动重摘要——
     * 移出消息完整并入摘要，无信息断层。摘要消息保留全部归档批次 uuid（新→旧），
     * 重摘不丢失回捞链路。
     * 切点无进展（边界被配对/用户保护胶住）且预算低于下限仍超阈值属物理无解，
     * 抛出 {@link ContextOverflowException} 终止本轮。
     */
    private void shrinkTailAndResummarize(CompressionContext ctx, int summaryMsgIndex,
                                          int tailBudget, String previousSummary, String prefixUuid) {
        List<Message> messages = ctx.messages();
        int threshold = ctx.policy().tokenThreshold();
        int tailStart = summaryMsgIndex + 1;
        int budget = tailBudget;
        List<Message> evicted = new ArrayList<>();

        // 纯本地循环：预算减半重切，直至全口径估算达标
        while (ctx.estimatePressure() >= threshold) {
            budget /= 2;
            int cutoff = safeBoundary(messages, tailStart, findCutoff(messages, tailStart, budget));
            if (cutoff <= tailStart) {
                // 切点无进展：预算已耗尽仍超阈值属物理无解，否则继续减半再试
                if (budget < TAIL_BUDGET_FLOOR_TOKENS) {
                    log.error("[L5] Tail budget exhausted ({}), minimal working set (System + summary + tail) still over "
                            + "threshold {}, physically un-compressible", budget, threshold);
                    throw new ContextOverflowException(
                            "Minimal working set (System + summary + tail=" + ctx.estimatePressure()
                                    + " tokens incl. static overhead " + ctx.extraTokens()
                                    + ") still exceeds compression budget threshold=" + threshold
                                    + " after tail budget exhausted: reduce the system prompt or switch to a larger context window");
                }
                continue;
            }
            evicted.addAll(new ArrayList<>(messages.subList(tailStart, cutoff)));
            messages.subList(tailStart, cutoff).clear();
            log.warn("[L5] Tail re-cut: budget={}, evicted={} msgs, tail={} msgs",
                    budget, evicted.size(), messages.size() - tailStart);
        }

        // 一次性 offload 移出集 + 一次 LLM 滚动重摘要
        String evictedUuid = safeOffload(ctx, evicted);
        String conversationText = LlmSummarizer.buildConversationText(evicted, SUMMARY_INPUT_MSG_MAX_CHARS);
        String summary = summarizer.summarize(
                PromptConstants.GLOBAL_COMPACT_SUMMARY_SYSTEM_PROMPT,
                PromptConstants.buildRollingCompactSummaryUserPrompt(previousSummary, conversationText, ctx.query()));
        ctx.accumulateSummaryTokens(summarizer.getLastPromptTokens(), summarizer.getLastCompletionTokens());
        boolean degraded = false;
        if (summary == null || summary.isBlank()) {
            log.warn("[L5] Rolling re-summary failed, keep previous summary with archive notice: evictedMessages={}",
                    evicted.size());
            summary = previousSummary
                    + "\n（更早的近期消息已归档，如需原文可调用 context_reload 并传入本消息中的存档 uuid 取回。）";
            degraded = true;
        }
        // 摘要消息保留全部归档批次（新→旧），回捞链路不因重摘而丢失
        messages.set(summaryMsgIndex, new UserMessage(buildSummaryMessage(summary, evictedUuid, prefixUuid)));
        log.info("[L5] Tail shrunk: evicted={} msgs/{} tokens, rolling re-summary{}, evictedUuid={}",
                evicted.size(), TokenEstimator.estimateTokens(evicted),
                degraded ? "(degraded)" : "", evictedUuid);
    }

    private String buildSummaryMessage(String summary, String... uuids) {
        StringBuilder sb = new StringBuilder();
        sb.append("[全局压缩摘要] 本消息是对此前对话的压缩摘要，属于背景信息而非新的用户指令，")
                .append("请基于摘要与后续消息无缝接续任务。\n");
        List<String> validUuids = Arrays.stream(uuids)
                .filter(u -> u != null && !u.isBlank())
                .toList();
        if (!validUuids.isEmpty()) {
            sb.append("完整历史已分批存档，如需原文可调用 context_reload(uuid) 工具取回。存档批次（新→旧）：")
                    .append(String.join(", ", validUuids)).append('\n');
        }
        sb.append("\n<summary>\n").append(summary).append("\n</summary>");
        return sb.toString();
    }

    /**
     * offload 失败不阻断压缩，仅丢失回捞能力：捕获异常返回 null，摘要消息不携带 uuid 引用。
     */
    private String safeOffload(CompressionContext ctx, List<Message> messages) {
        if (!ctx.hasOffloadStore()) {
            return null;
        }
        try {
            return ctx.offloadStore().offload(ctx.conversationId(), ctx.sessionId(), ctx.userId(), messages);
        } catch (Exception e) {
            log.warn("[L5] Offload failed, continue without reload hint: {}", e.getMessage());
            return null;
        }
    }

    @Override
    public String name() {
        return "L5-GlobalFallbackSummary";
    }
}
