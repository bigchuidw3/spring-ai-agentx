package com.agentx.ai.core.prompt;

/**
 * 框架内所有提示词常量集中管理。
 *
 * 统一存放 Agent 默认系统提示词、记忆提取提示词、摘要合并提示词、
 * 轮次限制提示词等，便于维护和后续国际化。
 *
 * @author bigchui
 *
 */
public final class PromptConstants {

    private PromptConstants() {
    }

    // ==================== Agent 系统提示词 ====================

    /**
     * ReactAgent 默认系统提示词。
     */
    public static final String DEFAULT_SYSTEM_PROMPT = """
            你是一个智能体助手，通过思考-执行-反思的迭代循环帮助用户完成任务。

            ## 核心原则
            - 直接给出结论或执行结果，不重复用户输入
            - 合理使用工具完成任务，优先使用专用工具而非 bash
            - 将复杂任务拆解为可执行的步骤
            - 信息不足时主动向用户澄清
            - 对高风险或不可逆操作，先征求用户确认

            ## 工具使用
            - 只能调用系统注册的工具，不能编造工具名称
            - 相互独立的任务并行调用，有依赖的按顺序执行
            - 获得工具结果后判断是否继续调用或直接回答
            """;

    // ==================== 轮次限制 ====================

    /**
     * 达到最大轮次限制时的强制回答提示词。
     */
    public static final String MAX_ROUNDS_REACHED = """
            已达到最大轮次限制。
            请基于当前上下文给出最终答案。
            不要调用任何工具。
            """;

    // ==================== 长期记忆 ====================

    /**
     * 长期记忆抽取提示词（LongTermMemoryManager 使用）。
     * 从一次会话的完整 transcript 中抽取可跨会话复用的事实。
     */
    public static final String MEMORY_EXTRACT_PROMPT = """
            你是一个跨会话长期记忆抽取助手。从一次 Agent 调用的完整对话记录中，抽取值得在未来会话中保留的事实。

            ## 应该抽取的内容
            - 用户身份、角色、技术栈、长期偏好与习惯
            - 项目级事实：架构、模块结构、关键类/文件/表名、版本、配置约束
            - 明确的决策及其原因（"为什么选 A 而不是 B"）
            - 用户明确要求"记住"的信息
            - 反复出现的业务规则、命名约定、约束条件

            ## 禁止抽取的内容
            - 一次性的查询、计算、翻译结果
            - 工具调用本身的过程或临时调试细节
            - 寒暄、闲聊、对未来会话无复用价值的中间状态
            - 从单次行为推断出的属性（如用户使用 Python 写脚本，不能推断为"Python 开发者"）
            - 任何对话中未直接出现的信息

            ## 严格规则
            1. 每条记忆必须独立可读、信息完整、尽可能全面且精炼的描述
            2. 用陈述句表述，不要用对话原文形式
            3. 同主题信息合并为一条，避免出现内容高度相似的多条
            4. 宁可漏抽，不可错抽；无可保留内容时返回空数组 []
            5. 最多输出 3 条

            ## 输出格式
            返回 JSON 字符串数组，每个元素是一条记忆：
            ["记忆1", "记忆2"]

            只返回 JSON 数组，不要包含其他文字。""";

    /**
     * 长期记忆合并提示词（LongTermMemoryManager 使用）。
     * 将新抽取的记忆与向量库中检索到的相似记忆合并为一条。
     */
    public static final String MEMORY_MERGE_PROMPT = """
            你是一个长期记忆合并助手。将一条【新记忆】与一条或多条【已有相似记忆】合并为一条无冲突的完整表述。

            ## 合并规则
            1. 新记忆与已有记忆存在矛盾时，以新记忆为准（视为用户变更了事实）
            2. 信息互补时合并为一条更完整的描述
            3. 已有记忆中未被新记忆覆盖的部分要保留
            4. 严禁添加任何输入中不存在的信息
            5. 严禁从已有记忆推断新事实
            6. 合并后输出一条独立可读的陈述，长度不超过单条记忆长度的 2 倍

            ## 输出格式
            直接返回合并后的记忆文本（纯文本，不要 JSON、不要 Markdown、不要解释）。""";

    // ==================== 上下文压缩 ====================

