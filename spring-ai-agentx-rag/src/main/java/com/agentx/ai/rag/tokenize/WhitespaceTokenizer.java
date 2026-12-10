package com.agentx.ai.rag.tokenize;

import java.util.Arrays;
import java.util.List;

/**
 * 按非字母数字切分的英文/代码分词器。
 *
 * <p>适合纯英文内容或代码、错误码为主的语料；中文字符视为分隔符，中文语料不要使用。
 *
 * @author bigchui
 */
public final class WhitespaceTokenizer implements Tokenizer {

    @Override
    public List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.toLowerCase().split("[^\\p{Alnum}]+"))
                .filter(token -> !token.isEmpty())
                .toList();
    }
}
