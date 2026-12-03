package com.agentx.ai.core.context;

/**
 * 上下文物理无解异常。
 * <p>
 * System 段或用户消息本身即达到压缩预算门禁时，「门禁通过 → 输出必然达标」的不变式
 * 在数学上不可能成立——任何压缩算法都无法收敛，属于配置或输入层面的物理问题：
 * <ul>
 *   <li>System 段超限：agent 定义过大，应精简提示词或更换更大窗口的模型；</li>
 *   <li>单条用户消息超限：输入本身超出预算，应在应用层引导走文件上传 / 分片读取工具。</li>
 * </ul>
 * 抛出后调用方应终止本轮对话并向上层透出明确错误，而不是发送注定超窗的请求。
 *
 * @author bigchui
 */
public class ContextOverflowException extends RuntimeException {

    public ContextOverflowException(String message) {
        super(message);
    }
}