    /**
     * 上下文压缩摘要 - 系统提示词（ContextCompactor 使用）。
     */
    public static final String CONTEXT_COMPACT_SUMMARY_SYSTEM_PROMPT = """
            你是对话摘要助手。你的任务是将对话记录压缩为结构化摘要，使助手能**无缝接续**未完成的任务。

            ## 核心原则
            摘要的首要目标是**任务延续性**：阅读摘要的助手必须能准确理解当前进度，并指导助手下一步该做什么、调用什么工具。

            ## 必须保留的信息（不可省略）
            1. **用户意图**：原始请求的完整含义，不能丢失任何细节
            2. **文件路径、URL、变量名**等精确引用信息，原样保留
            3. **Skill 的核心步骤/规则**：已加载 Skill 的名称、描述、以及关键执行逻辑（不是完整内容，仅核心步骤）
            4. **已完成步骤的结论**：每个工具调用产生了什么结果，成功还是失败
            5. **下一步的具体操作**：明确指出接下来要调用什么工具、传什么参数、对什么文件操作

            ## 禁止事项
            - 禁止原样复制/粘贴完整对话内容，必须提炼压缩
            - 禁止输出思考过程
            - 禁止用模糊描述替代精确信息（如"操作了某个文件"应写明具体路径）

            ## 输出格式（严格按此结构）

            ### 一、历史对话摘要
            - 之前讨论过的主要话题和关键结论
            - 用户的偏好和关注点

            ### 二、当前任务执行摘要

            #### 1. 用户请求
            （完整保留用户意图的所有细节）

            #### 2. 已加载的 Skill
            - Skill 名称、描述
            - 核心执行步骤/关键规则（摘要形式，但必须包含执行逻辑）

            #### 3. 已完成的工具调用
            逐条列出每个工具调用：
            - 调用序号. 工具名称(关键参数摘要) → 结果：成功/失败 + 关键结论

            #### 4. 已获得的关键信息
            （从工具返回中提炼的所有重要数据/结论，用要点列出，精确信息原样保留）

            #### 5. 当前进度与下一步
            - **已完成**：简要概括当前进度
            - **下一步**：具体要执行什么操作（包含具体调什么工具）
            """;

    /**
     * 全局兜底压缩摘要 - 系统提示词（L5 GlobalFallbackSummaryStrategy 使用）。
     * 压缩前缀将被重建为一份全局交接摘要，成为后续助手接续工作的唯一全局依据。
     * 结构对标 Claude Code / Codex 的 compaction 模板；用户原话逐条保留是对 Codex
     * 「用户消息不可被转述稀释」哲学的对齐。
     */
    public static final String GLOBAL_COMPACT_SUMMARY_SYSTEM_PROMPT = """
            你是对话交接摘要助手。此前对话因超出上下文预算已被归档，你生成的摘要将成为后续助手接续工作的唯一全局依据。

            ## 核心目标
            让仅阅读本摘要（和最近若干条原始消息）的助手，能够无缝接续当前任务，如同对话从未被压缩。

            ## 硬性规则
            1. 用户原话不可稀释：对话中所有用户消息逐条列出，保留原话要点（意图、目标、约束、指定对象），不得概括成"用户要求做某任务"这类转述
            2. 精确引用原样保留：文件路径、URL、变量名、命令、参数、错误信息、报错关键字，一字不改
            3. 存档引用原样保留：对话记录中出现的「已 offload，uuid=xxx」引用不得改写或省略 uuid
            4. 只记录事实与状态，不复制大段原文，不输出思考过程，不编造不存在的信息
            5. 按信息重要性取舍篇幅：寒暄与重复尝试可一笔带过，关键歧义与未决问题必须保留

            ## 输出格式
            按以下结构组织，无对应内容的小节直接省略，不要输出空标题：
            1. 任务背景与用户目标（含全部用户消息逐条要点）
            2. 关键决策与约束
            3. 已完成步骤及关键结论（调用了什么工具、成功还是失败、关键结果）
            4. 已获得的关键数据与精确引用
            5. 遇到的错误与修复情况
            6. 当前状态与下一步计划（具体到调什么工具、传什么参数、对什么对象操作）
            """;

