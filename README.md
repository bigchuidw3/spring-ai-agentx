# Spring AI AgentX

基于原生 Spring AI 的智能体（Agent）开发框架，提供 ReAct 执行引擎、当前会话记忆、长期记忆、上下文压缩、工具调度、Human-in-the-Loop 等核心能力，帮助开发者快速构建可落地的 Java Agent。

> 当前发布版本：1.0.2-M2
>
> 历史版本：1.0.2-M1 / 1.0.1-M2 / 1.0.1-M1 / 1.0.0-M2 / 1.0.0-M1
>
> JDK 21+ | Spring Boot 3.5.x | Spring AI 1.1.8

## Spring AI AgentX 是什么

Spring AI AgentX 是一款面向 Java 开发者的 AI Agent 开发框架。框架基于 Spring AI 与 Reactor 构建，专注 Agent 执行引擎本身，不引入额外的 Graph 编排范式，尽量复用 Spring AI 原生能力完成多轮推理、工具调用、会话持久化与执行控制。

### 设计理念

- 不造新范式，只做 Agent 引擎
- 不用 Graph，基于 Reactor 驱动多轮执行
- 把模型之外的能力统一收口到 Harness：工具调度、当前会话状态、上下文压缩、HITL、追踪审计、技能体系

## 当前能力总览

| 能力 | 说明 |
|------|------|
| ReAct Agent 引擎 | 基于 Reasoning + Acting 驱动多轮执行闭环，统一处理 LLM 调用、工具调用与终态收敛 |
| 同步与流式输出 | `call` / `stream` 双模式，流式基于 Reactor Flux，支持流式中途停止；事件分 Thinking / Text / ToolStart / ToolEnd / Paused / Error / Complete 七类，均带 `SubAgentSource`，子 Agent 的流式输出能与父级区分开 |
| 当前会话记忆 | `agentx_conversation` 记录每次调用边界；`agentx_session` 按 `original_messages`、`working_messages`、`offload_context` 三种状态键维护会话状态 |
| 长期记忆 | 从 `original_messages` 异步抽取跨会话知识，写入外部 VectorStore；每次调用前按 `userId` 语义检索注入 system prompt |
| 上下文压缩 | 5 层渐进式压缩策略链：L1-L4 规则替换/offload（不调 LLM，原文用 `context_reload` 工具回捞）、L5 全局摘要兜底（唯一 LLM 出口）；比例制预算锚定模型窗口，收敛性保证"门禁通过 → 输出必然达标"；System/用户消息物理超限直接报错（详见 [04-上下文压缩机制](docs/core/v1_2/04-上下文压缩机制.md)） |
| 结构化输出 | `RunnableParams.outputType(...)` 按单次调用启用 JSON 输出并反序列化为目标类型，不影响同一会话中的普通对话；模型返回非法 JSON 时按修复规则还原后再解析 |
| 工具调度与 MCP | 原生 Function Calling + MCP 协议，工具执行由框架统一接管；支持 ToolSearch 按需发现 |
| 运行时参数注入 | `RunnableParams` 动态覆盖工具参数，精准控制工具行为 |
| 系统提示词拼装 | system prompt 由 `instructions` 基础段、长期记忆检索段、`RunnableParams` 自定义参数段依次拼接；注册 ToolSearch / TodoWrite 后自动追加对应使用引导，这段提示词调用方不用手写 |
| 任务管理与并发控制 | 会话级并发控制与中断机制，保障同一会话执行的有序性与可控性 |
| Human-in-the-Loop | `askUser(true)` 默认注册内置 `ask_user` 工具与对应暂停拦截；支持审批类工具与输入类工具两种语义 |
| 中断与恢复 | `agentx_pause_state` 持久化暂停快照，统一支持 `HITL_TOOL_REQUEST` 与 `USER_INTERRUPT` 两种暂停原因 |
| 多智能体 | 子 Agent 以 `call_{name}`（预定义）或 `spawn_subagent`（运行时派生）工具委派；子 Agent 按 `agent_key` 独立分区，具备跨调用多轮记忆、独立可观测性与广播中断/流式续跑 |
| 任务黑板 | `agentx_task_board` 存会话级委派执行记录（append-only）：查询工具 `list_tasks` / `get_task` 由调用方注册即开启，开启后框架自动落行（`content` = 任务原文、`result` = 结果原文）；`list_tasks` 返回带完成时间的 JSON 概要，`get_task` 按窗口续读长结果（详见 [05-任务黑板](docs/core/v1_2/05-任务黑板.md)） |
| 延迟工具后台化 | 工具执行超过阶段阈值自动转后台，以占位结果闭合协议、主流程不阻塞；结果按恰好一次语义三通道投递（开场注入 / `wait_tasks` 阻塞等待 / 会话空闲唤醒轮），可选 JDBC 持久化跨重启恢复，子 Agent 共享登记表（详见 [06-延迟工具后台化](docs/core/v1_2/06-延迟工具后台化.md)） |
| TraceAudit 追踪审计 | `agentx_trace` 统一 Span 模型（LLM / TOOL / COMPACT 一张表），记录每轮请求响应原文、工具入参出参、token 与耗时，全链路带 `user_id` |
| TodoWrite 任务追踪 | 结构化任务列表工具，支持流式 TodoProgress 事件 |
| Skills 技能体系 | 按需加载技能内容，减少大段提示词常驻上下文 |
| 思考模型适配 | 支持 `<think/>` 标签和 `reasoning_content` 两种思考输出格式，内置 `DeepSeekV4ChatModel` 兼容修复 |
| 异常处理与重试 | 内置透明重试机制，统一异常处理（AgentException + AgentErrorCode） |
| Hook 生命周期机制 | 7 个 Hook 事件覆盖 Agent 全生命周期，支持 Before* 干预输入和 After* 观测结果，通过 AgentRuntimeContext 操控共享状态 |
| 可观测性 | 基于 OpenTelemetry 标准将 Agent 调用链路输出为 trace 树；`TracingHook` 产出 `agentx` 根/工具 span，`ChatContentObservationHandler` 补齐 LLM span 的 prompt/completion，可对接 Opik / Langfuse / Jaeger 等任意 OTLP 平台；自建审计三表全链路 `user_id` 数据隔离 |
| 请求日志 | `requestLogging(true)` 自动注册 `RequestLoggingAdvisor`，每次 LLM 调用前打印近似入参 JSON，用于本地调试；与 TraceAudit 落库互补，不互相替代 |
| 沙箱隔离执行 | BashTool / FileSystemTools / GrepTool 在 Docker 容器或本地受限目录中执行；支持快照持久化自动恢复、常驻模式（`autoRelease`）、宿主机目录挂载（`mount`）、按容器名手动销毁（`destroyByName`）；CONVERSATION / USER 隔离级别与严格模式 fail-closed |

