package com.agentx.ai.rag.parser.markdown;

import com.agentx.ai.rag.asset.DocumentAssetStore;
import com.agentx.ai.rag.common.ContentType;
import com.agentx.ai.rag.common.ImageReferences;
import com.agentx.ai.rag.common.MetadataKeys;
import com.agentx.ai.rag.exception.RagErrorCode;
import com.agentx.ai.rag.exception.RagException;
import com.agentx.ai.rag.parser.DocumentParser;
import com.agentx.ai.rag.parser.ParsedBlock;
import com.agentx.ai.rag.parser.ParsedDocument;
import com.agentx.ai.rag.parser.image.ChatModelImageDescriber;
import com.agentx.ai.rag.parser.image.ImageDescriber;
import com.agentx.ai.rag.parser.image.ImageMediaTypes;
import com.agentx.ai.rag.parser.image.ImagePostProcessor;
import com.agentx.ai.rag.reader.RawDocument;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Markdown 文档解析器。
 *
 * <p>保留完整 Markdown 原文（标题标记原样输出，供按标题分块），并扫描
 * 图片引用：本地图片读出二进制生成图片块，远程 URL 引用保持原样。
 * 图片块统一经 {@link ImagePostProcessor} 落地资产和生成语义描述。
 *
 * @author bigchui
 */
@Slf4j
public final class MarkdownDocumentParser implements DocumentParser {

    public static final int DEFAULT_IMAGE_WORKERS = 4;

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(".md", ".markdown");

    private static final String IMAGE_DATA_PREFIX = "data:";

    private final Path baseDir;
    private final ImagePostProcessor imagePostProcessor;
    private final boolean enableImageUnderstanding;

    private MarkdownDocumentParser(Builder builder) {
        this.baseDir = builder.baseDir;
        this.enableImageUnderstanding = builder.enableImageUnderstanding;
        this.imagePostProcessor = new ImagePostProcessor(
                builder.assetStore,
                imageDescriber(builder),
                builder.imageWorkers
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public boolean supports(String fileName) {
        return SUPPORTED_EXTENSIONS.contains(extension(fileName));
    }

    @Override
    public ParsedDocument parse(byte[] content, String fileName) {
        return doParse(content, fileName, baseDir);
    }

    @Override
    public ParsedDocument parse(RawDocument rawDocument) {
        Objects.requireNonNull(rawDocument, "rawDocument");
        ParsedDocument parsed = doParse(
                rawDocument.content(),
                rawDocument.fileName(),
                resolveBaseDir(rawDocument.metadata()));

        Map<String, Object> metadata = new LinkedHashMap<>(rawDocument.metadata());
        metadata.putIfAbsent(MetadataKeys.FILE_NAME, rawDocument.fileName());
        metadata.putAll(parsed.metadata());
        return new ParsedDocument(parsed.fileName(), parsed.blocks(), metadata);
    }

    private ParsedDocument doParse(byte[] content, String fileName, Path contextBaseDir) {
        Objects.requireNonNull(content, "content");
        if (!supports(fileName)) {
            throw new RagException(RagErrorCode.UNSUPPORTED_DOCUMENT_TYPE,
                    "Markdown 解析器不支持文件类型: " + fileName);
        }
        if (content.length == 0) {
            throw new RagException(RagErrorCode.DOCUMENT_PARSE_FAILED, "文件内容为空: " + fileName);
        }

        String markdown = new String(content, StandardCharsets.UTF_8);
        List<ParsedBlock> blocks = new ArrayList<>();
        blocks.add(ParsedBlock.text(markdown));
        blocks.addAll(imageBlocks(markdown, contextBaseDir));

        ParsedDocument document = new ParsedDocument(fileName, blocks, metadata(fileName));
        return imagePostProcessor.process(UUID.randomUUID().toString(), document);
    }

    /**
     * 把 Markdown 图片引用转成图片块。本地图片读二进制，远程 URL 与 data URI
     * 不下载、保持原样引用；文件缺失或不可读时跳过并告警，不阻断整体解析。
     */
    private List<ParsedBlock> imageBlocks(String markdown, Path contextBaseDir) {
        Set<String> seenUris = new LinkedHashSet<>();
        List<ParsedBlock> blocks = new ArrayList<>();
        for (ImageReferences.ImageReference reference : ImageReferences.find(markdown)) {
            String uri = ImageReferences.normalizeUri(reference.uri());
            if (uri.isBlank() || !seenUris.add(uri) || isRemoteUri(uri) || escapesBaseDir(uri)) {
                continue;
            }

            Path imagePath = resolveImagePath(uri, contextBaseDir);
            if (imagePath == null) {
                continue;
            }
            byte[] binary = readImage(imagePath, uri);
            if (binary == null) {
                continue;
            }

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("sourceImagePath", uri);
            metadata.put("mediaType", ImageMediaTypes.fromFileName(uri));
            blocks.add(new ParsedBlock(ContentType.IMAGE, reference.alt(), binary, metadata));
        }
        return blocks;
    }

    private boolean isRemoteUri(String uri) {
        String lowerUri = uri.toLowerCase(Locale.ROOT);
        return lowerUri.startsWith("http://") || lowerUri.startsWith("https://")
                || lowerUri.startsWith(IMAGE_DATA_PREFIX);
    }

    /**
     * 图片引用必须是文档目录内的合法路径，越界（../）或非法路径不支持，跳过并告警。
     */
    private boolean escapesBaseDir(String uri) {
        Path path;
        try {
            path = Path.of(uri).normalize();
        } catch (InvalidPathException e) {
            log.warn("Markdown 图片引用路径非法，跳过: uri={}", uri);
            return true;
        }
        if (path.startsWith("..")) {
            log.warn("Markdown 图片引用越出文档目录，跳过: uri={}", uri);
            return true;
        }
        return false;
    }

    private Path resolveImagePath(String uri, Path contextBaseDir) {
        Path candidate = Path.of(uri);
        if (candidate.isAbsolute()) {
            return candidate;
        }
        Path root = contextBaseDir != null ? contextBaseDir : baseDir;
        if (root == null) {
            log.warn("Markdown 相对图片引用缺少基准目录，跳过: uri={}", uri);
            return null;
        }
        return root.resolve(candidate);
    }

    private byte[] readImage(Path imagePath, String uri) {
        try {
            return Files.readAllBytes(imagePath);
        } catch (Exception e) {
            log.warn("Markdown 图片读取失败，跳过该引用: uri={}, path={}", uri, imagePath);
            return null;
        }
    }

    /**
     * 相对图片引用的基准目录：显式配置优先，否则取 RawDocument sourceUri 的父目录。
     */
    private Path resolveBaseDir(Map<String, Object> metadata) {
        if (baseDir != null) {
            return baseDir;
        }
        String sourceUri = stringValue(metadata.get("sourceUri"));
        if (sourceUri.isBlank()) {
            return null;
        }
        try {
            Path sourcePath = Path.of(URI.create(sourceUri));
            Path parent = sourcePath.getParent();
            return parent == null ? null : parent;
        } catch (IllegalArgumentException e) {
            log.warn("RawDocument sourceUri 非法，相对图片引用无法定位: sourceUri={}", sourceUri);
            return null;
        }
    }

    private String stringValue(Object value) {
        return value == null ? "" : value.toString();
    }

    private LinkedHashMap<String, Object> metadata(String fileName) {
        LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(MetadataKeys.FILE_NAME, fileName);
        metadata.put(MetadataKeys.CONTENT_TYPE, ContentType.TEXT.code());
        metadata.put("parserName", "Markdown");
        metadata.put("imageUnderstandingEnabled", enableImageUnderstanding);
        return metadata;
    }

    private static ImageDescriber imageDescriber(Builder builder) {
        if (!builder.enableImageUnderstanding) {
            return null;
        }
        return builder.imageDescriber == null
                ? new ChatModelImageDescriber(builder.imageChatModel)
                : builder.imageDescriber;
    }

    private static String extension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0 || dotIndex == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dotIndex).toLowerCase(Locale.ROOT);
    }

