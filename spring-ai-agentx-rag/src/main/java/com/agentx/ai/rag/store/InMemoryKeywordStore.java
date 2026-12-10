package com.agentx.ai.rag.store;

import com.agentx.ai.rag.common.MetadataKeys;
import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import com.agentx.ai.rag.tokenize.Tokenizer;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 内存关键词索引，测试与样例专用，不落盘、非线程安全。
 *
 * <p>倒排结构：词元 → chunkId 集合，命中数多的块排前，同分数保持写入顺序。
 * filterExpression 支持 eq / ne / in / nin / and / or，数值比较与 not 不支持。
 *
 * @author bigchui
 */
public final class InMemoryKeywordStore implements KeywordStore {

    private final Tokenizer tokenizer;
    private final Map<String, Document> documents = new LinkedHashMap<>();
    private final Map<String, Set<String>> inverted = new HashMap<>();
    private final Map<String, Set<String>> documentIndex = new HashMap<>();

    public InMemoryKeywordStore(Tokenizer tokenizer) {
        this.tokenizer = Objects.requireNonNull(tokenizer, "tokenizer");
    }

    @Override
    public void save(List<Document> documents) {
        if (documents == null) {
            return;
        }
        for (Document doc : documents) {
            if (doc == null || doc.getId() == null) {
                continue;
            }
            delete(doc.getId());
            this.documents.put(doc.getId(), doc);
            for (String token : tokenizer.tokenize(doc.getText())) {
                inverted.computeIfAbsent(token, key -> new LinkedHashSet<>()).add(doc.getId());
            }
            String documentId = asString(doc.getMetadata().get(MetadataKeys.DOCUMENT_ID));
            if (documentId != null) {
                documentIndex.computeIfAbsent(documentId, key -> new LinkedHashSet<>()).add(doc.getId());
            }
        }
    }

    @Override
    public void deleteByDocumentId(String documentId) {
        Set<String> chunkIds = documentIndex.remove(documentId);
        if (chunkIds == null) {
            return;
        }
        for (String chunkId : chunkIds) {
            delete(chunkId);
        }
    }

    @Override
    public List<Document> search(String query, int topK, Filter.Expression filterExpression) {
        Map<String, Long> matches = new HashMap<>();
        for (String token : tokenizer.tokenize(query)) {
            Set<String> chunkIds = inverted.get(token);
            if (chunkIds == null) {
                continue;
            }
            for (String chunkId : chunkIds) {
                matches.merge(chunkId, 1L, Long::sum);
            }
        }
        return matches.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(topK)
                .map(Map.Entry::getKey)
                .map(documents::get)
                .filter(Objects::nonNull)
                .filter(doc -> asPredicate(filterExpression).test(doc.getMetadata()))
                .toList();
    }

    private void delete(String chunkId) {
        if (documents.remove(chunkId) == null) {
            return;
        }
        for (Set<String> chunkIds : inverted.values()) {
            chunkIds.remove(chunkId);
        }
    }

    private java.util.function.Predicate<Map<String, Object>> asPredicate(Filter.Expression expression) {
        if (expression == null) {
            return metadata -> true;
        }
        return switch (expression.type()) {
            case EQ -> compare(expression, Objects::equals);
            case NE -> compare(expression, (actual, expected) -> !Objects.equals(actual, expected));
            case IN -> compare(expression, Objects::equals);
            case NIN -> metadata -> !asPredicate(new Filter.Expression(
                    Filter.ExpressionType.IN, expression.left(), expression.right())).test(metadata);
            case AND -> asPredicate((Filter.Expression) expression.left())
                    .and(asPredicate((Filter.Expression) expression.right()));
            case OR -> asPredicate((Filter.Expression) expression.left())
                    .or(asPredicate((Filter.Expression) expression.right()));
            default -> throw new RagException(RagErrorCode.RETRIEVE_FAILED,
                    "关键词检索不支持该过滤操作符: " + expression.type());
        };
    }

    private java.util.function.Predicate<Map<String, Object>> compare(Filter.Expression expression,
                                                                      java.util.function.BiPredicate<String, String> operator) {
        String field = ((Filter.Key) expression.left()).key();
        List<Object> values = ((Filter.Value) expression.right()).value() instanceof List<?> list
                ? List.copyOf(list)
                : List.of(((Filter.Value) expression.right()).value());
        List<String> expected = values.stream().map(String::valueOf).toList();
        return metadata -> {
            Object actual = metadata.get(field);
            return actual != null
                    && expected.stream().anyMatch(value -> operator.test(String.valueOf(actual), value));
        };
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }
}