## RAG 模块

框架另提供与 core 并列的 `spring-ai-agentx-rag` 模块，做成一款「基于 Spring AI 之上的 RAG Harness」，把文档解析、分块、存储、查询增强、检索与编排这些 RAG 运行时能力框架化，让调用方以最小成本接入完整 RAG Pipeline。

| 能力域 | 说明 |
|--------|------|
| 文档解析 | Tika（简单文本）+ MinerU（多模态，表格/图片混排） |
| 文档分块 | 按长度 / 按符号 / 按标题（父子分块） |
| 存储 | PG / Redis 双向量库 + JDBC / Redis 父块库，按 chunk 角色路由写入 |
| 查询增强 | 问题压缩 / 改写 / HyDE / 多查询扩展 |
| 检索与重排 | 向量 / 父子召回 + 可选 rerank 精排 |
| 编排 | RagPipeline，支持串行 RAG 与 Agentic RAG（RAG 作为工具交给 ReactAgent） |

RAG 模块复用 Spring AI 的 Document / VectorStore / EmbeddingModel / ChatModel 等原生 SPI，不重复造底层脚手架。功能说明与接入方式见 [docs/rag/README.md](docs/rag/README.md)。

## v1.0.1 相对 v1.0.0-M2 做了哪些调整

v1.0.1 重点是把会话存储模型、上下文压缩、HITL、暂停恢复这一层重新对齐到一套自洽的执行模型上。下面是架构级调整项：

