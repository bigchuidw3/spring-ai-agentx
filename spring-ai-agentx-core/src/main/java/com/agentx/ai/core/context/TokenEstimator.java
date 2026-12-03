package com.agentx.ai.core.context;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Token 估算工具（无外部 tokenizer 依赖的轻量近似）。
 * <p>
 * 实际 token 数只能在调用返回后从 usage 拿到，而压缩在调用前触发，只能估算。
 * 系数在官方 prose 口径（DeepSeek：1 中文字符 ≈ 0.6 token、1 英文字符 ≈ 0.3 token）基础上
 * 取偏严值（0.7 / 3.0 字符/token）：压缩链面对的内容以工具结果（代码/JSON/日志）为主，
 * 真实分词密度高于 prose；每条消息固定开销与 agentscope 对齐。
 * 估算略低于真实值时可被校准偏差一次性补齐（自愈）；系统性高估反而会让门禁
 * 永久性提前压缩（偏差只增不减，负向补偿不了），因此系数不刻意偏高、只做密度修正。
 *
 * @author bigchui
 *
 */
public final class TokenEstimator {

    private static final Logger log = LoggerFactory.getLogger(TokenEstimator.class);

    /**
     * 英文估算比率：约 3.0 字符 = 1 token（DeepSeek 官方 prose 口径为 3.3，
     * 但压缩链面对的内容以工具结果为主——代码/JSON/日志的真实分词密度高于 prose，取偏严值）
     */
    private static final double CHARS_PER_TOKEN_EN = 3.0;
    /**
     * 中文估算比率：约 1.43 字符 = 1 token（官方 prose 口径为 0.6 token/字，
     * 混合日志/界面文案等场景实测偏高，取 0.7 token/字偏严值）
     */
    private static final double CHARS_PER_TOKEN_CJK = 1.0 / 0.7;
    /**
     * 每条消息的固定开销（role 标记、JSON 字段名、换行等，对齐 agentscope 的 12）。
     */
    private static final int PER_MESSAGE_OVERHEAD = 12;

    /**
     * assistant 消息 metadata 中思考链字段的兼容 key（框架命名与 DeepSeek 原生命名）。
     */
    private static final List<String> REASONING_KEYS = List.of("reasoningContent", "reasoning_content");

    private TokenEstimator() {
    }

    /**
     * 估算消息列表的总 token 数。
     */
    public static int estimateTokens(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int cjkCount = 0;
        int nonCjkCount = 0;
        for (Message msg : messages) {
            int[] counts = countChars(msg);
            cjkCount += counts[0];
            nonCjkCount += counts[1];
        }
        int tokens = tokensFromCounts(cjkCount, nonCjkCount);
        // 每条消息的 special tokens 固定开销（role 标记等），未计入文本估算
        tokens += messages.size() * PER_MESSAGE_OVERHEAD;
        log.debug("Token estimation: cjkChars={}, nonCjkChars={}, estimatedTokens={}, messages={}",
                cjkCount, nonCjkCount, tokens, messages.size());
        return tokens;
    }

    /**
     * 估算单条消息的 token 数（避免循环里装箱成 List）。
     */
    public static int estimateTokens(Message message) {
        if (message == null) {
            return 0;
        }
        int[] counts = countChars(message);
        return tokensFromCounts(counts[0], counts[1]);
    }

    /**
     * 估算纯文本的 token 数。
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int[] counts = count(text);
        return tokensFromCounts(counts[0], counts[1]);
    }

    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper();

    /**
     * 估算单个工具定义的 schema token 开销（wire 格式：name/description/inputSchema
     * 组装为 JSON 后整体估算，字段名包装自然计入）。
     * inputSchema 解析失败时退化为文本拼接 + 16 包装开销。
     */
    public static int estimateToolSchema(ToolDefinition def) {
        try {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put("type", "function");
            wire.put("name", def.name());
            wire.put("description", def.description());
            wire.put("parameters", SCHEMA_MAPPER.readValue(def.inputSchema(),
                    new TypeReference<Map<String, Object>>() {
                    }));
            return estimateTokens(SCHEMA_MAPPER.writeValueAsString(wire));
        } catch (Exception e) {
            String text = def.name() + "\n" + stringOrEmpty(def.description())
                    + "\n" + stringOrEmpty(def.inputSchema());
            // 16 = wire 格式包装的每工具固定开销（序列化失败时的兜底口径）
            return 16 + estimateTokens(text);
        }
    }

