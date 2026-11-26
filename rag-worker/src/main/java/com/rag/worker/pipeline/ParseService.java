package com.rag.worker.pipeline;

import com.rag.worker.infrastructure.ocr.OcrService;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.entity.ModelEntity;
import com.rag.worker.infrastructure.storage.ObjectStorage;
import com.rag.worker.infrastructure.llm.VisionClient;
import com.rag.worker.pipeline.pdf.PdfLayoutExtractor;
import com.rag.worker.pipeline.pdf.PdfTableContinuation;
import com.rag.worker.pipeline.table.TableModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.usermodel.Paragraph;
import org.apache.poi.hwpf.usermodel.Range;
import org.apache.poi.hwpf.usermodel.Table;
import org.apache.poi.hwpf.usermodel.TableCell;
import org.apache.poi.hwpf.usermodel.TableRow;
import org.apache.poi.ooxml.util.SAXHelper;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.openxml4j.opc.PackagePart;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.springframework.stereotype.Service;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;

import javax.imageio.ImageIO;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 多格式解析（spec 4.1）：MD/TXT/CSV/JSON/常见代码文件直读；DOCX/XLSX 用 POI；
 * PDF 文本层 + 扫描页 OCR；图片同时提取 OCR 文字与视觉描述（可用时）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ParseService {

    /**
     * 解析页：text 为页文本，spans 记录版面块在 text 中的字符区间与 bbox（ISSUE RAG-007）。
     * 非 PDF 或纯文本解析没有版面信息时 spans 为空，切片元数据只保留页码。
     */
    public record RawPage(int page, String text, List<BlockSpan> spans) {

        public RawPage(int page, String text) {
            this(page, text, List.of());
        }
    }

    /**
     * 版面块在页文本中的区间 [start, end)：blockId 形如 p3-b2（页-块，1 起），
     * kind 为该块的语义类别，供切片阶段写入 chunk 的 bbox / source_id / block_type。
     */
    public record BlockSpan(int start, int end, String blockId, BBox bbox,
                            PdfLayoutExtractor.BlockKind kind) {

        public BlockSpan(int start, int end, String blockId, BBox bbox) {
            this(start, end, blockId, bbox, PdfLayoutExtractor.BlockKind.PARAGRAPH);
        }
    }

    /** 按纯文本直读、无需专用解析器的扩展名（与上传白名单 / ChunkStrategyRouter 保持一致）。 */
    private static final Set<String> TEXT_EXTS = Set.of(
            "txt", "md", "json", "sql", "xml", "yml", "yaml", "properties", "log", "ini", "conf",
            "java", "py", "go", "js", "jsx", "ts", "tsx", "sh");

    /** Excel 单元格显示格式化（日期/金额/编号按单元格格式输出，避免变成浮点串）。 */
    private static final DataFormatter FORMATTER = new DataFormatter();
    /** WordprocessingML 命名空间：只处理该命名空间的元素，跳过绘图/数学等无关节点。 */
    private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    /** Word 标题样式识别：heading 1 / 标题 1。 */
    private static final Pattern HEADING_PATTERN = Pattern.compile("(?i)(?:heading|标题)\\s*(\\d)");
    /** Word 单文档最大提取字符数，超出截断并告警。 */
    private static final int MAX_DOCX_CHARS = 8_000_000;
    /** .doc（HWPF）单文档最大提取字符数，超出截断并告警。 */
    private static final int MAX_DOC_CHARS = 8_000_000;
    /** Excel 流式渲染窗口：每积累这么多行就渲染并释放，堆占用只与窗口大小相关。 */
    private static final int XLSX_WINDOW_ROWS = 2000;
    /** 单文档最多扫描的 Excel 行数，超出截断并告警。 */
    private static final int MAX_XLSX_ROWS = 200_000;
    /** 单文档最多渲染的 Excel 字符数，超出截断并告警。 */
    private static final int MAX_XLSX_CHARS = 8_000_000;
    /** 单 Sheet 最大列数，防御异常 dimension/稀疏远端列导致逐列填充爆内存。 */
    private static final int MAX_XLSX_COLS = 1024;
    /** 预扫描最多处理的合并区域数量。 */
    private static final int MAX_XLSX_MERGES = 10_000;
    /** 合并区域展开上限（覆盖格子登记量），超大合并只保留起点不展开。 */
    private static final long MAX_XLSX_MERGE_AREA = 100_000L;

    /**
     * PDF 图片素材：page 从 0 起，png 为归一化后的 PNG 字节，hash 为前 8 位 SHA-256（去重与命名）。
     * pageSnapshot=true 表示整页截图（矢量图兜底），文本层已单独抽取，无需再做 OCR。
     */
    public record RawImage(int page, int width, int height, byte[] png, String hash, boolean pageSnapshot) {
    }

    public record ParseOutcome(List<RawPage> pages, List<String> warnings, List<RawImage> images) {

        public ParseOutcome(List<RawPage> pages, List<String> warnings) {
            this(pages, warnings, new ArrayList<>());
        }
    }

    private final ObjectStorage minio;
    private final OcrService ocrService;
    private final VisionClient visionClient;

    public ParseOutcome parse(DocumentEntity doc, ModelEntity vision) {
        String ext = extOf(doc.getFileName());
        // Excel/Word 走流式：先落临时文件再逐 Sheet / 逐段落事件解析，避免整包 byte[] 与 POI 对象树同时驻留堆内存
        if ("xlsx".equals(ext)) {
            return parseXlsx(doc);
        }
        if ("docx".equals(ext)) {
            return parseDocx(doc);
        }
        if ("doc".equals(ext)) {
            return parseDoc(doc);
        }
        byte[] bytes;
        try (var in = minio.download(doc.getObjectKey())) {
            bytes = in.readAllBytes();
        } catch (Exception e) {
            throw new IllegalStateException("文件下载失败: " + e.getMessage(), e);
        }
        return switch (ext) {
            case "csv" -> parseCsv(bytes);
            case "pdf" -> parsePdf(doc, vision, bytes);
            case "html", "htm" -> parseHtml(bytes);
            case "png", "jpg", "jpeg" -> parseImage(doc, vision, bytes, ext);
            default -> {
                if (TEXT_EXTS.contains(ext)) {
                    yield plainText(bytes);
                }
                throw new NonRetryableException("不支持的文件类型: " + ext);
            }
        };
    }

    private ParseOutcome plainText(byte[] bytes) {
        return new ParseOutcome(
                List.of(new RawPage(0, new String(bytes, StandardCharsets.UTF_8))), new ArrayList<>());
    }

    /** CSV 转为 Markdown 表格，首行作为表头；解析异常时回退为纯文本。 */
    private ParseOutcome parseCsv(byte[] bytes) {
        String raw = new String(bytes, StandardCharsets.UTF_8);
        if (raw.startsWith("\uFEFF")) {
            raw = raw.substring(1);
        }
        List<List<String>> rows = parseCsvRows(raw);
        if (rows.isEmpty()) {
            return plainText(bytes);
        }
        int cols = rows.stream().mapToInt(List::size).max().orElse(0);
        if (cols == 0) {
            return plainText(bytes);
        }
        List<List<TableModel.Cell>> grid = new ArrayList<>();
        for (List<String> row : rows) {
            List<TableModel.Cell> cells = new ArrayList<>(cols);
            for (int i = 0; i < cols; i++) {
                cells.add(TableModel.Cell.of(i < row.size() ? row.get(i) : ""));
            }
            grid.add(cells);
        }
        String markdown = new TableModel(null, 0, grid).toMarkdown();
        return new ParseOutcome(List.of(new RawPage(0, markdown)), new ArrayList<>());
    }

    /** 最小 RFC4180 CSV 解析：支持双引号包裹、引号转义与字段内换行。 */
    private List<List<String>> parseCsvRows(String raw) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < raw.length() && raw.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < raw.length() && raw.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(cell.toString());
                cell.setLength(0);
                if (!(row.size() == 1 && row.get(0).isBlank())) {
                    rows.add(row);
                }
                row = new ArrayList<>();
            } else {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    /**
     * Word 流式解析：对象存储 → 临时文件 → StAX 逐段落/表格解析 word/document.xml，
     * 只保留提取出的 Markdown 文本，不再构建 XWPFDocument 全量对象树。
     */
    private ParseOutcome parseDocx(DocumentEntity doc) {
        Path tmp = null;
        try (InputStream in = minio.download(doc.getObjectKey())) {
            tmp = Files.createTempFile("rag-docx-", ".docx");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            List<String> warnings = new ArrayList<>();
            String markdown;
            try (OPCPackage pkg = OPCPackage.open(tmp.toFile(), PackageAccess.READ)) {
                markdown = docxBodyMarkdown(pkg, docxStyleNames(pkg), warnings);
            }
            List<RawPage> pages = new ArrayList<>();
            pages.add(new RawPage(0, markdown));
            return new ParseOutcome(pages, warnings);
        } catch (Exception e) {
            throw new IllegalStateException("Word 解析失败: " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响解析结果
                }
            }
        }
    }

    /** 样式表：styleId → 样式名，用于识别 heading N / 标题 N 标题层级。 */
    private static Map<String, String> docxStyleNames(OPCPackage pkg) throws Exception {
        Map<String, String> names = new HashMap<>();
        PackagePart part = docxPart(pkg, "/word/styles.xml");
        if (part == null) {
            return names;
        }
        try (InputStream in = part.getInputStream()) {
            XMLStreamReader xml = wmlReader(in);
            String id = null;
            while (xml.hasNext()) {
                if (xml.next() != XMLStreamReader.START_ELEMENT || !W_NS.equals(xml.getNamespaceURI())) {
                    continue;
                }
                if ("style".equals(xml.getLocalName())) {
                    id = xml.getAttributeValue(W_NS, "styleId");
                } else if ("name".equals(xml.getLocalName()) && id != null) {
                    String name = xml.getAttributeValue(W_NS, "val");
                    if (name != null) {
                        names.put(id, name);
                    }
                }
            }
            xml.close();
        }
        return names;
    }

    /**
     * 正文流式解析：段落按标题层级输出 Markdown 标题，表格经 {@link TableModel} 统一渲染。
     * 状态机只保留当前段落/单元格与当前表格网格，内存与文档长度线性无关。
     */
    private static String docxBodyMarkdown(OPCPackage pkg, Map<String, String> styles,
                                           List<String> warnings) throws Exception {
        PackagePart part = docxPart(pkg, "/word/document.xml");
        if (part == null) {
            throw new IllegalStateException("Word 文档缺少正文部件");
        }
        StringBuilder out = new StringBuilder();
        Deque<DocxTable> tables = new ArrayDeque<>();
        StringBuilder para = null;
        String paraStyle = null;
        Integer outlineLvl = null;
        int depth = 0;
        int paraDepth = -1;
        int textDepth = -1;
        try (InputStream in = part.getInputStream()) {
            XMLStreamReader xml = wmlReader(in);
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamReader.START_ELEMENT) {
                    depth++;
                    if (!W_NS.equals(xml.getNamespaceURI())) {
                        continue;
                    }
                    switch (xml.getLocalName()) {
                        case "tbl" -> tables.push(new DocxTable(depth));
                        case "tr" -> {
                            DocxTable table = tables.peek();
                            if (table != null && depth == table.tblDepth + 1) {
                                table.row = new ArrayList<>();
                                table.trDepth = depth;
                            }
                        }
                        case "tc" -> {
                            DocxTable table = tables.peek();
                            if (table != null && table.row != null && depth == table.trDepth + 1) {
                                table.cell = new StringBuilder();
                                table.cellSpan = 1;
                                table.tcDepth = depth;
                            }
                        }
                        case "gridSpan" -> {
                            DocxTable table = tables.peek();
                            if (table != null && table.cell != null) {
                                Integer span = intAttr(xml, "val");
                                if (span != null && span > 0) {
                                    table.cellSpan = span;
                                }
                            }
                        }
                        case "p" -> {
                            if (tables.isEmpty()) {
                                para = new StringBuilder();
                                paraStyle = null;
                                outlineLvl = null;
                                paraDepth = depth;
                            }
                        }
                        case "pStyle" -> {
                            if (para != null) {
                                paraStyle = xml.getAttributeValue(W_NS, "val");
                            }
                        }
                        case "outlineLvl" -> {
                            if (para != null) {
                                outlineLvl = intAttr(xml, "val");
                            }
                        }
                        case "t" -> {
                            DocxTable table = tables.peek();
                            if ((table != null && table.cell != null) || para != null) {
                                textDepth = depth;
                            }
                        }
                        case "tab", "br", "cr" -> {
                            if (textDepth == -1) {
                                DocxTable table = tables.peek();
                                if (table != null && table.cell != null) {
                                    table.cell.append(' ');
                                } else if (para != null) {
                                    para.append(' ');
                                }
                            }
                        }
                        default -> {
                        }
                    }
                } else if (event == XMLStreamReader.CHARACTERS || event == XMLStreamReader.CDATA) {
                    if (textDepth != -1) {
                        DocxTable table = tables.peek();
                        if (table != null && table.cell != null) {
                            table.cell.append(xml.getText());
                        } else if (para != null) {
                            para.append(xml.getText());
                        }
                    }
                } else if (event == XMLStreamReader.END_ELEMENT) {
                    if (W_NS.equals(xml.getNamespaceURI())) {
                        switch (xml.getLocalName()) {
                            case "t" -> {
                                if (depth == textDepth) {
                                    textDepth = -1;
                                }
                            }
                            case "p" -> {
                                if (tables.isEmpty() && depth == paraDepth) {
                                    appendDocxParagraph(out, para, paraStyle, outlineLvl, styles);
                                    para = null;
                                    paraDepth = -1;
                                }
                            }
                            case "tc" -> {
                                DocxTable table = tables.peek();
                                if (table != null && table.cell != null && depth == table.tcDepth) {
                                    table.row.add(new TableModel.Cell(table.cell.toString(), table.cellSpan, 1));
                                    table.cell = null;
                                    table.tcDepth = -1;
                                }
                            }
                            case "tr" -> {
                                DocxTable table = tables.peek();
                                if (table != null && table.row != null && depth == table.trDepth) {
                                    if (!table.row.isEmpty()) {
                                        table.grid.add(table.row);
                                    }
                                    table.row = null;
                                    table.trDepth = -1;
                                }
                            }
                            case "tbl" -> {
                                DocxTable table = tables.peek();
                                if (table != null && depth == table.tblDepth) {
                                    tables.pop();
                                    String markdown = table.grid.isEmpty()
                                            ? "" : new TableModel(null, 0, table.grid).toMarkdown();
                                    if (tables.isEmpty()) {
                                        out.append(markdown);
                                        for (String nested : table.nested) {
                                            out.append(nested);
                                        }
                                    } else {
                                        // Markdown 不支持嵌套表：内层表渲染后紧随最外层表输出，保证内容不丢
                                        tables.peek().nested.add(markdown);
                                        tables.peek().nested.addAll(table.nested);
                                    }
                                }
                            }
                            default -> {
                            }
                        }
                    }
                    depth--;
                }
                if (out.length() > MAX_DOCX_CHARS) {
                    warnings.add("Word 内容超过 " + MAX_DOCX_CHARS + " 字符，已截断后续内容");
                    break;
                }
            }
            xml.close();
        }
        return out.toString();
    }

    /** docx 表格解析状态：支持单元格内嵌表格，内层表渲染结果暂存到外层表的 nested 列表。 */
    private static final class DocxTable {

        private final int tblDepth;
        private final List<List<TableModel.Cell>> grid = new ArrayList<>();
        private final List<String> nested = new ArrayList<>();
        private List<TableModel.Cell> row;
        private StringBuilder cell;
        private int cellSpan = 1;
        private int trDepth = -1;
        private int tcDepth = -1;

        private DocxTable(int tblDepth) {
            this.tblDepth = tblDepth;
        }
    }

    /** 段落输出：识别到标题层级则加 Markdown 标题前缀，空段落跳过。 */
    private static void appendDocxParagraph(StringBuilder out, StringBuilder para, String styleId,
                                            Integer outlineLvl, Map<String, String> styles) {
        if (para == null) {
            return;
        }
        String text = para.toString().strip();
        if (text.isEmpty()) {
            return;
        }
        Integer level = docxHeadingLevel(styles, styleId, outlineLvl);
        if (level != null) {
            out.append("#".repeat(Math.max(1, Math.min(level, 6))))
                    .append(' ').append(text).append('\n');
        } else {
            out.append(text).append('\n');
        }
    }

    /** 识别 Word 标题层级：样式名 heading N / 标题 N，其次大纲级别；非标题返回 null。 */
    private static Integer docxHeadingLevel(Map<String, String> styles, String styleId, Integer outlineLvl) {
        if (styleId != null) {
            var matcher = HEADING_PATTERN.matcher(styles.getOrDefault(styleId, ""));
            if (matcher.find()) {
                return Integer.parseInt(matcher.group(1));
            }
        }
        if (outlineLvl != null) {
            int level = outlineLvl + 1;
            return level <= 9 ? level : null;
        }
        return null;
    }

    private static Integer intAttr(XMLStreamReader xml, String name) {
        String value = xml.getAttributeValue(W_NS, name);
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static XMLStreamReader wmlReader(InputStream in) throws Exception {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory.createXMLStreamReader(in);
    }

    private static PackagePart docxPart(OPCPackage pkg, String name) throws Exception {
        for (PackagePart part : pkg.getParts()) {
            if (name.equals(part.getPartName().getName())) {
                return part;
            }
        }
        return null;
    }

    /**
     * Word 97-2003（.doc）解析：HWPF 是二进制格式且无流式 API，只能整包读取；
     * 用 POIFS 随机访问临时文件，避免再额外复制一份 byte[]，上传上限保持 50MB。
     */
    private ParseOutcome parseDoc(DocumentEntity doc) {
        Path tmp = null;
        try (InputStream in = minio.download(doc.getObjectKey())) {
            tmp = Files.createTempFile("rag-doc-", ".doc");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            StringBuilder out = new StringBuilder();
            List<String> warnings = new ArrayList<>();
            try (POIFSFileSystem fs = new POIFSFileSystem(tmp.toFile(), true);
                 HWPFDocument word = new HWPFDocument(fs.getRoot())) {
                docBodyMarkdown(word.getRange(), out, warnings);
            }
            List<RawPage> pages = new ArrayList<>();
            pages.add(new RawPage(0, out.toString()));
            return new ParseOutcome(pages, warnings);
        } catch (Exception e) {
            throw new IllegalStateException("Word 解析失败: " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响解析结果
                }
            }
        }
    }

    /** .doc 正文：按段落表格层级重建表格，嵌套表用 POI Table 模型递归解析，其余段落按纯文本输出。 */
    private static void docBodyMarkdown(Range range, StringBuilder out, List<String> warnings) {
        HwpfTable outer = null;
        Paragraph previous = null;
        int previousLevel = 0;
        int paragraphs = range.numParagraphs();
        for (int i = 0; i < paragraphs; i++) {
            Paragraph paragraph = range.getParagraph(i);
            String raw = paragraph.text();
            int level = paragraph.isInTable() ? Math.max(1, paragraph.getTableLevel()) : 0;
            if (level == 0) {
                if (outer != null) {
                    closeHwpfTable(outer, out);
                    outer = null;
                }
                String text = cleanDocText(raw);
                if (!text.isEmpty()) {
                    out.append(text).append('\n');
                }
            } else if (level > 1) {
                // 嵌套表：POI 的 Table 模型能按表属性还原行/单元格（含多段落单元格），
                // 但仅允许在表格首段调用；首个嵌套段到来时整表解析并跳过其段落区间
                if (level > previousLevel && outer != null) {
                    Table nested = hwpfTableQuietly(range, paragraph);
                    if (nested != null) {
                        outer.addCell("");
                        outer.nested.add(hwpfTableMarkdown(range, nested, level));
                        i += Math.max(0, nested.numParagraphs() - 1);
                    } else {
                        outer.appendToCell(cleanDocText(raw));
                    }
                }
            } else {
                // 外层表：\u0007 只标记单元格结束，不区分"表结束"，故用 getTable 探测表首段来判断相邻表
                boolean startsNewTable = previous != null && previous.isTableRowEnd()
                        && hwpfTableQuietly(range, paragraph) != null;
                if (outer == null || startsNewTable) {
                    if (outer != null) {
                        closeHwpfTable(outer, out);
                    }
                    outer = new HwpfTable();
                }
                String text = cleanDocText(raw);
                if (paragraph.isTableRowEnd()) {
                    // 行结束段落本身是段落标记，不是单元格内容
                    if (!text.isEmpty()) {
                        outer.addCell(text);
                    }
                    outer.endRow();
                } else if (raw.endsWith("\u0007")) {
                    outer.addCell(text);
                } else {
                    outer.appendToCell(text);
                }
            }
            previous = paragraph;
            previousLevel = level;
            if (out.length() > MAX_DOC_CHARS) {
                warnings.add("Word 内容超过 " + MAX_DOC_CHARS + " 字符，已截断后续内容");
                return;
            }
        }
        if (outer != null) {
            closeHwpfTable(outer, out);
        }
    }

    private static void closeHwpfTable(HwpfTable table, StringBuilder out) {
        table.endRow();
        if (!table.grid.isEmpty()) {
            out.append(new TableModel(null, 0, table.grid).toMarkdown());
        }
        for (String nested : table.nested) {
            out.append(nested);
        }
    }

    /**
     * 嵌套表整体渲染：Table API 已按行结束符划分单元格，多段落单元格会合并为一个格子；
     * 单元格内更深层的表（level 更大）递归渲染，并从单元格文本中剥离，避免内容重复。
     */
    private static String hwpfTableMarkdown(Range range, Table table, int level) {
        List<List<TableModel.Cell>> grid = new ArrayList<>();
        List<String> deeperTables = new ArrayList<>();
        for (int r = 0; r < table.numRows(); r++) {
            TableRow row = table.getRow(r);
            List<TableModel.Cell> cells = new ArrayList<>();
            for (int c = 0; c < row.numCells(); c++) {
                TableCell cell = row.getCell(c);
                StringBuilder text = new StringBuilder();
                int i = 0;
                while (i < cell.numParagraphs()) {
                    Paragraph paragraph = cell.getParagraph(i);
                    int cellLevel = paragraph.isInTable() ? paragraph.getTableLevel() : 0;
                    if (cellLevel > level) {
                        Table deeper = hwpfTableQuietly(range, paragraph);
                        if (deeper != null) {
                            deeperTables.add(hwpfTableMarkdown(range, deeper, cellLevel));
                            i += Math.max(1, deeper.numParagraphs());
                            continue;
                        }
                    }
                    if (cellLevel <= level) {
                        String content = cleanDocText(paragraph.text());
                        if (!content.isEmpty()) {
                            if (text.length() > 0) {
                                text.append(' ');
                            }
                            text.append(content);
                        }
                    }
                    i++;
                }
                cells.add(TableModel.Cell.of(text.toString()));
            }
            if (!cells.isEmpty()) {
                grid.add(cells);
            }
        }
        StringBuilder markdown = new StringBuilder(new TableModel(null, 0, grid).toMarkdown());
        for (String deeper : deeperTables) {
            markdown.append(deeper);
        }
        return markdown.toString();
    }

    /** 判断段落是否为某张表的首段：POI 仅允许在表首段调用 getTable，是唯一可靠的"表起点"信号。 */
    private static Table hwpfTableQuietly(Range range, Paragraph paragraph) {
        try {
            return range.getTable(paragraph);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** .doc 外层表格解析状态：cell 缓存同一单元格内的连续段落，nested 保存内嵌表渲染结果。 */
    private static final class HwpfTable {

        private final List<List<TableModel.Cell>> grid = new ArrayList<>();
        private final List<String> nested = new ArrayList<>();
        private List<TableModel.Cell> row = new ArrayList<>();
        private StringBuilder cell = new StringBuilder();

        private void appendToCell(String text) {
            if (!text.isEmpty()) {
                if (cell.length() > 0) {
                    cell.append(' ');
                }
                cell.append(text);
            }
        }

        private void addCell(String text) {
            if (!text.isEmpty()) {
                appendToCell(text);
            }
            row.add(TableModel.Cell.of(cell.toString()));
            cell = new StringBuilder();
        }

        private void endRow() {
            if (!row.isEmpty()) {
                grid.add(row);
                row = new ArrayList<>();
            }
        }
    }

    /** HWPF 文本含 \r、单元格结束符 \u0007、手动换行 \u000b，统一清洗为普通文本。 */
    private static String cleanDocText(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\u0007', ' ').replace('\u000b', '\n').replace('\r', '\n').strip();
    }

    /**
     * Excel 流式解析：对象存储 → 临时文件（避免整包 byte[] 与 POI 对象树同时驻留堆内存）→
     * SAX 事件逐行渲染 Markdown，按窗口释放，内存只与单窗口行数相关。
     */
    private ParseOutcome parseXlsx(DocumentEntity doc) {
        Path tmp = null;
        try (InputStream in = minio.download(doc.getObjectKey())) {
            tmp = Files.createTempFile("rag-xlsx-", ".xlsx");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            List<String> warnings = new ArrayList<>();
            List<RawPage> pages;
            try (OPCPackage pkg = OPCPackage.open(tmp.toFile(), PackageAccess.READ)) {
                pages = xlsxPages(pkg, warnings);
            }
            return new ParseOutcome(pages, warnings);
        } catch (Exception e) {
            throw new IllegalStateException("Excel 解析失败: " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响解析结果
                }
            }
        }
    }

    /**
     * Excel → 每 Sheet 一页 Markdown 表格（首行表头）。包级可见用于多 Sheet 回归测试。
     * 合并区域按 colspan/rowspan 展开，保证表头与数据行列对齐。
     */
    static List<RawPage> xlsxPages(byte[] bytes) throws Exception {
        try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(bytes))) {
            return xlsxPages(pkg, new ArrayList<>());
        }
    }

    private static List<RawPage> xlsxPages(OPCPackage pkg, List<String> warnings) throws Exception {
        XSSFReader reader = new XSSFReader(pkg);
        StylesTable rawStyles = reader.getStylesTable();
        StylesTable styles = rawStyles == null ? new StylesTable() : rawStyles;
        SharedStrings strings = reader.getSharedStringsTable();
        XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
        List<RawPage> pages = new ArrayList<>();
        int sheetIndex = 0;
        while (sheets.hasNext()) {
            SheetRender render;
            String sheetName;
            try (InputStream in = sheets.next()) {
                sheetName = sheets.getSheetName();
                SheetMeta meta = prescanSheet(sheets.getSheetPart());
                render = renderSheet(in, styles, strings, meta, warnings);
            }
            if (!render.markdown().isBlank()) {
                String title = sheetName == null || sheetName.isBlank() ? "Sheet" + sheetIndex : sheetName;
                pages.add(new RawPage(sheetIndex, "# " + title + "\n\n" + render.markdown()));
            }
            sheetIndex++;
            if (render.truncated()) {
                break;
            }
        }
        return pages;
    }

    /**
     * Sheet 预扫描：{@code dimension} 给出最大列数，{@code mergeCell} 给出合并跨度。
     * 合并信息位于 sheetData 之后，无法在一次行事件流中拿到，故先做一遍轻量 StAX 扫描。
     */
    private static SheetMeta prescanSheet(PackagePart part) throws Exception {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        int maxCols = 0;
        Map<Long, CellRangeAddress> mergeStart = new HashMap<>();
        Set<Long> covered = new HashSet<>();
        try (InputStream in = part.getInputStream()) {
            XMLStreamReader xml = factory.createXMLStreamReader(in);
            while (xml.hasNext()) {
                if (xml.next() != XMLStreamReader.START_ELEMENT) {
                    continue;
                }
                String name = xml.getLocalName();
                if ("dimension".equals(name)) {
                    String ref = xml.getAttributeValue(null, "ref");
                    int colon = ref == null ? -1 : ref.indexOf(':');
                    if (colon >= 0) {
                        maxCols = Math.max(maxCols, columnIndex(ref.substring(colon + 1)) + 1);
                    }
                } else if ("mergeCell".equals(name) && mergeStart.size() < MAX_XLSX_MERGES) {
                    String ref = xml.getAttributeValue(null, "ref");
                    if (ref == null) {
                        continue;
                    }
                    CellRangeAddress region = CellRangeAddress.valueOf(ref);
                    long area = (long) (region.getLastRow() - region.getFirstRow() + 1)
                            * (region.getLastColumn() - region.getFirstColumn() + 1);
                    // 超大合并区域（如整列合并）不展开，按普通单元格处理，避免逐格登记占据大量内存
                    if (area > MAX_XLSX_MERGE_AREA) {
                        continue;
                    }
                    mergeStart.put(cellKey(region.getFirstRow(), region.getFirstColumn()), region);
                    for (int r = region.getFirstRow(); r <= region.getLastRow(); r++) {
                        for (int c = region.getFirstColumn(); c <= region.getLastColumn(); c++) {
                            if (r != region.getFirstRow() || c != region.getFirstColumn()) {
                                covered.add(cellKey(r, c));
                            }
                        }
                    }
                    maxCols = Math.max(maxCols, region.getLastColumn() + 1);
                }
            }
            xml.close();
        }
        return new SheetMeta(Math.min(maxCols, MAX_XLSX_COLS), mergeStart, covered);
    }

    /** 行事件流 → Markdown；窗口命中或超限时中止解析，剩余内容不再读取。 */
    private static SheetRender renderSheet(InputStream in, StylesTable styles, SharedStrings strings,
                                           SheetMeta meta, List<String> warnings) throws Exception {
        SheetRowsHandler handler = new SheetRowsHandler(meta, warnings);
        XMLReader parser = SAXHelper.newXMLReader();
        parser.setContentHandler(new XSSFSheetXMLHandler(styles, strings, handler, FORMATTER, true));
        try {
            parser.parse(new InputSource(in));
        } catch (Exception e) {
            if (!handler.truncated()) {
                throw e;
            }
        } finally {
            handler.finish();
        }
        return new SheetRender(handler.markdown(), handler.truncated());
    }

    private static long cellKey(int row, int col) {
        return ((long) row << 32) | (col & 0xffffffffL);
    }

    /** 单元格引用（如 "AB12"）→ 0 起列号。 */
    private static int columnIndex(String ref) {
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                col = col * 26 + (ch - 'A' + 1);
            } else if (ch >= 'a' && ch <= 'z') {
                col = col * 26 + (ch - 'a' + 1);
            } else {
                break;
            }
        }
        return col - 1;
    }

    /** Sheet 预扫描结果：最大列数 + 合并起点/被覆盖格子。 */
    private record SheetMeta(int maxCols, Map<Long, CellRangeAddress> mergeStart, Set<Long> covered) {
    }

    /** 单个 Sheet 的渲染结果；truncated 表示因行数/字符上限提前中止。 */
    private record SheetRender(String markdown, boolean truncated) {
    }

    /** 主动中止 SAX 解析的控制流异常（不对外抛出）。 */
    private static final class StopStreaming extends RuntimeException {
    }

    /** 逐行累积单元格并分窗口渲染 Markdown，避免整张大表进堆。 */
    private static final class SheetRowsHandler implements XSSFSheetXMLHandler.SheetContentsHandler {

        private final SheetMeta meta;
        private final List<String> warnings;
        private final StringBuilder markdown = new StringBuilder();
        private final List<List<TableModel.Cell>> window = new ArrayList<>();
        private Map<Integer, String> rowCells = new HashMap<>();
        private List<TableModel.Cell> header;
        private int rows;
        private boolean columnCapped;
        private boolean truncated;

        private SheetRowsHandler(SheetMeta meta, List<String> warnings) {
            this.meta = meta;
            this.warnings = warnings;
        }

        @Override
        public void startRow(int rowNum) {
            rowCells = new HashMap<>();
        }

        @Override
        public void cell(String cellRef, String formattedValue, XSSFComment comment) {
            if (cellRef == null) {
                return;
            }
            rowCells.put(columnIndex(cellRef), formattedValue == null ? "" : formattedValue);
        }

        @Override
        public void endRow(int rowNum) {
            if (truncated || rowCells.isEmpty()) {
                return;
            }
            List<TableModel.Cell> row = buildRow(rowNum);
            rowCells = new HashMap<>();
            if (row.stream().allMatch(c -> c.text().isBlank())) {
                return;
            }
            rows++;
            if (header == null) {
                header = row;
            }
            window.add(row);
            if (window.size() >= XLSX_WINDOW_ROWS) {
                flushWindow();
            }
            if (rows >= MAX_XLSX_ROWS) {
                stop("Excel 行数超过 " + MAX_XLSX_ROWS + " 行，已截断后续内容");
            }
            if (truncated) {
                throw new StopStreaming();
            }
        }

        /** 用预扫描的合并信息把当前行还原为"跳过被覆盖格 + 起点带跨度"的单元格序列。 */
        private List<TableModel.Cell> buildRow(int rowNum) {
            int lastCol = rowCells.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
            int limit = Math.min(lastCol + 1, meta.maxCols() > 0 ? meta.maxCols() : MAX_XLSX_COLS);
            if (lastCol + 1 > limit && !columnCapped) {
                columnCapped = true;
                warnings.add("Excel 列数超过 " + limit + " 列，超出部分已忽略");
            }
            List<TableModel.Cell> row = new ArrayList<>();
            for (int c = 0; c < limit; c++) {
                long key = cellKey(rowNum, c);
                if (meta.covered().contains(key)) {
                    continue;
                }
                String text = rowCells.get(c);
                CellRangeAddress region = meta.mergeStart().get(key);
                if (region != null) {
                    row.add(new TableModel.Cell(text,
                            region.getLastColumn() - region.getFirstColumn() + 1,
                            region.getLastRow() - region.getFirstRow() + 1));
                } else {
                    row.add(TableModel.Cell.of(text));
                }
            }
            return row;
        }

        private void flushWindow() {
            if (window.isEmpty()) {
                return;
            }
            List<List<TableModel.Cell>> grid = new ArrayList<>(window.size() + 1);
            // 非首个窗口重复表头，保证每个 Markdown 表格都有表头行
            if (header != null && header != window.get(0)) {
                grid.add(header);
            }
            grid.addAll(window);
            markdown.append(new TableModel(null, 0, grid).toMarkdown()).append('\n');
            window.clear();
            if (markdown.length() >= MAX_XLSX_CHARS) {
                stop("Excel 内容超过 " + MAX_XLSX_CHARS + " 字符，已截断后续内容");
            }
        }

        private void stop(String message) {
            if (truncated) {
                return;
            }
            truncated = true;
            warnings.add(message);
        }

        private void finish() {
            if (!window.isEmpty()) {
                flushWindow();
            }
        }

        private String markdown() {
            return markdown.toString();
        }

        private boolean truncated() {
            return truncated;
        }
    }

    /** 单文档最多抽取的图片数。 */
    private static final int MAX_IMAGES_PER_DOC = 30;
    /** 小于该尺寸（显示尺寸 pt 或像素）的图片多为图标/线条，不进入 OCR/Vision。 */
    private static final int MIN_IMAGE_SIDE = 80;
    /** 单文档最多抽取的内嵌位图数（图片切片素材，独立上限）。 */
    private static final int MAX_IMAGE_ASSETS = 200;
    /** 单页矢量绘制操作数达到该值视为图形密集页（架构图/流程图）。 */
    private static final int VECTOR_OP_THRESHOLD = 40;
    /** 图形密集页的文字量上限：超过说明主要是正文/表格，整页截图会与文本切片重复。 */
    private static final int PAGE_SNAPSHOT_MAX_TEXT = 800;
    /** 单文档最多渲染的整页截图数（矢量图兜底，Vision 成本控制）。 */
    private static final int MAX_PAGE_SNAPSHOTS = 20;

    private final PdfLayoutExtractor pdfLayoutExtractor = new PdfLayoutExtractor();

    /** 单页抽取结果：页号、页高与版面块（第二遍续接/组装使用）。 */
    private record PageBlocks(int index, float height, List<PdfLayoutExtractor.Block> blocks) {
    }

    /** 页眉页脚判定：距页面顶部/底部的边距带。 */
    private static final float MARGIN_BAND_PT = 55f;
    /** 页眉页脚至少重复出现的页数。 */
    private static final int HEADER_FOOTER_MIN_PAGES = 2;

    private ParseOutcome parsePdf(DocumentEntity doc, ModelEntity vision, byte[] bytes) {
        List<RawPage> pages = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<RawImage> images = new ArrayList<>();
        Set<String> imageHashes = new HashSet<>();
        boolean imageChannels = ocrService.available()
                || (vision != null && visionClient.isConfigured(vision.getBaseUrl(), vision.getModel()));
        boolean visionReady = vision != null
                && visionClient.isConfigured(vision.getBaseUrl(), vision.getModel());
        int[] imageBudget = {MAX_IMAGES_PER_DOC};
        int snapshots = 0;
        // 同一图片对象跨页/重复绘制时复用识别结果，避免重复调用 OCR/Vision
        Map<PDImageXObject, String> imageDescCache = new IdentityHashMap<>();
        try (PDDocument pdf = PDDocument.load(new ByteArrayInputStream(bytes),
                org.apache.pdfbox.io.MemoryUsageSetting.setupMixed(32L * 1024 * 1024))) {
            int total = pdf.getNumberOfPages();
            PDFRenderer renderer = new PDFRenderer(pdf);
            // 第一遍：抽取全部页块。页眉页脚需要跨页统计，因此不能在逐页循环里立即组装。
            List<PageBlocks> extracted = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                List<PdfLayoutExtractor.Block> blocks;
                try {
                    blocks = new ArrayList<>(pdfLayoutExtractor.extractPage(pdf, i));
                } catch (Exception le) {
                    log.warn("PDF 第 {} 页版式抽取失败，回退纯文本: {}", i + 1, le.getMessage());
                    blocks = new ArrayList<>(fallbackTextBlocks(pdf, i));
                }
                extracted.add(new PageBlocks(i, pageHeight(pdf, i), blocks));
                // 图片素材：内嵌位图按内容哈希去重，作为独立 IMAGE 切片来源
                PDPage page = pdf.getPage(i);
                extractImages(page, i, images, imageHashes, warnings);
                if (visionReady && snapshots < MAX_PAGE_SNAPSHOTS
                        && blocksTextLength(blocks) <= PAGE_SNAPSHOT_MAX_TEXT
                        && addPageSnapshot(page, i, images, imageHashes, renderer)) {
                    snapshots++;
                }
            }
            removeHeadersFooters(extracted);
            // 第二遍：延迟一页输出，下一页抽取后才能判断上一页表格是否接续
            List<PdfLayoutExtractor.Block> pending = null;
            int pendingIndex = -1;
            float pendingHeight = 0;
            for (PageBlocks page : extracted) {
                List<PdfLayoutExtractor.Block> blocks = new ArrayList<>(page.blocks());
                boolean absorbed = false;
                if (pending != null) {
                    var connected = PdfTableContinuation.connect(pending, pendingHeight,
                            blocks, page.height());
                    blocks = new ArrayList<>(connected.current());
                    absorbed = connected.absorbed();
                    emitPdfPage(pdf, renderer, pendingIndex, pending, pages, warnings, vision,
                            imageBudget, imageChannels, imageDescCache);
                }
                if (absorbed) {
                    // 整页仅剩被接续表格与页码，内容已并入上一页
                    pending = null;
                    pendingIndex = -1;
                    continue;
                }
                pending = blocks;
                pendingIndex = page.index();
                pendingHeight = page.height();
            }
            if (pending != null) {
                emitPdfPage(pdf, renderer, pendingIndex, pending, pages, warnings, vision,
                        imageBudget, imageChannels, imageDescCache);
            }
        } catch (Exception e) {
            throw new IllegalStateException("PDF 解析失败: " + e.getMessage(), e);
        }
        return new ParseOutcome(pages, warnings, images);
    }

    /** 版面块文本总长度（用于判断是否为图形密集页，决定是否整页截图）。 */
    private int blocksTextLength(List<PdfLayoutExtractor.Block> blocks) {
        int length = 0;
        for (PdfLayoutExtractor.Block block : blocks) {
            if (block instanceof PdfLayoutExtractor.TextBlock text && text.text() != null) {
                length += text.text().strip().length();
            }
        }
        return length;
    }

    /**
     * 抽取一页内嵌位图（PDImageXObject）：跳过蒙版/小图标，按内容哈希去重。
     * 矢量绘制的图表不是位图，由 {@link #addPageSnapshot} 整页截图兜底。
     */
    private void extractImages(PDPage page, int pageIndex, List<RawImage> images,
                               Set<String> hashes, List<String> warnings) {
        PDResources resources = page.getResources();
        if (resources == null) {
            return;
        }
        for (COSName name : resources.getXObjectNames()) {
            if (images.size() >= MAX_IMAGE_ASSETS) {
                if (!warnings.contains("图片数量超过" + MAX_IMAGE_ASSETS + "张，其余已忽略")) {
                    warnings.add("图片数量超过" + MAX_IMAGE_ASSETS + "张，其余已忽略");
                }
                return;
            }
            PDXObject xObject;
            try {
                xObject = resources.getXObject(name);
            } catch (Exception e) {
                continue;
            }
            if (!(xObject instanceof PDImageXObject image) || image.isStencil()
                    || image.getWidth() < MIN_IMAGE_SIDE || image.getHeight() < MIN_IMAGE_SIDE) {
                continue;
            }
            byte[] png;
            try {
                BufferedImage buffered = image.getImage();
                if (buffered == null) {
                    continue;
                }
                png = toPng(buffered);
            } catch (Exception e) {
                log.warn("PDF 第 {} 页图片解码失败已跳过: {}", pageIndex + 1, e.getMessage());
                continue;
            }
            String hash = sha256Prefix(png);
            if (!hashes.add(hash)) {
                continue;
            }
            images.add(new RawImage(pageIndex, image.getWidth(), image.getHeight(), png, hash, false));
        }
    }

    /**
     * 图形密集页整页截图（矢量架构图/流程图兜底）：矢量绘制操作多、文字量少时触发。
     * 截图仅交给 Vision 描述（文本层已单独抽取，不重复 OCR）。
     */
    private boolean addPageSnapshot(PDPage page, int pageIndex, List<RawImage> images,
                                    Set<String> hashes, PDFRenderer renderer) {
        try {
            if (countVectorOps(page) < VECTOR_OP_THRESHOLD) {
                return false;
            }
        } catch (Exception e) {
            log.warn("PDF 第 {} 页矢量内容统计失败: {}", pageIndex + 1, e.getMessage());
            return false;
        }
        try {
            BufferedImage rendered = renderer.renderImageWithDPI(pageIndex, 150);
            byte[] png = toPng(rendered);
            String hash = sha256Prefix(png);
            if (!hashes.add(hash)) {
                return false;
            }
            images.add(new RawImage(pageIndex, rendered.getWidth(), rendered.getHeight(), png, hash, true));
            return true;
        } catch (Exception e) {
            log.warn("PDF 第 {} 页整页截图失败: {}", pageIndex + 1, e.getMessage());
            return false;
        }
    }

    /** 统计页面矢量绘制操作数（填充/描边/阴影），用于识别矢量绘制的架构图页面。 */
    private int countVectorOps(PDPage page) throws IOException {
        VectorOpCounter counter = new VectorOpCounter(page);
        counter.processPage(page);
        return counter.ops;
    }

    /** 只统计绘制操作，忽略路径点细节（文字是字形不是路径，正文页操作数很低）。 */
    private static final class VectorOpCounter extends PDFGraphicsStreamEngine {

        private int ops;

        VectorOpCounter(PDPage page) {
            super(page);
        }

        @Override
        public Point2D getCurrentPoint() {
            return null;
        }

        @Override
        public void appendRectangle(Point2D p0, Point2D p1, Point2D p2, Point2D p3) {
            ops++;
        }

        @Override
        public void drawImage(PDImage pdImage) {
        }

        @Override
        public void clip(int windingRule) {
        }

        @Override
        public void moveTo(float x, float y) {
        }

        @Override
        public void lineTo(float x, float y) {
        }

        @Override
        public void curveTo(float x1, float y1, float x2, float y2, float x3, float y3) {
        }

        @Override
        public void closePath() {
        }

        @Override
        public void endPath() {
        }

        @Override
        public void strokePath() {
            ops++;
        }

        @Override
        public void fillPath(int windingRule) {
            ops++;
        }

        @Override
        public void fillAndStrokePath(int windingRule) {
            ops++;
        }

        @Override
        public void shadingFill(COSName shadingName) {
            ops++;
        }
    }

    /** 统一转 PNG：PDF 里可能是 CMYK/1-bit/带 alpha 等 ImageIO 不直接支持的颜色模型。 */
    private byte[] toPng(BufferedImage source) throws IOException {
        int type = source.getColorModel().hasAlpha()
                ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage rgb = new BufferedImage(source.getWidth(), source.getHeight(), type);
        java.awt.Graphics2D g = rgb.createGraphics();
        try {
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(rgb, "png", out)) {
            throw new IOException("PNG 编码器不可用");
        }
        return out.toByteArray();
    }

    /** 内容哈希前 8 位十六进制：用于同一文档内图片去重与对象命名。 */
    private String sha256Prefix(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }

    /**
     * 页眉页脚识别与剔除（ISSUE RAG-007）：位于页面上下边距带内、规范化后
     * 在足够多页重复出现的文本（以及页码样式）视为页眉页脚并从页块中移除，
     * 避免其被切片进正文、污染召回。
     */
    private void removeHeadersFooters(List<PageBlocks> pages) {
        if (pages.size() < HEADER_FOOTER_MIN_PAGES) {
            return;
        }
        Map<String, Set<Integer>> occurrences = new HashMap<>();
        for (PageBlocks page : pages) {
            for (PdfLayoutExtractor.Block block : page.blocks()) {
                if (block instanceof PdfLayoutExtractor.TextBlock text && inMargin(text, page.height())) {
                    String key = normalizeMarginText(text.text());
                    if (!key.isEmpty()) {
                        occurrences.computeIfAbsent(key, k -> new HashSet<>()).add(page.index());
                    }
                }
            }
        }
        int threshold = Math.max(HEADER_FOOTER_MIN_PAGES, (int) Math.ceil(pages.size() * 0.4));
        for (PageBlocks page : pages) {
            List<PdfLayoutExtractor.Block> kept = new ArrayList<>(page.blocks().size());
            for (PdfLayoutExtractor.Block block : page.blocks()) {
                if (block instanceof PdfLayoutExtractor.TextBlock text && inMargin(text, page.height())) {
                    String key = normalizeMarginText(text.text());
                    boolean repeated = !key.isEmpty()
                            && occurrences.getOrDefault(key, Set.of()).size() >= threshold;
                    if (repeated || isPageNumber(text.text())) {
                        continue;
                    }
                }
                kept.add(block);
            }
            page.blocks().clear();
            page.blocks().addAll(kept);
        }
    }

    private boolean inMargin(PdfLayoutExtractor.TextBlock text, float pageHeight) {
        return text.top() < MARGIN_BAND_PT
                || (pageHeight > 0 && text.top() > pageHeight - MARGIN_BAND_PT);
    }

    /** 去数字与空白后的文本用于跨页重复判定（页码变化不影响识别）。 */
    private String normalizeMarginText(String text) {
        return text == null ? "" : text.replaceAll("\\d+", "").replaceAll("\\s+", "").strip();
    }

    /** 页码样式：1 / 第1页 / 1/10 / Page 1 of 10 / - 1 -。 */
    private boolean isPageNumber(String text) {
        String value = text == null ? "" : text.strip();
        return value.matches("(?i)(第\\s*\\d{1,4}\\s*页?(\\s*/\\s*\\d{1,4})?"
                + "|page\\s*\\d{1,4}(\\s*of\\s*\\d{1,4})?"
                + "|[-—]\\s*\\d{1,4}\\s*[-—]"
                + "|\\d{1,4}(\\s*/\\s*\\d{1,4})?)");
    }

    /** 输出单页：有文本层走版面组装，无文本层按扫描页 OCR。 */
    private void emitPdfPage(PDDocument pdf, PDFRenderer renderer, int index,
                             List<PdfLayoutExtractor.Block> blocks, List<RawPage> pages,
                             List<String> warnings, ModelEntity vision, int[] imageBudget,
                             boolean imageChannels, Map<PDImageXObject, String> imageDescCache) {
        Assembled assembled = assemblePage(blocks, index, vision, warnings, imageBudget,
                imageChannels, imageDescCache);
        if (assembled.text().strip().length() >= 10) {
            pages.add(new RawPage(index, assembled.text(), assembled.spans()));
            return;
        }
        // 无文本层 → 扫描页走 OCR
        if (ocrService.available()) {
            try {
                BufferedImage image = renderer.renderImageWithDPI(index, 150);
                String ocrText = ocrService.ocr(image);
                pages.add(new RawPage(index, ocrText == null ? "" : ocrText));
            } catch (Exception oe) {
                log.warn("PDF 第 {} 页 OCR 失败: {}", index + 1, oe.getMessage());
                warnings.add("第" + (index + 1) + "页OCR失败已跳过");
                pages.add(new RawPage(index, ""));
            }
        } else {
            warnings.add("第" + (index + 1) + "页为扫描件且OCR未配置已跳过");
            pages.add(new RawPage(index, ""));
        }
    }

    /** 页高（与 PdfLayoutExtractor 的 top 坐标系一致，基于 MediaBox）。 */
    private float pageHeight(PDDocument pdf, int index) {
        try {
            return pdf.getPage(index).getMediaBox().getHeight();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 版式抽取失败时按纯文本提取整页（保持阅读顺序），保证页面不丢失。 */
    private List<PdfLayoutExtractor.Block> fallbackTextBlocks(PDDocument pdf, int pageIndex) {
        try {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setStartPage(pageIndex + 1);
            stripper.setEndPage(pageIndex + 1);
            return List.of(new PdfLayoutExtractor.TextBlock(0, stripper.getText(pdf)));
        } catch (Exception e) {
            log.warn("PDF 第 {} 页纯文本回退提取失败: {}", pageIndex + 1, e.getMessage());
            return List.of();
        }
    }

    /**
     * 组装单页文本（ISSUE RAG-007）：文本行 / 表格 Markdown / 图片识别结果
     * 按版面自顶向下顺序拼接，图片说明保留在原文相邻位置而不是页尾。
     * 同时记录每个块在页文本中的区间与 bbox，供切片阶段写入 chunk 元数据。
     */
    private Assembled assemblePage(List<PdfLayoutExtractor.Block> blocks, int pageIndex,
                                   ModelEntity vision, List<String> warnings, int[] imageBudget,
                                   boolean imageChannels, Map<PDImageXObject, String> descCache) {
        StringBuilder sb = new StringBuilder();
        List<BlockSpan> spans = new ArrayList<>();
        int imgSeq = 0;
        boolean budgetWarned = false;
        for (int bi = 0; bi < blocks.size(); bi++) {
            PdfLayoutExtractor.Block block = blocks.get(bi);
            if (block.kind() == PdfLayoutExtractor.BlockKind.HEADER_FOOTER) {
                continue;
            }
            String rendered = null;
            if (block instanceof PdfLayoutExtractor.TextBlock t) {
                rendered = t.text();
            } else if (block instanceof PdfLayoutExtractor.TableBlock t) {
                rendered = t.table().toMarkdown();
            } else if (block instanceof PdfLayoutExtractor.ImageBlock img) {
                if (!imageChannels) {
                    continue;
                }
                if (imageBudget[0] <= 0) {
                    if (!budgetWarned) {
                        warnings.add("PDF 图片数量超过上限 " + MAX_IMAGES_PER_DOC + "，其余已跳过");
                        budgetWarned = true;
                    }
                    continue;
                }
                if (img.width() < MIN_IMAGE_SIDE || img.height() < MIN_IMAGE_SIDE
                        || img.image().getWidth() < MIN_IMAGE_SIDE
                        || img.image().getHeight() < MIN_IMAGE_SIDE) {
                    continue;
                }
                imageBudget[0]--;
                imgSeq++;
                String label = "第" + (pageIndex + 1) + "页图片" + imgSeq;
                String described = descCache.computeIfAbsent(img.image(),
                        k -> describeImageSafely(vision, k, warnings, label));
                if (!described.isBlank()) {
                    rendered = "[" + label + "]\n" + described;
                }
            }
            int start = appendBlock(sb, rendered);
            if (start >= 0) {
                // 块序号按版面块顺序（1 起），与是否输出无关，保证同一文档重复解析时 id 稳定
                spans.add(new BlockSpan(start, sb.length(),
                        "p" + (pageIndex + 1) + "-b" + (bi + 1), block.bbox(), block.kind()));
            }
        }
        return new Assembled(sb.toString(), spans);
    }

    /** 单页组装结果：文本 + 块区间索引。 */
    private record Assembled(String text, List<BlockSpan> spans) {
    }

    /** 追加块内容并返回写入起始偏移；空内容返回 -1（不写入分隔符）。 */
    private int appendBlock(StringBuilder sb, String text) {
        if (text == null || text.isBlank()) {
            return -1;
        }
        if (sb.length() > 0) {
            sb.append("\n\n");
        }
        int start = sb.length();
        sb.append(text.strip());
        return start;
    }

    /** 图片识别（OCR + Vision 双通道），任何异常只告警返回空串，不阻断解析。 */
    private String describeImageSafely(ModelEntity vision, PDImageXObject image,
                                       List<String> warnings, String label) {
        try {
            return describeImage(vision, toPng(image), warnings, label);
        } catch (Exception e) {
            log.warn("{} 处理失败: {}", label, e.getMessage());
            warnings.add(label + "处理失败");
            return "";
        }
    }

    private byte[] toPng(PDImageXObject image) throws Exception {
        BufferedImage buffered = image.getImage();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(buffered, "png", out);
        return out.toByteArray();
    }

    private String describeImage(ModelEntity vision, byte[] png, List<String> warnings, String label) {
        StringBuilder sb = new StringBuilder();
        if (ocrService.available()) {
            try {
                String ocrText = ocrService.ocr(ImageIO.read(new ByteArrayInputStream(png)));
                if (ocrText != null && !ocrText.isBlank()) {
                    sb.append("OCR文字：").append(ocrText.strip()).append("\n");
                }
            } catch (Exception e) {
                log.warn("{} OCR 失败: {}", label, e.getMessage());
                warnings.add(label + "OCR失败");
            }
        }
        if (vision != null && visionClient.isConfigured(vision.getBaseUrl(), vision.getModel())) {
            String visionText = visionClient.describe(vision.getBaseUrl(), vision.getApiKey(),
                    vision.getModel(), png, "image/png");
            if (visionText != null && !visionText.isBlank()) {
                sb.append("视觉描述：").append(visionText.strip());
            } else {
                warnings.add(label + "视觉模型调用失败");
            }
        }
        return sb.toString();
    }

    private ParseOutcome parseImage(DocumentEntity doc, ModelEntity vision, byte[] bytes, String ext) {
        List<RawPage> pages = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String visionText = null;
        if (vision != null && visionClient.isConfigured(vision.getBaseUrl(), vision.getModel())) {
            visionText = visionClient.describe(vision.getBaseUrl(), vision.getApiKey(), vision.getModel(),
                    bytes, "image/" + ("jpg".equals(ext) ? "jpeg" : ext));
            if (visionText == null) {
                warnings.add("视觉模型调用失败");
            }
        }
        String ocrText = null;
        if (ocrService.available()) {
            try {
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
                ocrText = ocrService.ocr(image);
            } catch (Exception e) {
                warnings.add("图片OCR失败: " + e.getMessage());
            }
        }
        String text;
        if (ocrText != null && !ocrText.isBlank() && visionText != null && !visionText.isBlank()) {
            text = "OCR文字：\n" + ocrText.strip() + "\n\n视觉描述：\n" + visionText.strip();
        } else {
            text = ocrText != null && !ocrText.isBlank() ? ocrText : visionText;
        }
        if (text == null || text.isBlank()) {
            if (warnings.isEmpty()) {
                warnings.add("图片未配置视觉模型且OCR不可用，已跳过");
            }
            text = "";
        }
        pages.add(new RawPage(0, text));
        return new ParseOutcome(pages, warnings);
    }

    private ParseOutcome parseHtml(byte[] bytes) {
        List<RawPage> pages = new ArrayList<>();
        try {
            org.jsoup.nodes.Document doc = org.jsoup.Jsoup.parse(
                    new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.name(), "");
            doc.select("script, style").remove();
            StringBuilder sb = new StringBuilder();
            if (doc.body() != null) {
                htmlBlocks(doc.body(), sb);
            }
            pages.add(new RawPage(0, sb.toString()));
        } catch (Exception e) {
            throw new IllegalStateException("HTML 解析失败: " + e.getMessage(), e);
        }
        return new ParseOutcome(pages, new ArrayList<>());
    }

    /** DOM 递归 → Markdown 结构文本（标题/段落/列表/表格/代码块）。 */
    private void htmlBlocks(org.jsoup.nodes.Element el, StringBuilder sb) {
        String tag = el.tagName().toLowerCase(java.util.Locale.ROOT);
        switch (tag) {
            case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                appendHtmlBlock(sb, "#".repeat(tag.charAt(1) - '0') + " " + el.text().strip());
                return;
            }
            case "p" -> {
                appendHtmlBlock(sb, el.text().strip());
                return;
            }
            case "pre" -> {
                appendHtmlBlock(sb, "```\n" + el.wholeText().strip() + "\n```");
                return;
            }
            case "table" -> {
                appendHtmlBlock(sb, htmlTableToMarkdown(el));
                return;
            }
            case "ul", "ol" -> {
                StringBuilder list = new StringBuilder();
                int n = 1;
                for (org.jsoup.nodes.Node ch : el.childNodes()) {
                    if (ch instanceof org.jsoup.nodes.Element li && "li".equals(li.tagName())) {
                        String prefix = "ul".equals(tag) ? "- " : (n++) + ". ";
                        list.append(prefix).append(li.text().strip()).append('\n');
                    }
                }
                appendHtmlBlock(sb, list.toString());
                return;
            }
            case "br" -> {
                sb.append('\n');
                return;
            }
            default -> { /* 容器元素：继续向下递归 */ }
        }
        for (org.jsoup.nodes.Node child : el.childNodes()) {
            if (child instanceof org.jsoup.nodes.TextNode tn) {
                sb.append(tn.text());
            } else if (child instanceof org.jsoup.nodes.Element ce) {
                htmlBlocks(ce, sb);
            }
        }
    }

    private void appendHtmlBlock(StringBuilder sb, String block) {
        if (block == null || block.isBlank()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append("\n\n");
        }
        sb.append(block.strip());
    }

    /** HTML 表格 → 统一表格模型：保留 colspan/rowspan，避免合并单元格导致列错位。 */
    private String htmlTableToMarkdown(org.jsoup.nodes.Element table) {
        List<List<TableModel.Cell>> grid = new ArrayList<>();
        for (org.jsoup.nodes.Element row : table.select("tr")) {
            List<TableModel.Cell> cells = new ArrayList<>();
            for (org.jsoup.nodes.Element cell : row.select("td, th")) {
                cells.add(new TableModel.Cell(cell.text(),
                        htmlSpan(cell.attr("colspan")), htmlSpan(cell.attr("rowspan"))));
            }
            if (!cells.isEmpty()) {
                grid.add(cells);
            }
        }
        return new TableModel(null, 0, grid).toMarkdown();
    }

    private int htmlSpan(String value) {
        try {
            return value == null || value.isBlank() ? 1 : Math.max(1, Integer.parseInt(value.strip()));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private String extOf(String fileName) {
        if (fileName == null || !fileName.contains(".")) {
            return "";
        }
        return fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();
    }
}