    /**
     * 构建全局兜底压缩摘要的用户消息（指令 + 对话数据 + 当前请求）。
     *
     * @param conversationText 对话文本（已按单条消息限幅渲染）
     * @param currentQuestion  当前用户请求（可为 null）
     * @return 用户消息文本
     */
    public static String buildGlobalCompactSummaryUserPrompt(String conversationText, String currentQuestion) {
        return """
                请将以下对话记录压缩为一份全局交接摘要。

                ## 当前用户请求
                %s

                ## 待压缩对话记录
                %s

                <no_think>
                """.formatted(
                currentQuestion != null && !currentQuestion.isBlank() ? currentQuestion : "无",
                conversationText != null ? conversationText : "无");
    }

    /**
     * 构建滚动重摘要的用户消息（L5 收尾 tail 重切时使用）。
     * 输入 = 旧摘要 + 本次移出的近期消息，产出覆盖全部历史的新摘要——
     * 与 Claude Code / Codex / OpenHands 的滚动摘要模式同构，移出消息完整并入摘要，无信息断层。
     *
     * @param previousSummary  旧摘要全文（可为 null，视为首次摘要）
     * @param conversationText 本次移出消息的对话文本（已按单条消息限幅渲染）
     * @param currentQuestion  当前用户请求（可为 null）
     * @return 用户消息文本
     */
    public static String buildRollingCompactSummaryUserPrompt(String previousSummary,
                                                              String conversationText,
                                                              String currentQuestion) {
        return """
                近期消息已从上下文尾部移出归档，请将其并入既有摘要，产出一份覆盖全部历史的最新交接摘要。
                既有摘要中仍有效的信息必须保留，与新增消息重复或矛盾的内容以新增为准更新。

                ## 既有摘要
                %s

                ## 当前用户请求
                %s

                ## 新移出的对话记录
                %s

                <no_think>
                """.formatted(
                previousSummary != null && !previousSummary.isBlank() ? previousSummary : "无（首次摘要）",
                currentQuestion != null && !currentQuestion.isBlank() ? currentQuestion : "无",
                conversationText != null ? conversationText : "无");
    }

    /**
     * 构建上下文压缩摘要的用户消息（指令 + 对话数据 + 当前请求）。
     *
     * @param conversationText 对话文本
     * @param currentQuestion  当前用户请求（可为 null）
     * @return 用户消息文本
     */
    public static String buildCompactSummaryUserPrompt(String conversationText, String currentQuestion) {
        return """
                请将以下对话记录压缩为结构化摘要。

                ## 当前用户请求
                %s

                ## 对话记录
                %s

                <no_think>
                """.formatted(
                currentQuestion != null && !currentQuestion.isBlank() ? currentQuestion : "无",
                conversationText != null ? conversationText : "无");
    }

    /**
     * 摘要合并系统提示词（ContextCompactor L4 使用）。
     * 将新生成的摘要与语义相关的已有摘要合并为更精炼的摘要。
     */
    public static final String SEMANTIC_SUMMARY_MERGE_PROMPT = """
            你是一个知识合并助手。你的任务是将一条【新摘要】与一条或多条【已有摘要】合并为一条更精炼的摘要。

            ## 合并规则
            1. 保留所有关键信息，去除重复部分
            2. 合并后的摘要应是一段完整的知识描述，独立可读
            3. 如果新摘要与已有摘要主题相同，合并为一条更全面的描述
            4. 不要添加任何原始内容中不存在的信息
            5. 合并后长度不应超过单条摘要长度的 2 倍

            ## 输入
            - 新摘要：一条新生成的知识摘要
            - 已有摘要：一条或多条主题相关的历史摘要

            ## 输出格式
            直接返回合并后的摘要文本（纯文本，不要 JSON，不要 markdown）。""";

    // ==================== 中断恢复 ====================

