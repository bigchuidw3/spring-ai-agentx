package com.agentx.ai.samples.rag;

import com.agentx.ai.rag.common.ContentType;
import com.agentx.ai.rag.parser.DocumentParser;
import com.agentx.ai.rag.parser.ParsedDocument;
import com.agentx.ai.rag.parser.ParsedDocumentMapper;
import com.agentx.ai.rag.parser.markdown.MarkdownDocumentParser;
import com.agentx.ai.rag.reader.LocalDocumentReader;
import com.agentx.ai.rag.reader.RawDocument;
import com.agentx.ai.rag.splitter.HeadingSplitter;
import com.agentx.ai.samples.TestConfig;
import org.springframework.ai.document.Document;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/**
 * Markdown 解析器测试。
 *
 * <p>验证 md 原文保留、本地图片引用提取为图片块、按标题切分父子块。
 * 直接运行 main 方法即可，也可传入自定义 md 路径。
 *
 * @author bigchui
 */
public class MarkdownParsingTest {

    private static final Path DEFAULT_SAMPLE_FILE = Path.of(System.getProperty("user.home"),
            "Downloads", "Claude Code Agent Skills 使用指南", "Claude Code Agent Skills 使用指南.md");

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));

        Path sampleFile = args.length > 0 ? Path.of(args[0]) : DEFAULT_SAMPLE_FILE;
        TestConfig.printTestHeader("Markdown Parsing Test");

        ParsedDocument parsed = parse(sampleFile);
        printParsedBlocks(parsed);
        testHeadingSplit(parsed);
    }

    private static ParsedDocument parse(Path sampleFile) {
        System.out.println("========== Markdown 文档解析 ==========");
        DocumentParser parser = MarkdownDocumentParser.builder().build();
        RawDocument rawDocument = new LocalDocumentReader(sampleFile).read();
        System.out.printf("文件=%s, bytes=%d%n", rawDocument.fileName(), rawDocument.content().length);
        return parser.parse(rawDocument);
    }

    private static void printParsedBlocks(ParsedDocument parsed) {
        System.out.printf("metadata: parserName=%s, imageCount=%s, imageReferenceCount=%s%n",
                parsed.metadata().get("parserName"),
                parsed.metadata().get("imageCount"),
                parsed.metadata().get("imageReferenceCount"));
        for (int i = 0; i < parsed.blocks().size(); i++) {
            var block = parsed.blocks().get(i);
            if (block.type() == ContentType.IMAGE) {
                System.out.printf("[%d] type=image, uri=%s, mediaType=%s, bytes=%d, caption=%s%n",
                        i, block.metadata().get("sourceImagePath"),
                        block.metadata().get("mediaType"),
                        block.binary() == null ? 0 : block.binary().length,
                        block.text());
            } else {
                System.out.printf("[%d] type=%s, textLen=%d%n",
                        i, block.type(), block.text().length());
            }
        }
        System.out.println();
    }

    private static void testHeadingSplit(ParsedDocument parsed) {
        System.out.println("========== HeadingSplitter 父子分块 ==========");
        List<Document> chunks = HeadingSplitter.builder()
                .maxHeadingLevel(2)
                .chunkSize(500)
                .overlap(50)
                .enableParentChild(true)
                .build()
                .split(new ParsedDocumentMapper().toDocuments(parsed));

        long parentCount = chunks.stream()
                .filter(c -> "parent".equals(c.getMetadata().get("chunkRole")))
                .count();
        long childCount = chunks.stream()
                .filter(c -> "child".equals(c.getMetadata().get("chunkRole")))
                .count();
        System.out.printf("父块=%d, 子块=%d, 总块=%d%n", parentCount, childCount, chunks.size());
    }
}