| 模块 | v1.0.0-M2 口径                         | v1.0.1 调整 |
|------|--------------------------------------|-------------|
| 会话存储模型 | 单一历史表（`messages` 字段）                 | `agentx_session` 按 `original_messages` / `working_messages` / `offload_context` 三态组织；新增 `agentx_conversation` 表，每次调用一行，记录调用边界 |
| `SystemMessage` 持久化 | 历史里会带 system                         | 统一不进入 `agentx_session`，由运行时重新注入 |
| 上下文压缩 | 两层自动压缩（micro_compact + auto_compact） | 6 层渐进式压缩策略链 + 外层门禁 + `lastKeep` 保护区 + `context_reload` 工具回溯（详见下文） |
| HITL | 工具统一按审批工具处理                          | 区分审批类工具（用户确认后才执行）与输入类工具（用户回答即工具结果）；`askUser(true)` 默认注册内置 `ask_user` 工具与输入型拦截 |
| 暂停恢复 | 单表语义                                 | `agentx_pause_state` 管恢复快照，`agentx_session` 管当前会话状态，两张表分工明确 |
| 长期记忆 | 跨会话长期记忆                              | VectorStore 由调用方构造；LLM 抽取 → 去重合并 → 跨会话注入 |
| SubAgent | 子代理行为不显式约束                           | 显式约束：禁止嵌套 SubAgent、禁止 AskUser、禁止 PauseAdvisor；父 Agent 才是 session 持久化边界 |

详细差异说明见 [docs/core/v1_1](docs/core/v1_1) 下的专题文档。

## v1.0.1-M2 相对 v1.0.1-M1 做了哪些调整

M2 聚焦沙箱执行模型、可观测性数据隔离与 Trace 审计模型：

| 模块 | 调整 |
|------|------|
| 沙箱生命周期 | 新增 `autoRelease` 开关：`false` 时容器常驻、不随会话销毁，配合 `destroyByName` 按容器名手动回收，省去高频交互的快照往返开销 |
| 沙箱文件打通 | `DockerBackend.mount(hostPath, containerPath)`：宿主机目录 bind mount 进沙箱容器，两侧文件实时互通（同一份数据，非拷贝同步） |
| 数据隔离 | `agentx_trace` / `agentx_session` 新增 `user_id` 列，从 `RunnableParams.userId` 全链路透传（含上下文压缩 offload 链路，`OffloadStore` 接口签名变更，自定义实现需迁移） |
| 统一 Span 模型 | `agentx_trace` 重构为 LLM / TOOL / COMPACT 三类 Span 一张表（新增 `span_type` / `tool_name` / `tool_call_id` / `compact_id`，删除 `trace_id` / `parent_span_id`），`ORDER BY id` 即线性还原执行序列 |
| 调用记录观测列 | `agentx_conversation` 新增耗时 / 轮次 / 工具次数 / token / 模型名共 8 个汇总列，终态一次写入 |
| 迁移策略 | 框架不再自动执行 ALTER，老库升级需手动执行增量 DDL（命令见升级指南） |

沙箱与可观测性的从 0 到 1 使用教程、表结构升级命令见 [docs/core/v1_1_M2](docs/core/v1_1_M2)。

## v1.0.2-M1 相对 v1.0.1-M2 做了哪些调整

v1.0.2-M1 包含三大块：多智能体升级、上下文压缩整体重构、延迟工具后台化。

### 多智能体

把 SubAgent 从「无状态子代理」升级为「有状态子 Agent」，并新增运行时动态派生能力。

| 模块 | v1.0.1 口径 | v1.0.2 调整 |
|------|-------------|-------------|
| 子 Agent 会话持久化 | 子 Agent 关闭 session，父为唯一边界 | 子 Agent 按 `agent_key` 独立 `agentx_session` 分区，跨调用多轮记忆 |
| 子 Agent 形态 | 仅预定义 `call_{name}` | 预定义 `call_{name}` + 动态派生 `spawn_subagent` |
| 轨迹审计 | 复用父 TraceStore，无 agent 维度 | `agentx_trace` 带 `agent_key`，各 agent 独立还原执行序列 |
| 中断恢复 | 不支持独立快照/恢复，由父统一承担 | 子 Agent 独立快照（children）+ 广播中断 + 流式续跑 |
| 父子溯源 | 无 | `parent_session_id` / `parent_tool_call_id` 两列精确溯源 |
| 入库时间 | 落库统一时刻 | `original_messages` 每条消息用生成时刻（线性时间） |

多智能体详细说明见 [02-多智能体](docs/core/v1_2/02-多智能体.md)。

### 上下文压缩重构

压缩链重写为五层责任链（L1-L4 本地可逆 + L5 全局摘要兜底），配套三项强化：

