package com.agentx.ai.samples.v1_2;

import com.agentx.ai.core.context.ContextCompactor;
import com.agentx.ai.core.context.ContextOverflowException;
import com.agentx.ai.core.context.ContextPolicy;
import com.agentx.ai.core.context.ContextPressure;
import com.agentx.ai.core.context.TokenEstimator;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.context.compress.strategy.CurrentRoundLargeMsgStrategy;
import com.agentx.ai.core.context.compress.strategy.GlobalFallbackSummaryStrategy;
import com.agentx.ai.core.context.compress.strategy.HistoricalToolListStrategy;
import com.agentx.ai.core.context.compress.strategy.LargeMsgOffloadNoKeepStrategy;
import com.agentx.ai.core.context.compress.strategy.LargeMsgOffloadWithKeepStrategy;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 上下文压缩收敛性整体测试（v1.2 五层链）。
 * <p>
 * 验证核心不变式：<b>门禁触发后，压缩链输出必然低于阈值（物理无解场景除外）</b>，
 * 并逐场景覆盖历史上易透传的消息形态（纯 QA 长历史、中件堆积、System 巨大、
 * tail 配对回溯、预算减半重切、摘要失败降级、新会话超长单条等）。
 * <p>
 * 不依赖数据库与真实 LLM：OffloadStore 用内存实现，ChatModel 用桩实现
 * （成功模式返回固定摘要、失败模式抛异常，走降级路径）。
 * <p>
 * 运行方式：直接执行 {@link #main(String[])}，全部场景通过输出 PASS，任一失败进程退出码非 0。
 *
 * @author bigchui
 */
public class CompressionConvergenceTest {

    private static final String CONV_ID = "conv-convergence-test";

    public static void main(String[] args) {
        int failed = 0;
        failed += run("S1 纯QA长历史（无工具、无大件，仅 L5 可救）", CompressionConvergenceTest::s1PureQaHistory);
        failed += run("S2 中件工具堆积（配对穿插，L1-L4 均无抓手）", CompressionConvergenceTest::s2MidSizeToolPileup);
        failed += run("S3 System 巨大（tail 罩住会话区，动态预算+预览收尾）", CompressionConvergenceTest::s3HugeSystem);
        failed += run("S4 tail 配对回溯拉爆（大工具结果被预览化收尾）", CompressionConvergenceTest::s4PairPullbackPreview);
        failed += run("S5 tail 全中小消息（预算减半重切+滚动重摘要）", CompressionConvergenceTest::s5TailRecutRollingSummary);
        failed += run("S6 摘要 LLM 失败（降级重建，模型不失忆）", CompressionConvergenceTest::s6SummaryFailureDegraded);
        failed += run("S7 门禁不触发（小上下文原样放行）", CompressionConvergenceTest::s7GateNotTriggered);
        failed += run("S8 新会话超长 user 消息（物理无解，直接报错）", CompressionConvergenceTest::s8HugeSingleUser);
        failed += run("S9 强制压缩（绕过门禁的 compactForced 入口）", CompressionConvergenceTest::s9ForcedCompact);
        failed += run("S10 全链混合（L1 工具清单化 + L5 接力）", CompressionConvergenceTest::s10FullChainMix);
        failed += run("S11 System 段超预算（物理无解，直接报错）", CompressionConvergenceTest::s11HugeSystemOverflow);
        failed += run("S12 全口径压力（工具 schema 计入门禁 + usage 校准）", CompressionConvergenceTest::s12SchemaOverheadAndCalibration);

        System.out.println("\n========================================");
        if (failed == 0) {
            System.out.println("全部 12 个场景 PASS：门禁触发 → 输出必然达标；物理无解 → 明确报错，无漏网之鱼");
        } else {
            System.out.println(failed + " 个场景 FAILED，详见上方日志");
            System.exit(1);
        }
    }

    // ==================== 场景 ====================

    /**
     * S1：纯 QA 长历史。无工具段、无单条大消息，L1-L4 全部空手，只有 L5 全局切点能救。
     * 旧责任链版本此处会原样透传——本场景即"漏网之鱼"的回归验证。
     */
    static void s1PureQaHistory() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        for (int i = 0; i < 40; i++) {
            messages.add(user(150));
            messages.add(assistant(150));
        }
        requireGate("S1", policy, messages);
        ContextCompactor compactor = compactor(policy, stubModel(false), new InMemoryOffloadStore());
        compact(compactor, messages);

        assertConverged("S1", policy, messages);
        assertSummaryAt("S1", messages, 1);
        assertPairingIntegrity("S1", messages);
    }

    /**
     * S2：中件工具堆积。工具响应约 1200 token（低于 2000 大件阈值），且 assistant 文本穿插
     * 使连续工具段凑不满 L1 的最小条数——L1-L4 全部空手，L5 收敛；
     * 切点落在工具响应上时验证配对安全回溯。
     */
    static void s2MidSizeToolPileup() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        messages.add(user(100));
        for (int i = 0; i < 10; i++) {
            messages.add(assistantToolCall("tc-" + i));
            messages.add(toolResp("tc-" + i, 1000));
            messages.add(assistant(150));
        }
        requireGate("S2", policy, messages);
        ContextCompactor compactor = compactor(policy, stubModel(false), new InMemoryOffloadStore());
        compact(compactor, messages);

        assertConverged("S2", policy, messages);
        assertPairingIntegrity("S2", messages);
        assertTailNotOrphan("S2", messages);
    }

    /**
     * S3：System 巨大，tail 预算动态收缩到下限后罩住整个会话区（无前缀可摘要）。
     * L5 不跳过：无前缀也照常预览化超限单条（超长 user 文档），收敛达标。
     */
    static void s3HugeSystem() {
        ContextPolicy policy = policyOf(10_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(4000));
        messages.add(user(100));
        messages.add(assistant(100));
        String doc = text(2500);
        messages.add(user(doc));
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        requireGate("S3", policy, messages);
        ContextCompactor compactor = compactor(policy, stubModel(false), store);
        compact(compactor, messages);

        assertConverged("S3", policy, messages);
        Message last = messages.get(messages.size() - 1);
        if (!(last.getText().contains("已 offload"))) {
            fail("S3", "超长 user 文档未被预览化，仍为原文");
        }
        if (store.size() < 1) {
            fail("S3", "预览化的文档原文未进仓库");
        }
    }

    /**
     * S4：tail 因配对回溯被拉爆（切点落在工具响应上，回溯把大工具结果整组拉进 tail），
     * 重建后仍超阈值，收尾预览化 tail 内超限工具响应收敛。
     */
    static void s4PairPullbackPreview() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(9500));
        messages.add(user(100));
        for (int i = 0; i < 2; i++) {
            messages.add(assistantToolCall("big-tc-" + i));
            messages.add(toolResp("big-tc-" + i, 2000));
        }
        messages.add(user(100));
        messages.add(assistant(100));
        requireGate("S4", policy, messages);
        ContextCompactor compactor = compactor(policy, stubModel(false), new InMemoryOffloadStore());
        compact(compactor, messages);

        assertConverged("S4", policy, messages);
        assertPairingIntegrity("S4", messages);
        assertTailNotOrphan("S4", messages);
    }

    /**
     * S5：重建后 tail 全是中小消息（无超限单条可预览）——预算减半重切（纯本地）收敛，
     * 并触发一次滚动重摘要（桩模型按调用计数返回"摘要#N"，验证第 2 次调用确实发生）。
     */
    static void s5TailRecutRollingSummary() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(11350));
        messages.add(user(100));
        for (int i = 0; i < 3; i++) {
            messages.add(assistantToolCall("mid-tc-" + i));
            messages.add(toolResp("mid-tc-" + i, 700));
            messages.add(assistant(150));
        }
        messages.add(user(100));
        messages.add(assistant(100));
        StubChatModel model = stubModel(false);
        requireGate("S5", policy, messages);
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        ContextCompactor compactor = compactor(policy, model, store);
        compact(compactor, messages);

        assertConverged("S5", policy, messages);
        assertPairingIntegrity("S5", messages);
        assertSummaryAt("S5", messages, 1);
        if (model.calls() < 2) {
            fail("S5", "滚动重摘要未发生，摘要调用次数=" + model.calls());
        }
        Message summaryMsg = messages.get(1);
        if (!summaryMsg.getText().contains("摘要#2")) {
            fail("S5", "摘要消息未包含滚动重摘要产物（摘要#2）");
        }
        // 回捞链路：prefix 批次与重切批次（共 2 批）的 uuid 都必须保留在摘要消息中，
        // 重摘不得丢失旧批次的回捞引用
        if (store.size() != 2) {
            fail("S5", "归档批次应为 2（prefix + 重切移出），实际=" + store.size());
        }
        for (String uuid : store.all().keySet()) {
            if (!summaryMsg.getText().contains(uuid)) {
                fail("S5", "摘要消息丢失归档批次 uuid=" + uuid + "，回捞链路断裂");
            }
        }
    }

    /**
     * S6：摘要 LLM 调用失败。L5 降级为失败说明并照常重建——prefix 已归档、tail 原样保留，
     * 模型不失忆，且输出仍收敛达标。
     */
    static void s6SummaryFailureDegraded() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        for (int i = 0; i < 40; i++) {
            messages.add(user(150));
            messages.add(assistant(150));
        }
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        requireGate("S6", policy, messages);
        ContextCompactor compactor = compactor(policy, stubModel(true), store);
        compact(compactor, messages);

        assertConverged("S6", policy, messages);
        Message summaryMsg = messages.get(1);
        if (!summaryMsg.getText().contains("摘要生成失败")) {
            fail("S6", "降级说明未写入摘要消息");
        }
        if (store.size() < 1) {
            fail("S6", "降级路径下前缀未归档，原文丢失");
        }
    }

    /**
     * S7：小上下文未达门禁，压缩链不得触碰消息（每轮免费检查、不压缩即放行）。
     */
    static void s7GateNotTriggered() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        for (int i = 0; i < 6; i++) {
            messages.add(user(100));
            messages.add(assistant(100));
        }
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        ContextCompactor compactor = compactor(policy, stubModel(false), store);
        List<Message> snapshot = new ArrayList<>(messages);
        compact(compactor, messages);

        if (messages.size() != snapshot.size()) {
            fail("S7", "未达门禁却被压缩：消息数 " + snapshot.size() + " -> " + messages.size());
        }
        if (TokenEstimator.estimateTokens(messages) != TokenEstimator.estimateTokens(snapshot)) {
            fail("S7", "未达门禁却被压缩：token 发生变化");
        }
        if (store.size() != 0) {
            fail("S7", "未达门禁却发生 offload");
        }
    }

    /**
     * S8：新会话仅 System + 超长 user 文档。单条用户消息本身达到门禁预算——
     * 预览化会遮蔽用户的真实请求（模型只能看到 200 字预览，reload 取回又立刻爆窗），
     * 属物理无解：直接抛 {@link ContextOverflowException}，不静默压缩、不静默透传。
     */
    static void s8HugeSingleUser() {
        ContextPolicy policy = policyOf(10_000);
        String doc = text(9000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        messages.add(user(doc));
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        ContextCompactor compactor = compactor(policy, stubModel(false), store);
        try {
            compact(compactor, messages);
            fail("S8", "超长 user 消息应直接抛 ContextOverflowException，而非假装压缩");
        } catch (ContextOverflowException expected) {
            System.out.println("  [S8] 物理无解报错: " + expected.getMessage());
        }
        if (store.size() != 0) {
            fail("S8", "物理无解场景不应产生 offload");
        }
        Message last = messages.get(messages.size() - 1);
        if (!doc.equals(last.getText())) {
            fail("S8", "物理无解场景不应修改消息列表");
        }
    }

    /**
     * S9：强制压缩入口 compactForced 绕过外层门禁——门禁未触发、但存在可压缩前缀的上下文
     * 也会被压缩（供 400 超限错误重试前调用，把错误信号转化为强制压缩触发器）。
     */
    static void s9ForcedCompact() {
        ContextPolicy policy = policyOf(20_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        for (int i = 0; i < 14; i++) {
            messages.add(user(200));
            messages.add(assistant(200));
        }
        if (TokenEstimator.estimateTokens(messages) >= policy.tokenThreshold()) {
            fail("S9", "测试前置条件不成立：S9 应为门禁未触发的上下文");
        }
        int before = TokenEstimator.estimateTokens(messages);
        ContextCompactor compactor = compactor(policy, stubModel(false), new InMemoryOffloadStore());
        compactor.compactForced(messages, "测试查询", CONV_ID, 1L, "user", 1, null, null);

        int after = TokenEstimator.estimateTokens(messages);
        if (after >= before) {
            fail("S9", "compactForced 未产生压缩效果: " + before + " -> " + after);
        }
        assertSummaryAt("S9", messages, 1);
        assertPairingIntegrity("S9", messages);
    }

    /**
     * S10：全链混合。历史区存在连续 8 条工具消息（≥6 条且 ≥5000 token）触发 L1 清单化，
     * 压缩后仍超阈值，链继续走到 L5 接力收敛——验证渐进加压语义。
     */
    static void s10FullChainMix() {
        ContextPolicy policy = ContextPolicy.builder()
                .contextWindowTokens(20_000)
                .lastKeep(10)
                .build();
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        messages.add(user(100));
        for (int i = 0; i < 4; i++) {
            messages.add(assistantToolCall("seg-tc-" + i));
            messages.add(toolResp("seg-tc-" + i, 1300));
        }
        for (int i = 0; i < 38; i++) {
            messages.add(user(150));
            messages.add(assistant(150));
        }
        messages.add(user(100));
        messages.add(assistant(100));
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        requireGate("S10", policy, messages);
        ContextCompactor compactor = compactor(policy, stubModel(false), store);
        compact(compactor, messages);

        assertConverged("S10", policy, messages);
        assertPairingIntegrity("S10", messages);
        boolean l1SegmentOffloaded = store.all().values().stream().anyMatch(batch -> batch.size() == 8);
        if (!l1SegmentOffloaded) {
            fail("S10", "L1 工具段未整体归档（应存在 8 条消息的 offload 批次）");
        }
    }


    /**
     * S11：System 段本身达到门禁预算。agent 定义过大属配置问题，压缩链无法收敛：
     * 直接抛 {@link ContextOverflowException}，提示精简提示词或更换更大窗口的模型。
     */
    static void s11HugeSystemOverflow() {
        ContextPolicy policy = policyOf(10_000);
        List<Message> messages = new ArrayList<>();
        messages.add(sys(6000));
        messages.add(user(50));
        InMemoryOffloadStore store = new InMemoryOffloadStore();
        ContextCompactor compactor = compactor(policy, stubModel(false), store);
        try {
            compact(compactor, messages);
            fail("S11", "System 段超预算应直接抛 ContextOverflowException");
        } catch (ContextOverflowException expected) {
            System.out.println("  [S11] 物理无解报错: " + expected.getMessage());
        }
        if (store.size() != 0) {
            fail("S11", "物理无解场景不应产生 offload");
        }
    }

    /**
     * S12：全口径压力估算。LLM 实际收到的 prompt = 消息 + 工具 schema + 模板 token：
     * <ul>
     *   <li>消息估算低于门禁、叠加 schema 静态开销后超门禁 → 压缩必须触发（只数消息会漏触发）；</li>
     *   <li>真实 usage.prompt_tokens 回灌校准 → 残余低估偏差被吸收，后续估算自动抬高。</li>
     * </ul>
     */
    static void s12SchemaOverheadAndCalibration() {
        ContextPolicy policy = policyOf(20_000);
        // 消息估算 ≈ 12.5K < 门禁 14K：纯消息口径不触发
        List<Message> messages = new ArrayList<>();
        messages.add(sys(300));
        for (int i = 0; i < 32; i++) {
            messages.add(user(150));
            messages.add(assistant(150));
        }
        if (TokenEstimator.estimateTokens(messages) >= policy.tokenThreshold()) {
            fail("S12", "测试前置条件不成立：消息估算应低于门禁阈值");
        }

        ContextPressure pressure = new ContextPressure(() -> 3000);
        ContextCompactor compactor = compactor(policy, stubModel(false), new InMemoryOffloadStore(), pressure);
        int msgOnlyBefore = TokenEstimator.estimateTokens(messages);
        compact(compactor, messages);

        // schema 计入门禁后触发压缩，且收敛判断同为全口径
        if (messages.stream().noneMatch(m -> m.getText() != null && m.getText().contains("[全局压缩摘要]"))) {
            fail("S12", "叠加 schema 开销后压缩未触发（门禁只数消息，漏估固定开销）");
        }
        int after = pressure.estimate(messages);
        if (after >= policy.tokenThreshold()) {
            fail("S12", "全口径收敛不变式被破坏：pressure=" + after + " ≥ 阈值=" + policy.tokenThreshold());
        }
        System.out.printf("  [S12] schema 开销计入门禁: 压缩前消息估算 %d < 阈值 %d，全口径 %d 触发压缩后收敛为 %d%n",
                msgOnlyBefore, policy.tokenThreshold(),
                msgOnlyBefore + 3000, after);

        // usage 校准：真实 prompt_tokens 覆盖全部组成部分，残余低估被吸收为偏差
        int beforeCalibration = pressure.extraTokens();
        pressure.calibrate(messages, after + 12_000);
        if (pressure.extraTokens() <= beforeCalibration) {
            fail("S12", "usage 校准未生效：偏差未上升");
        }
        // 校准后即使消息很少，全口径估算也被抬高到门禁之上（下一轮门禁据此提前触发）
        List<Message> tiny = List.of(sys(300), user(100));
        if (pressure.estimate(tiny) < policy.tokenThreshold()) {
            fail("S12", "校准后的全口径估算未反映真实压力");
        }
        System.out.printf("  [S12] usage 校准: extraTokens %d -> %d，微小会话全口径估算 %d ≥ 阈值 %d%n",
                beforeCalibration, pressure.extraTokens(),
                pressure.estimate(tiny), policy.tokenThreshold());

        // 思考链计入估算：思考模型把 reasoning_content 随 assistant 历史回传 API，属真实请求压力
        Message plain = new AssistantMessage("回答");
        Message withReasoning = AssistantMessage.builder().content("回答")
                .properties(Map.of("reasoningContent", text(1000))).build();
        if (TokenEstimator.estimateTokens(withReasoning) <= TokenEstimator.estimateTokens(plain)) {
            fail("S12", "思考链未计入 token 估算（reasoning_content 回传 API 但被漏算，门禁会逐轮低估）");
        }
        System.out.printf("  [S12] 思考链计入: 含 reasoning 消息估算 %d > 纯文本 %d%n",
                TokenEstimator.estimateTokens(withReasoning), TokenEstimator.estimateTokens(plain));
    }

    // ==================== 组装与执行 ====================

    private static ContextPolicy policyOf(int contextWindowTokens) {
        return ContextPolicy.builder().contextWindowTokens(contextWindowTokens).build();
    }

    private static ContextCompactor compactor(ContextPolicy policy, ChatModel chatModel, OffloadStore store) {
        return compactor(policy, chatModel, store, null);
    }

    private static ContextCompactor compactor(ContextPolicy policy, ChatModel chatModel,
                                              OffloadStore store, ContextPressure pressure) {
        LlmSummarizer summarizer = new LlmSummarizer(chatModel);
        List<CompressionStrategy> chain = List.of(
                new HistoricalToolListStrategy(),
                new LargeMsgOffloadWithKeepStrategy(),
                new LargeMsgOffloadNoKeepStrategy(),
                new CurrentRoundLargeMsgStrategy(),
                new GlobalFallbackSummaryStrategy(summarizer));
        return new ContextCompactor(policy, chatModel, store, null, chain, summarizer, "test-agent", null, pressure);
    }

    private static void compact(ContextCompactor compactor, List<Message> messages) {
        compactor.compact(messages, "测试查询", CONV_ID, 1L, "user", 1, null);
    }

    // ==================== 消息构造 ====================

    private static String text(int chars) {
        // 系数演进：原始 1.2 token/字 → 0.6（×2）→ 0.7（×12/7），字数缩放保持场景原 token 规模
        return "测".repeat(chars * 12 / 7);
    }

    private static Message sys(int chars) {
        return new SystemMessage("你是测试智能体。" + text(chars));
    }

    private static Message user(int chars) {
        return new UserMessage(text(chars));
    }

    private static Message user(String content) {
        return new UserMessage(content);
    }

    private static Message assistant(int chars) {
        return new AssistantMessage(text(chars));
    }

    private static Message assistantToolCall(String id) {
        return AssistantMessage.builder()
                .content("调用工具")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "testTool", "{}")))
                .build();
    }

    private static Message toolResp(String id, int chars) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(id, "testTool", text(chars))))
                .build();
    }

    // ==================== 桩实现 ====================

    /**
     * 摘要模型桩：成功模式按调用序号返回"摘要#N"（可验证滚动重摘要的调用次数）；
     * 失败模式抛异常，驱动 L5 降级路径。
     */
    private static StubChatModel stubModel(boolean fail) {
        return new StubChatModel(fail);
    }

    private static class StubChatModel implements ChatModel {

        private final boolean fail;
        private final AtomicInteger counter = new AtomicInteger();

        StubChatModel(boolean fail) {
            this.fail = fail;
        }

        int calls() {
            return counter.get();
        }

        private ChatResponse response() {
            String summary = "摘要#" + counter.incrementAndGet()
                    + "：此前对话完成了若干轮工具查询与任务推进，用户目标是验证上下文压缩机制。";
            return new ChatResponse(List.of(new Generation(new AssistantMessage(summary))));
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            if (fail) {
                throw new IllegalStateException("stub model failure");
            }
            return response();
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            if (fail) {
                return Flux.error(new IllegalStateException("stub model failure"));
            }
            return Flux.just(response());
        }

        @Override
        public org.springframework.ai.chat.prompt.ChatOptions getDefaultOptions() {
            return null;
        }
    }

    private static class InMemoryOffloadStore implements OffloadStore {

        private final Map<String, List<Message>> store = new HashMap<>();
        private String lastUuid;

        Map<String, List<Message>> all() {
            return store;
        }

        int size() {
            return store.size();
        }

        String lastUuid() {
            return lastUuid;
        }

        @Override
        public String offload(String conversationId, long sessionId, String userId, List<Message> messages) {
            String uuid = UUID.randomUUID().toString();
            store.put(uuid, new ArrayList<>(messages));
            lastUuid = uuid;
            return uuid;
        }

        @Override
        public List<Message> load(String conversationId, String uuid) {
            return store.getOrDefault(uuid, List.of());
        }
    }

    // ==================== 断言 ====================

    /**
     * 前置校验：构造的消息必须确实触发外层门禁，防止场景标定失真导致断言空转。
     */
    private static void requireGate(String name, ContextPolicy policy, List<Message> messages) {
        int before = TokenEstimator.estimateTokens(messages);
        if (before < policy.tokenThreshold()) {
            fail(name, "测试前置条件不成立：构造的消息 tokens=" + before
                    + " 未达门禁阈值=" + policy.tokenThreshold() + "，请调大文本规模");
        }
    }

    private static void assertConverged(String name, ContextPolicy policy, List<Message> messages) {
        int after = TokenEstimator.estimateTokens(messages);
        if (after >= policy.tokenThreshold()) {
            fail(name, "收敛不变式被破坏：压缩后 tokens=" + after + " 仍 ≥ 阈值=" + policy.tokenThreshold());
        }
        System.out.printf("  [%s] 收敛达标: tokens=%d < threshold=%d, messages=%d%n",
                name, after, policy.tokenThreshold(), messages.size());
    }

    private static void assertSummaryAt(String name, List<Message> messages, int index) {
        if (index >= messages.size() || !(messages.get(index) instanceof UserMessage summary)
                || !summary.getText().contains("[全局压缩摘要]")) {
            fail(name, "重建结构不符：index=" + index + " 处不是全局摘要消息");
        }
    }

    /**
     * 协议完整性：每个工具响应的 id 必须由更早的 assistant(tool_calls) 开启且恰好闭合一次，
     * 结束时不允许存在未闭合的工具调用。任何压缩变换破坏配对都会在此暴露。
     */
    private static void assertPairingIntegrity(String name, List<Message> messages) {
        Set<String> open = new HashSet<>();
        for (Message m : messages) {
            if (m instanceof AssistantMessage am && am.getToolCalls() != null) {
                for (AssistantMessage.ToolCall tc : am.getToolCalls()) {
                    if (!open.add(tc.id())) {
                        fail(name, "工具调用 id 重复开启: " + tc.id());
                    }
                }
            } else if (m instanceof ToolResponseMessage trm) {
                for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
                    if (!open.remove(resp.id())) {
                        fail(name, "孤儿工具响应（无配对 tool_calls）: id=" + resp.id());
                    }
                }
            }
        }
        if (!open.isEmpty()) {
            fail(name, "存在未闭合的工具调用: " + open);
        }
    }

    /**
     * 逐字区边界安全：重建后的消息列表不允许以孤儿工具响应开头（发给模型必 400）。
     */
    private static void assertTailNotOrphan(String name, List<Message> messages) {
        for (Message m : messages) {
            if (m instanceof ToolResponseMessage) {
                fail(name, "消息列表以孤儿工具响应开头，协议会被模型拒绝");
            }
            break;
        }
    }

    private static void fail(String scenario, String reason) {
        throw new AssertionError("[" + scenario + "] " + reason);
    }

    private static int run(String title, Runnable scenario) {
        System.out.println("\n>>> " + title);
        try {
            scenario.run();
            return 0;
        } catch (AssertionError e) {
            System.out.println("  FAILED: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            System.out.println("  ERROR: " + e);
            e.printStackTrace(System.out);
            return 1;
        }
    }
}
