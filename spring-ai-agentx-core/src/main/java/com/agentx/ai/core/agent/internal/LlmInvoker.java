package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.advisors.RequestLoggingAdvisor;
import com.agentx.ai.core.exception.AgentErrorCode;
import com.agentx.ai.core.exception.AgentException;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.tools.toolsearch.DeferredToolRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * LLM 调用器 — 负责同步 LLM 调用（含重试）和 ChatClient 每轮构建。
 *
 * <ul>
 *   <li>同步 LLM 调用 + 自动重试</li>
 *   <li>DeferredToolRegistry 场景下的 ChatClient 每轮重建</li>
 *   <li>HTTP 响应体提取（用于错误日志）</li>
 * </ul>
 *
 * @author bigchui
 */
public class LlmInvoker {

    private static final Logger log = LoggerFactory.getLogger(LlmInvoker.class);

    static final long RETRY_INTERVAL_MS = 10000;

    private final ChatClient chatClient;
    private final ChatModel chatModel;
    private final int maxRetries;
    private final List<Advisor> advisors;
    private final List<ToolCallback> alwaysLoadTools;
    private final DeferredToolRegistry deferredToolRegistry;
    private final DeferredToolRegistry.Session deferredToolSession;
    private final ObservationRegistry observationRegistry;

    public LlmInvoker(ChatClient chatClient, ChatModel chatModel,
                      int maxRetries, List<Advisor> advisors,
                      List<ToolCallback> alwaysLoadTools,
                      DeferredToolRegistry deferredToolRegistry,
                      DeferredToolRegistry.Session deferredToolSession,
                      ObservationRegistry observationRegistry) {
        this.chatClient = chatClient;
        this.chatModel = chatModel;
        this.maxRetries = maxRetries;
        this.advisors = advisors;
        this.alwaysLoadTools = alwaysLoadTools;
        this.deferredToolRegistry = deferredToolRegistry;
        this.deferredToolSession = deferredToolSession;
        this.observationRegistry = observationRegistry;
    }

    /**
     * 构建当前轮次可用的 ChatClient。
     * 当没有 deferredToolRegistry 时返回固定 ChatClient（向后兼容）；
     * 否则从当前 session 获取已发现工具，重建 ChatClient。
     */
    public ChatClient buildRoundChatClient() {
        if (deferredToolRegistry == null) {
            return chatClient;
        }

        List<ToolCallback> roundTools = new ArrayList<>();
        roundTools.addAll(alwaysLoadTools);
        roundTools.addAll(deferredToolSession.getActiveDeferredTools());
        roundTools.add(deferredToolSession.getToolSearchCallback());

        ChatClient.Builder clientBuilder = observationRegistry != null
                ? ChatClient.builder(chatModel, observationRegistry, null, null)
                : ChatClient.builder(chatModel);

        if (!advisors.isEmpty()) {
            clientBuilder.defaultAdvisors(advisors);
        }

        var toolOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(roundTools)
                .internalToolExecutionEnabled(false)
                .build();

        clientBuilder.defaultOptions(toolOptions);
        clientBuilder.defaultToolCallbacks(roundTools);

        return clientBuilder.build();
    }

    /**
     * 处理流式路径的重试/失败逻辑。
     * 统一 scheduleRound 和 forceFinalStream 中的 onErrorResume 重复代码。
     *
     * @param err                 异常
     * @param retryAttempt        当前重试次数
     * @param sink                事件接收器
     * @param retryAction         重试时执行的操作
     * @param logLabel            日志标识（如 "LLM stream error"）
     * @param onTerminalFailure   最终失败时（重试耗尽）的回调，在 sink.tryEmitComplete() 之前执行，
     *                            供调用方做终态落库（避免 doFinally 时序竞态）
     * @param completeEvent       最终失败时发射的 Complete 事件，携带调用方累计的 token 用量
     * @return Flux.empty() 供 onErrorResume 使用
     */
    public Flux<ChatResponse> handleStreamError(Throwable err, int retryAttempt,
                                                Sinks.Many<AgentStreamEvent> sink,
                                                Runnable retryAction, String logLabel,
                                                Runnable onTerminalFailure,
                                                Supplier<AgentStreamEvent.Complete> completeEvent) {
        if (retryAttempt < maxRetries) {
            String apiDetail = extractHttpResponseBody(err);
            log.warn("{} (attempt {}/{}), retrying in {}ms: {}{}",
                    logLabel, retryAttempt + 1, maxRetries, RETRY_INTERVAL_MS, err.getMessage(),
                    apiDetail != null ? "\nAPI Response: " + apiDetail : "", err);
            String retryMsg = "LLM 调用失败，正在重试 (" + (retryAttempt + 1) + "/" + maxRetries + ")";
            sink.tryEmitNext(new AgentStreamEvent.Error(
                    AgentErrorCode.LLM_CALL_FAILED, retryMsg, err.getMessage()));
            Schedulers.boundedElastic().schedule(retryAction, RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } else {
            String apiDetail = extractHttpResponseBody(err);
            log.error("{} failed after {} retries: {}{}",
                    logLabel, maxRetries, err.getMessage(),
                    apiDetail != null ? "\nAPI Response: " + apiDetail : "", err);
            // 在发射 Error/Complete 之前先做终态落库，避免 doFinally 时序竞态
            if (onTerminalFailure != null) {
                try {
                    onTerminalFailure.run();
                } catch (Exception e) {
                    log.warn("onTerminalFailure callback failed: {}", e.getMessage());
                }
            }
            String failMsg = "LLM 调用失败（已重试 " + maxRetries + " 次）";
            sink.tryEmitNext(new AgentStreamEvent.Error(
                    AgentErrorCode.LLM_CALL_FAILED, failMsg, err.getMessage()));
            sink.tryEmitNext(completeEvent != null ? completeEvent.get() : new AgentStreamEvent.Complete());
            sink.tryEmitComplete();
        }
        return Flux.empty();
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    /**
     * 判断异常是否为上下文超限类错误（400 prompt too long / context_length_exceeded）。
     * 此类错误重试必然复现，调用方应在重试前强制执行一次上下文压缩。
     */
    public static boolean isContextLengthError(Throwable err) {
        Throwable current = err;
        while (current != null) {
            if (containsContextLengthSignal(current.getMessage())
                    || containsContextLengthSignal(extractHttpResponseBody(current))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean containsContextLengthSignal(String text) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase();
        return lower.contains("context_length_exceeded")
                || lower.contains("context length")
                || lower.contains("prompt is too long")
                || lower.contains("maximum context length")
                || lower.contains("input length exceeds")
                || lower.contains("reduce the length");
    }

    /**
     * 获取最近一次请求的完整入参 JSON。流失败时 advisor context 可能尚未写入，
     * 从 RequestLoggingAdvisor 直接读取（请求发出前已写入）。
     */
    public String getLastRequestJson() {
        for (Advisor advisor : advisors) {
            if (advisor instanceof RequestLoggingAdvisor rla) {
                return rla.getLastRequestJson();
            }
        }
        return null;
    }

    /**
     * 从异常链中提取 HTTP 响应体。
     */
    private static String extractHttpResponseBody(Throwable err) {
        Throwable current = err;
        while (current != null) {
            if (current instanceof WebClientResponseException webErr) {
                String body = webErr.getResponseBodyAsString();
                if (body != null && !body.isEmpty()) {
                    return body;
                }
            }
            current = current.getCause();
        }
        return null;
    }
}
