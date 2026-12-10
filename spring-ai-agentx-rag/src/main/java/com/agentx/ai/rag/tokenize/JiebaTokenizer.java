package com.agentx.ai.rag.tokenize;

import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import com.huaban.analysis.jieba.JiebaSegmenter;
import com.huaban.analysis.jieba.WordDictionary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 基于 jieba 的中文分词器。
 *
 * <p>词典加载顺序：主词典（jieba 内置）→ 术语文件（每行一个词，可带词频）→ 编程注入的术语。
 * 术语写入用户词典后整词保留、不被切碎，错误码/型号/领域词建议全部注册。
 * 术语对写入分块与查询分词同时生效；已建好的索引不会被回溯重切。
 *
 * <p>注意：jieba 的词典是 JVM 级全局单例，多个 JiebaTokenizer 实例共享同一份词典，
 * 各实例注册的术语会相互可见，全局统一一份术语清单即可。
 *
 * @author bigchui
 */
public final class JiebaTokenizer implements Tokenizer {

    /**
     * 术语注入词频。给足高词频，保证术语在切分时优先整词胜出。
     */
    private static final double TERM_FREQUENCY = 100000.0;

    private final JiebaSegmenter segmenter = new JiebaSegmenter();
    private final List<String> terms;
    private final Path termFile;
    private boolean dictionaryLoaded;

    private JiebaTokenizer(Builder builder) {
        this.terms = List.copyOf(builder.terms);
        this.termFile = builder.termFile;
    }

    /**
     * 追加术语，对后续写入与查询分词立即生效。
     */
    public synchronized void addTerm(String term) {
        if (term == null || term.isBlank()) {
            return;
        }
        ensureDictionary();
        loadTerms(List.of(term));
    }

    @Override
    public List<String> tokenize(String text) {
        ensureDictionary();
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return segmenter.process(text, JiebaSegmenter.SegMode.SEARCH).stream()
                .map(token -> token.word.trim().toLowerCase())
                .filter(word -> !word.isEmpty())
                .toList();
    }

    private synchronized void ensureDictionary() {
        if (dictionaryLoaded) {
            return;
        }
        if (termFile != null) {
            WordDictionary.getInstance().loadUserDict(termFile, StandardCharsets.UTF_8);
        }
        loadTerms(terms);
        dictionaryLoaded = true;
    }

    /**
     * jieba 的 WordDictionary 只支持从文件加载用户词典，编程注入的术语
     * 先落临时文件再加载，加载完即删。
     */
    private static void loadTerms(List<String> terms) {
        if (terms.isEmpty()) {
            return;
        }
        Path file = null;
        try {
            file = Files.createTempFile("agentx-jieba-terms-", ".dic");
            List<String> lines = terms.stream()
                    .map(term -> term.trim() + " " + (long) TERM_FREQUENCY)
                    .toList();
            Files.write(file, lines, StandardCharsets.UTF_8);
            WordDictionary.getInstance().loadUserDict(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RagException(RagErrorCode.KEYWORD_INIT_FAILED, "jieba 术语注入失败", e);
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // 临时文件删除失败不影响主流程
                }
            }
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private final List<String> terms = new ArrayList<>();
        private Path termFile;

        /**
         * 注入自定义术语，整词保留不被切碎。
         */
        public Builder terms(String... terms) {
            if (terms != null) {
                for (String term : terms) {
                    if (term != null && !term.isBlank()) {
                        this.terms.add(term.trim());
                    }
                }
            }
            return this;
        }

        /**
         * 从文件批量加载术语，每行一个词，可带词频列（jieba 用户词典格式）。
         */
        public Builder termFile(Path termFile) {
            this.termFile = termFile;
            return this;
        }

        public JiebaTokenizer build() {
            return new JiebaTokenizer(this);
        }
    }
}