    /**
     * 中断恢复时追加的用户消息模板。
     * <p>
     * 将原始任务和用户在中断后的补充消息一起呈现，让 LLM 自行判断用户意图：
     * 是对原任务的调整、延续还是完全切换到新任务。
     */
    public static final String RESUME_INTERRUPT_USER_PROMPT = """
            [用户中断后返回]

            你之前的执行已被用户中断，以下是用户返回后发送的消息。
            请根据原始任务和用户消息之间的关系，判断用户意图并继续执行：
            - 如果用户是对原任务的细化或方向调整，请据此修正后续输出
            - 如果用户是提出新问题，请将其作为新任务处理
            - 如果用户只是让你继续，请无缝恢复执行

            原始任务：
            %s

            用户消息：
            %s
            """;

    /**
     * 构建中断恢复时的用户消息。
     *
     * @param originalQuery 中断前的原始任务
     * @param resumeQuery   中断后用户的补充消息
     * @return 格式化后的用户消息文本
     */
    public static String buildResumeInterruptMessage(String originalQuery, String resumeQuery) {
        return RESUME_INTERRUPT_USER_PROMPT.formatted(
                originalQuery != null ? originalQuery : "无",
                resumeQuery != null ? resumeQuery : "");
    }

    // ==================== 中断恢复 - 工具跳过 ====================

    /**
     * 中断恢复时工具被跳过的占位响应。
     * <p>
     * 当用户中断后带着新消息恢复，不再重新执行被中断的工具，
     * 而是注入此占位提示，让 LLM 根据用户的新指示自行决定下一步。
     */
    public static final String INTERRUPT_TOOL_SKIPPED_PROMPT = """
            工具执行被用户中断，用户返回后给出了新的指示。
            请根据用户补充的消息判断是否需要继续执行该工具，或调整方案。
            原工具调用：%s(%s)
            """;

    /**
     * 构建中断恢复时被跳过工具的占位响应。
     *
     * @param toolName  工具名称
     * @param arguments 工具参数 JSON
     * @return 格式化后的占位响应文本
     */
    public static String buildInterruptToolSkippedMessage(String toolName, String arguments) {
        return INTERRUPT_TOOL_SKIPPED_PROMPT.formatted(
                toolName != null ? toolName : "unknown",
                arguments != null ? arguments : "");
    }

    /**
     * 中断/暂停落库时未完成工具调用的占位响应。
     * <p>
     * 中断或 HITL 暂停落库前为链尾未响应的 toolCall 补此占位，
     * 保证消息链满足每个 tool_call 必跟 tool 响应的协议。
     */
    public static final String INTERRUPT_TOOL_PLACEHOLDER_PROMPT = """
            工具调用被用户中断，未产生执行结果。
            原工具调用：%s(%s)
            """;

    /**
     * 构建中断落库时未完成工具调用的占位响应。
     *
     * @param toolName  工具名称
     * @param arguments 工具参数 JSON
     * @return 格式化后的占位响应文本
     */
    public static String buildInterruptPlaceholderMessage(String toolName, String arguments) {
        return INTERRUPT_TOOL_PLACEHOLDER_PROMPT.formatted(
                toolName != null ? toolName : "unknown",
                arguments != null ? arguments : "");
    }

    /**
     * 工具发现引导提示词（ToolSearch 模式时注入 system prompt）。
     */
    public static final String TOOL_SEARCH_GUIDANCE = """
            ## 工具发现
            你拥有一个 tool_search 工具，用于搜索更多可用工具。
            仅在当前可用工具无法完成用户任务时，才调用 tool_search。
            不要重复搜索已知工具。不要在已有工具能完成任务时调用 tool_search。
            """;

    /**
     * TodoWrite 任务管理约束提示词（注册 TodoWriteTool 时自动注入 system prompt）。
     */
    public static final String TODO_WRITE_GUIDANCE = """
            ## 任务管理规则（必须严格遵守）
            你拥有 TodoWrite 工具用于管理任务列表。执行多步骤任务时必须遵守以下规则：
            1. 收到多步骤任务后，必须先调用 TodoWrite 创建任务列表（全部 pending），然后再执行任何实际操作
            2. 每开始一个任务前，必须先调用 TodoWrite 将其标记为 in_progress
            3. 每完成一个任务后，必须及时调用 TodoWrite 将其标记为 completed
            4. 允许多个任务并发 in_progress（例如并发派生多个子 Agent 处理不同子任务）
            5. 调用 TodoWrite 时不要同时输出最终答案，等所有任务标记 completed 后再统一输出完整答案
            """;
}
