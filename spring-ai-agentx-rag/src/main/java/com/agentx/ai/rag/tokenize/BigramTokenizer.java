package com.agentx.ai.rag.tokenize;

import java.util.ArrayList;
import java.util.List;

/**
 * CJK 二元切分（bigram）分词器，零依赖的中文兜底实现。
 *
 * <p>中文按相邻两字成词（单字成句时保留单字），英文与数字按连续串整体成词。
 * 不依赖词典，召回率尚可但精度弱于 jieba，适合不想引入 jieba 依赖的场景。
 *
 * @author bigchui
 */
public final class BigramTokenizer implements Tokenizer {

    private static final char CJK_START = 0x4E00;
    private static final char CJK_END = 0x9FFF;

    @Override
    public List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        char previousCjk = 0;
        for (char c : text.toLowerCase().toCharArray()) {
            if (Character.isLetterOrDigit(c) && (c < CJK_START || c > CJK_END)) {
                if (previousCjk != 0) {
                    tokens.add(String.valueOf(previousCjk));
                    previousCjk = 0;
                }
                word.append(c);
                continue;
            }
            flushWord(word, tokens);
            if (c >= CJK_START && c <= CJK_END) {
                if (previousCjk != 0) {
                    tokens.add(new String(new char[]{previousCjk, c}));
                }
                previousCjk = c;
            } else {
                previousCjk = 0;
            }
        }
        if (previousCjk != 0) {
            tokens.add(String.valueOf(previousCjk));
        }
        flushWord(word, tokens);
        return tokens;
    }

    private static void flushWord(StringBuilder word, List<String> tokens) {
        if (!word.isEmpty()) {
            tokens.add(word.toString());
            word.setLength(0);
        }
    }
}