- **比例制预算**：所有 token 阈值锚定模型窗口按比例派生，换模型只改 `contextWindowTokens`；
- **收敛性强化**：L5 动态 tail 预算 + 收尾两级兜底（预览化 / 预算减半重切 + 一次滚动重摘要），物理无解（System/用户消息超限）统一走 `ContextOverflowException` 快速失败，绝不重试；
- **全口径压力估算**：门禁口径 = 消息估算（含思考链）+ 工具 schema 静态开销 + 真实 usage 校准偏差，新增 `ContextPressure`。

详见 [04-上下文压缩机制](docs/core/v1_2/04-上下文压缩机制.md)。

### 延迟工具后台化

长耗时工具不再阻塞主流程：执行超过阶段阈值（注解 / 接口 / 全局三级配置）自动转后台，以占位结果闭合当次工具调用协议，工具在后台线程继续执行、结果不丢失。

- **恰好一次投递**：结果通过三个互补通道进入对话——每轮开场检查注入（兜底）、`wait_tasks` 阻塞等待（模型主动，可用 `backgroundWaitTool(false)` 关闭）、会话空闲时框架自动开唤醒轮推送；
- **持久化可选**：内存 / JDBC（`agentx_background_task` 表）两种存储，跨重启恢复未投递结果，任务归属（`user_id` / `session_id`）随登记落库；
- **子 Agent 同步**：子 Agent 注入共享登记表后，任务登记在父会话名下，投递与唤醒与主 Agent 一致。

详见 [06-延迟工具后台化](docs/core/v1_2/06-延迟工具后台化.md)。

## 上下文压缩策略

框架内置 5 层渐进式上下文压缩，按是否调用 LLM 和处理的上下文区域划分，调用方一眼能看清开销：

| 层级 | 是否调 LLM | 处理区 |
|------|------------|--------|
| L1 历史工具调用列表化 | 否 | 历史区（`lastKeep` 保护区不碰） |
| L2 历史大消息 offload（保留 `lastKeep` 保护区） | 否 | 历史区 |
| L3 大消息 offload（完整历史区） | 否 | 历史区 |
| L4 当前任务区大消息 offload | 否 | 当前任务区 |
| L5 全局摘要兜底 | 是 | 全局（唯一 LLM 出口） |

要点：

- **可逆压缩优先、语义摘要兜底**（业界共识"原始内容 > 压缩 > 摘要"）：L1-L4 全部不调 LLM、原文 offload 后模型可随时 `context_reload` 回捞；L5 是链上唯一的 LLM 出口
- **渐进加压**：链上任一层压缩后复测，仍超阈值继续走下一层，直到达标或落到 L5 兜底
- **比例制预算**：所有 token 阈值锚定模型上下文窗口按比例派生（门禁 0.7、tail 保留 0.15），换模型只改一个 `contextWindowTokens`
- **全口径压力估算**：门禁口径 = 消息估算 + 工具 schema 静态开销（自动估算并缓存）+ 真实 usage 校准偏差（每轮响应的 `prompt_tokens` 回灌，历史部分与模型对齐，残余误差只剩最近一轮）
- **收敛性保证**：门禁通过 → 输出必然达标，除非物理无解（System + 单条消息本身超窗，ERROR 明确告警）；L5 收尾两级兜底（超限单条预览化 → tail 预算减半重切 + 一次滚动重摘要）
- L1 用字符串模板把连续工具消息替换成结构化清单，原文按段整体 offload，保留 uuid 链路

详细策略说明见 [04-上下文压缩机制](docs/core/v1_2/04-上下文压缩机制.md)。

## 快速开始

### 1. 从源码构建

```bash
git clone https://github.com/bigchuidw3/spring-ai-agentx.git
cd spring-ai-agentx
mvn clean install -DskipTests
```

### 2. 引入依赖

```xml
<dependency>
    <groupId>com.agentx.ai</groupId>
    <artifactId>spring-ai-agentx-core</artifactId>
    <version>1.0.2-M2</version>
</dependency>
```

### 3. 构建一个最小可用 Agent

```java
ChatModel chatModel = OpenAiChatModel.builder()
        .openAiApi(OpenAiApi.builder()
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/")
                .apiKey("your-api-key")
                .build())
        .defaultOptions(OpenAiChatOptions.builder()
                .model("qwen-plus")
                .temperature(0.7)
                .build())
        .build();

DataSource dataSource = ...;
JdbcPauseStateStore stateStore = new JdbcPauseStateStore(dataSource);

ReactAgent agent = ReactAgent.builder()
        .chatModel(chatModel)
        .dataSource(dataSource)
        .stateStore(stateStore)
        .contextPolicy(ContextPolicy.defaults())
        .askUser(true)
        .maxRounds(10)
        .build();

RunnableParams params = RunnableParams.builder()
        .conversationId("conv_001")
        .userId("user_123")
        .build();

AgentResult result = agent.callForResult("帮我查一下北京天气，并给我一句穿衣建议", params);
```

