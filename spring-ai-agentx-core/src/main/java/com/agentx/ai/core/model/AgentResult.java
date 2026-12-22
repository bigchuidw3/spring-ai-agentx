package com.agentx.ai.core.model;

import com.agentx.ai.core.exception.AgentErrorCode;
import com.agentx.ai.core.exception.AgentException;

/**
 * Agent 执行结果。
 *
 * 可扩展的 sealed 接口，支持三种结果：
 * <ul>
 *   <li>{@link Completed} - 执行完成，包含最终答案</li>
 *   <li>{@link Paused} - 执行暂停，等待外部输入（Human-in-the-Loop）</li>
 *   <li>{@link Failed} - 执行失败（如 LLM 调用异常、重试耗尽等）</li>
 * </ul>
 *
 * @author bigchui
 *
 */
public sealed interface AgentResult permits AgentResult.Completed, AgentResult.Paused, AgentResult.Failed {

    /**
     * 执行完成。
     *
     * @param answer                最终答案文本（不含思考内容）
     * @param think                 思考内容（reasoning_content 或 &lt;think/&gt; 标签内内容），无思考时为 null
     * @param totalPromptTokens     本次调用累计输入 token（含上下文压缩的摘要调用消耗）
     * @param totalCompletionTokens 本次调用累计输出 token（含上下文压缩的摘要调用消耗）
     * @param conversationId        会话 ID，未传参时为 null
     * @param sessionId             本次执行对应的 agentx_session 主键 ID，未启用会话存储时为 0
     */
    record Completed(String answer, String think,
                     long totalPromptTokens, long totalCompletionTokens,
                     String conversationId, long sessionId) implements AgentResult {

        /**
         * 便捷构造：无思考。
         *
         * @param answer 最终答案文本
         */
        public Completed(String answer) {
            this(answer, null, 0, 0, null, 0);
        }

        /**
         * 兼容构造：未携带 token 与会话标识（旧调用路径）。
         *
         * @param answer 最终答案文本
         * @param think  思考内容
         */
        public Completed(String answer, String think) {
            this(answer, think, 0, 0, null, 0);
        }
    }

    /**
     * 执行暂停，等待外部输入。
     *
     * @param state 暂停状态，包含恢复所需的所有信息
     */
    record Paused(PauseState state) implements AgentResult {
    }

    /**
     * 执行失败（LLM 调用异常、重试耗尽等）。
     *
     * @param error                 错误信息
     * @param code                  错误码
     * @param totalPromptTokens     失败前已消耗的累计输入 token（并发拒绝等未进入执行的场景为 0）
     * @param totalCompletionTokens 失败前已消耗的累计输出 token
     * @param conversationId        会话 ID，未传参时为 null
     * @param sessionId             本次执行对应的 agentx_session 主键 ID，未进入执行或未启用会话存储时为 0
     */
    record Failed(String error, AgentErrorCode code,
                  long totalPromptTokens, long totalCompletionTokens,
                  String conversationId, long sessionId) implements AgentResult {

        /**
         * 兼容构造：未消耗 token 的失败（并发拒绝等未进入执行的场景）。
         *
         * @param error 错误信息
         * @param code  错误码
         */
        public Failed(String error, AgentErrorCode code) {
            this(error, code, 0, 0, null, 0);
        }
    }

    /**
     * 是否处于暂停状态。
     */
    default boolean isPaused() {
        return this instanceof Paused;
    }

    /**
     * 是否执行失败。
     */
    default boolean isFailed() {
        return this instanceof Failed;
    }

    /**
     * 获取思考内容。
     *
     * <p>仅在 {@link Completed} 时返回思考内容，可能为 null（模型未输出思考）。
     * 处于 {@link Paused} 或 {@link Failed} 状态时抛出异常。
     *
     * @return 思考内容，无思考时返回 null
     * @throws IllegalStateException 如果处于暂停或失败状态
     */
    default String think() {
        if (this instanceof Completed c) {
            return c.think();
        }
        if (this instanceof Paused) {
            throw new IllegalStateException("Agent 暂停中，请调用 resume() 继续对话");
        }
        if (this instanceof Failed f) {
            throw new AgentException(f.code(), f.error());
        }
        throw new IllegalStateException("未知结果类型: " + this);
    }

    /**
     * 获取最终答案。
     *
     * <p>仅在 {@link Completed} 时返回答案文本。
     * 处于 {@link Paused} 或 {@link Failed} 状态时抛出异常。
     *
     * @return 最终答案文本
     * @throws IllegalStateException 如果处于暂停或失败状态
     */
    default String answer() {
        if (this instanceof Completed c) {
            return c.answer();
        }
        if (this instanceof Paused) {
            throw new IllegalStateException("Agent 暂停中，请调用 resume() 继续对话");
        }
        if (this instanceof Failed f) {
            throw new AgentException(f.code(), f.error());
        }
        throw new IllegalStateException("未知结果类型: " + this);
    }
}