    public static final class Builder {

        private Path baseDir;
        private boolean enableImageUnderstanding;
        private ChatModel imageChatModel;
        private ImageDescriber imageDescriber;
        private int imageWorkers = DEFAULT_IMAGE_WORKERS;
        private DocumentAssetStore assetStore;

        /**
         * 相对图片引用的基准目录。不设置时优先取 RawDocument sourceUri 的父目录。
         */
        public Builder baseDir(Path baseDir) {
            this.baseDir = baseDir;
            return this;
        }

        public Builder enableImageUnderstanding(boolean enableImageUnderstanding) {
            this.enableImageUnderstanding = enableImageUnderstanding;
            return this;
        }

        public Builder imageChatModel(ChatModel imageChatModel) {
            this.imageChatModel = imageChatModel;
            return this;
        }

        public Builder imageDescriber(ImageDescriber imageDescriber) {
            this.imageDescriber = imageDescriber;
            return this;
        }

        public Builder imageWorkers(int imageWorkers) {
            this.imageWorkers = imageWorkers;
            return this;
        }

        public Builder assetStore(DocumentAssetStore assetStore) {
            this.assetStore = assetStore;
            return this;
        }

        public MarkdownDocumentParser build() {
            validate();
            return new MarkdownDocumentParser(this);
        }

        private void validate() {
            if (imageWorkers <= 0) {
                throw new RagException(RagErrorCode.PARSER_CONFIG_INVALID, "imageWorkers 必须大于 0");
            }
            if (enableImageUnderstanding) {
                if (imageDescriber == null) {
                    Objects.requireNonNull(imageChatModel,
                            "开启图片语义理解时 imageChatModel 或 imageDescriber 不能为空");
                }
                if (imageDescriber != null && imageChatModel != null) {
                    throw new RagException(RagErrorCode.PARSER_CONFIG_INVALID,
                            "imageDescriber 与 imageChatModel 只能配置其中一个");
                }
            }
        }
    }
}