### 4. 数据持久化与开关

传入 `DataSource` 后，框架会按需初始化会话表和追踪表。常用控制项如下：

| 参数 | 控制内容 | 默认值 | 说明 |
|------|----------|--------|------|
| `enableSession` | `agentx_session` 当前会话状态 | `true` | SubAgent 场景会被框架自动关闭 |
| `enableTrace` | `agentx_trace` 审计日志 | `true` | 父 Agent 关闭时，SubAgent 也不再记录 trace |

## 可观测性

框架基于 OpenTelemetry 标准将 Agent 调用链路输出为完整 trace 树，可对接任意支持 OTLP 协议的观测平台（Opik / Langfuse / Tempo / Jaeger 等）。依赖、接入步骤与排查指引详见 [22-可观测性](docs/core/v1_1/22-可观测性.md)。

## v1.0.1 文档导航（v1_1）

下列专题在 v1.0.1 中做了调整，对应文档放在 [docs/core/v1_1](docs/core/v1_1) 下：

| 文档 | 说明 |
|------|------|
| [05-分层记忆体系](docs/core/v1_1/05-分层记忆体系.md) | 当前会话记忆三态、长期记忆的抽取/合并/注入链路、`LongTermMemoryConfig` 配置 |
| [11-上下文压缩](docs/core/v1_1/11-上下文压缩.md) | 6 层策略链、LLM 调用边界、历史区/当前任务区划分 |
| [13-结构化输出](docs/core/v1_1/13-结构化输出.md) | `outputType` 的 per-call 语义，以及它与会话持久化的关系 |
| [18-SubAgent子代理](docs/core/v1_1/18-SubAgent子代理.md) | `call_{name}` 委派模型、父子会话边界和当前限制 |
| [19-中断与恢复](docs/core/v1_1/19-中断与恢复.md) | PauseState 持久化、HITL/Interrupt 两种暂停语义与恢复规则 |
| [20-Hook机制](docs/core/v1_1/20-Hook机制.md) | 7 个生命周期 Hook 事件、AgentRuntimeContext 共享上下文、与 AgentStreamEvent 的关系 |
| [21-沙箱隔离执行](docs/core/v1_1/21-沙箱隔离执行.md) | 沙箱架构分层、Docker / Local 快速开始、容器生命周期、快照持久化选型、多节点部署方案 |
| [22-可观测性](docs/core/v1_1/22-可观测性.md) | 基于 OTel 的 trace 输出、TracingHook / ChatContentObservationHandler / ObservabilityPredicates 三组件与调用方接入步骤 |

推荐阅读顺序：05 → 11 → 13 → 19 → 18 → 20 → 21 → 22。

## v1.0.1-M2 文档（v1_1_M2）

M2 调整功能的从 0 到 1 教程与升级指南，放在 [docs/core/v1_1_M2](docs/core/v1_1_M2) 下：

| 文档 | 说明 |
|------|------|
| [01-沙箱隔离执行](docs/core/v1_1_M2/01-沙箱隔离执行.md) | 从 0 到 1 教程：全部配置方法逐项说明、常驻模式（autoRelease）、宿主机目录挂载（mount）、手动销毁（destroyByName）、完整生产示例与常见问题 |
| [02-可观测性](docs/core/v1_1_M2/02-可观测性.md) | 从 0 到 1 接入：六步接入（依赖 / yml / ChatModel / ReactAgent / 降噪 / userId）、自建审计三表与统一 Span 模型、按 user_id 隔离查询 |
| [03-表结构变更与升级](docs/core/v1_1_M2/03-表结构变更与升级.md) | M1 → M2 全部表结构变更清单、两种升级方式（删表重建 / ALTER 增量）、完整可执行命令、老数据回填与校验 |
| [04-上下文压缩与数据隔离](docs/core/v1_1_M2/04-上下文压缩与数据隔离.md) | 压缩链路全链 userId 透传（OffloadStore 接口变更与自定义实现迁移）、L3 层处理区语义澄清（最新工具调用边界） |