    private static String stringOrEmpty(String s) {
        return s != null ? s : "";
    }

    private static int tokensFromCounts(int cjkCount, int nonCjkCount) {
        // 向上取整，无全局安全系数：略低估由 usage 校准偏差一次性补齐（自愈），
        // 系统性高估无法补偿（偏差只增不减），会让门禁永久性提前压缩
        return (int) Math.ceil(cjkCount / CHARS_PER_TOKEN_CJK + nonCjkCount / CHARS_PER_TOKEN_EN);
    }

    /**
     * 统计单条消息的中文字符数和非中文字符数。
     *
     * @param message 消息
     * @return [cjkCount, nonCjkCount]
     */
    private static int[] countChars(Message message) {
        int cjk = 0;
        int nonCjk = 0;

        if (message instanceof SystemMessage sm) {
            int[] c = count(sm.getText());
            cjk += c[0];
            nonCjk += c[1];
        } else if (message instanceof UserMessage um) {
            int[] c = count(um.getText());
            cjk += c[0];
            nonCjk += c[1];
        } else if (message instanceof AssistantMessage am) {
            int[] c = count(am.getText());
            cjk += c[0];
            nonCjk += c[1];
            // 思考链（reasoning）：DeepSeek 等思考模型把 reasoning_content 随 assistant 历史回传 API，
            // 属于真实请求压力的一部分，必须计入估算（每轮累积，漏算会让门禁系统性低估且偏差逐轮放大）
            for (String key : REASONING_KEYS) {
                Object rc = am.getMetadata() != null ? am.getMetadata().get(key) : null;
                if (rc instanceof String s && !s.isEmpty()) {
                    int[] cr = count(s);
                    cjk += cr[0];
                    nonCjk += cr[1];
                    break;
                }
            }
            if (am.getToolCalls() != null) {
                for (AssistantMessage.ToolCall tc : am.getToolCalls()) {
                    int[] cn = count(tc.name());
                    cjk += cn[0];
                    nonCjk += cn[1];
                    int[] ca = count(tc.arguments());
                    cjk += ca[0];
                    nonCjk += ca[1];
                }
            }
        } else if (message instanceof ToolResponseMessage trm) {
            for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
                int[] c = count(resp.responseData());
                cjk += c[0];
                nonCjk += c[1];
            }
        } else {
            int[] c = count(message.toString());
            cjk += c[0];
            nonCjk += c[1];
        }

        return new int[]{cjk, nonCjk};
    }

    /**
     * 统计字符串中的中文字符数和非中文字符数。
     * <p>
     * CJK 统一汉字范围：\u4E00-\u9FFF（基本汉字）
     * 扩展覆盖：\u3400-\u4DBF（扩展A）、\uF900-\uFAFF（兼容汉字）
     *
     * @param s 字符串
     * @return [cjkCount, nonCjkCount]
     */
    private static int[] count(String s) {
        if (s == null || s.isEmpty()) {
            return new int[]{0, 0};
        }
        int cjk = 0;
        int nonCjk = 0;
        for (int i = 0; i < s.length(); i++) {
            if (isCJK(s.charAt(i))) {
                cjk++;
            } else {
                nonCjk++;
            }
        }
        return new int[]{cjk, nonCjk};
    }

    /**
     * 判断字符是否为 CJK（中日韩）字符。
     */
    private static boolean isCJK(char ch) {
        return (ch >= '\u4E00' && ch <= '\u9FFF')   // 基本汉字
                || (ch >= '\u3400' && ch <= '\u4DBF') // 扩展A
                || (ch >= '\uF900' && ch <= '\uFAFF') // 兼容汉字
                || (ch >= '\u2E80' && ch <= '\u2EFF') // CJK 部首补充
                || (ch >= '\u3000' && ch <= '\u303F') // CJK 符号和标点
                || (ch >= '\uFF00' && ch <= '\uFFEF') // 半角/全角字符
                || (ch >= '\u3040' && ch <= '\u309F') // 平假名
                || (ch >= '\u30A0' && ch <= '\u30FF');// 片假名
    }
}