## v1.0.2 文档（v1_2）

v1.0.2 相关专题，放在 [docs/core/v1_2](docs/core/v1_2) 下：

| 文档 | 说明 |
|------|------|
| [01-表结构变更与字段调整](docs/core/v1_2/01-表结构变更与字段调整.md) | `agent_key` / 父子溯源列 + `created_at` 入库时间线性化 |
| [02-多智能体](docs/core/v1_2/02-多智能体.md) | 预定义 / 动态派生两种模式、agentKey 身份规则、记忆续接语义、中断恢复、流式输出 |
| [04-上下文压缩机制](docs/core/v1_2/04-上下文压缩机制.md) | 五层压缩链、比例制预算（窗口锚定）、全口径压力估算（工具 schema 静态开销 + usage 校准）、L5 动态预算 + 收尾两级兜底（预览化 / 预算减半重切 + 滚动重摘要）、物理无解快速失败、400 联动线程模型 |
| [05-任务黑板](docs/core/v1_2/05-任务黑板.md) | 会话级共享任务记录（agentx_task_board 表）：查询工具（list_tasks / get_task）由调用方注册即开启，开启后委派结果自动落行（append-only），get_task 自带分窗续读 |
| [06-延迟工具后台化](docs/core/v1_2/06-延迟工具后台化.md) | 工具超时自动转后台、占位闭合协议、恰好一次投递（开场注入 / wait_tasks / 唤醒轮）、agentx_background_task 持久化与跨重启恢复、子 Agent 共享登记表 |

## 其他专题文档（沿用 v1.0.0-M2）

下列专题在 v1.0.1 中未做架构级调整，仍然沿用 v1.0.0-M2 的口径，文档放在 [docs/core/v1_M2](docs/core/v1_0_M2) 下：

| # | 功能 | 文档 |
|---|------|------|
| 1 | 同步与流式输出 | [01-同步与流式输出](docs/core/v1_0_M2/01-同步与流式输出.md) |
| 2 | 工具与 MCP | [02-工具与MCP](docs/core/v1_0_M2/02-工具与MCP.md) |
| 3 | 动态会话参数 | [03-动态会话参数](docs/core/v1_0_M2/03-动态会话参数.md) |
| 4 | 任务管理与并发控制 | [04-任务管理与并发控制](docs/core/v1_0_M2/04-任务管理与并发控制.md) |
| 6 | 分阶段输出 | [06-分阶段输出](docs/core/v1_0_M2/06-分阶段输出.md) |
| 7 | Human-in-the-Loop | [07-Human-in-the-Loop](docs/core/v1_0_M2/07-Human-in-the-Loop.md) |
| 8 | Skills 技能体系 | [08-Skills技能体系](docs/core/v1_0_M2/08-Skills技能体系.md) |
| 9 | 思考模型适配 | [09-思考模型适配](docs/core/v1_0_M2/09-思考模型适配.md) |
| 10 | 异常处理与重试 | [10-异常处理与重试](docs/core/v1_0_M2/10-异常处理与重试.md) |
| 12 | ToolSearch 工具检索 | [12-ToolSearch工具检索](docs/core/v1_0_M2/12-ToolSearch工具检索.md) |
| 14 | 综合示例 | [14-综合示例](docs/core/v1_0_M2/14-综合示例.md) |
| 15 | DeepSeek-V4 兼容 | [15-DeepSeek-V4兼容](docs/core/v1_0_M2/15-DeepSeek-V4兼容.md) |
| 16 | TodoWrite 任务追踪 | [16-TodoWrite任务追踪](docs/core/v1_0_M2/16-TodoWrite任务追踪.md) |
| 17 | TraceAudit 追踪审计 | [17-TraceAudit追踪审计](docs/core/v1_0_M2/17-TraceAudit追踪审计.md) |

## v1.0.1 示例索引

`spring-ai-agentx-samples` 模块下 `v1_1` 包下的样例可以直接验证当前行为：

| 示例类 | 主要验证点 |
|--------|------------|
| `ToolCallSessionTest` | 工具调用后 `agentx_conversation` / `agentx_session` 的基础落库行为 |
| `MemoryTest` | 当前会话记忆不跨会话；长期记忆跨会话抽取、注入 |
| `MultiTurnConversationTest` | 同一 `conversationId` 跨多轮复用会话状态 |
| `CompressionLayerTest` | 6 层压缩策略、`working_messages` 覆盖写与 `offload_context` 留痕 |
| `StructuredOutputSessionTest` | 同一会话中先普通回答、再切换结构化输出 |
| `InterruptResumeSessionTest` | `USER_INTERRUPT` / `HITL_TOOL_REQUEST` 暂停恢复与会话落库 |
| `SubAgentSessionTest` | SubAgent 流式委派时，只有父 Agent 写 `agentx_session` |
| `HookTest` | 7 种 Hook 事件的注册、参数改写、流式注入、异常捕获 |
| `SandboxTest` / `DockerSandboxTest` | Local 与 Docker 两种沙箱模式的工具执行、快照恢复、隔离级别 |

## 版本路线图

### v1.0.2-M1（当前发布版本）

- 多智能体：有状态子 Agent（`agent_key` 分区 + 跨调用多轮记忆）
- 动态派生子 Agent（`spawn_subagent`）
- 子 Agent 广播中断与流式续跑
- 上下文压缩重构：五层链（可逆优先 + 唯一 LLM 兜底）、比例制预算（窗口锚定）、L5 收敛性强化（动态 tail 预算 + 重切滚动重摘要 + 400 联动线程修复）、全口径压力估算（工具 schema 静态开销计入门禁 + 真实 usage 校准偏差回灌）
- 延迟工具后台化：工具超时自动转后台（注解 / 接口 / 全局三级阈值）、占位闭合协议、恰好一次投递（开场注入 / wait_tasks / 空闲唤醒轮）、`agentx_background_task` 持久化与跨重启恢复、子 Agent 共享登记表

### v1.0.1-M2（历史版本）

- 沙箱常驻模式（`autoRelease`）与按容器名手动销毁（`destroyByName`）
- 沙箱宿主机目录挂载（`mount`），宿主机与沙箱文件双向实时互通
- 全链路 `user_id` 数据隔离（`agentx_trace` / `agentx_session` + 上下文压缩 offload 链路）
- Trace 统一 Span 模型（LLM / TOOL / COMPACT 一张表）
- `agentx_conversation` 8 个观测汇总列
- 沙箱命名工具（`ContainerNameUtil`）下沉通用包，`SandboxManager` 与 docker 实现解耦

### v1.0.1-M1（历史版本）

- 当前会话记忆三态模型（`original_messages` / `working_messages` / `offload_context`）
- 新增 `agentx_conversation` 表，独立记录调用边界
- 6 层渐进式上下文压缩 + `context_reload` 回溯，通过 `ContextCompactionHook` 按需接入主循环
- HITL 语义统一（审批类工具 / 输入类工具）
- 暂停恢复双表分工（`agentx_pause_state` + `agentx_session`）
- SubAgent 约束与父 Agent 会话边界明确
- 长期记忆：VectorStore 驱动，从 `original_messages` 异步抽取 → 去重合并 → 跨会话注入
- Hook 生命周期机制：7 个 Hook 事件覆盖全生命周期，Before* 干预输入 / After* 观测结果
- 沙箱隔离执行：Docker / Local 双后端，快照持久化与自动恢复，严格模式 fail-closed
- 可观测性：基于 OpenTelemetry 的 trace 输出，TracingHook 产出 Agent 调用链 span，ChatContentObservationHandler 补齐 LLM 内容，OTLP 导出对接 Opik / Langfuse 等平台

### v1.0.0-M2（历史版本）

- TodoWrite 任务追踪
- TraceAudit 追踪审计
- SubAgent 子代理
- 中断与恢复

### v1.0.0-M1（历史版本）

- ReAct Agent 引擎
- 同步调用与流式输出
- 统一工具调度
- 运行时参数注入
- 任务管理与执行控制
- 分层记忆体系
- Human-in-the-Loop
- 分阶段输出
- 内置工具能力集
- Skills 技能体系
- 思考模型适配
- DeepSeek-V4 兼容
- 异常处理与重试
- 上下文压缩（两层）
- ToolSearch 工具检索
- 结构化输出

### 规划中

- 对接第三方长期记忆平台
- RAG 增加关键词检索、混合检索功能
- AgentX 可观测性 web 平台：类似 Opik / Langfuse，更专注 Agent 调用链，基于 `agentx_trace` 的完整父子结构做细节更全面的展示

## License

This project is licensed under the [Apache License 2.0](LICENSE).
