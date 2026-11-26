package com.rag.worker.pipeline;

import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.worker.infrastructure.llm.VisionClient;
import com.rag.worker.infrastructure.ocr.OcrService;
import com.rag.worker.infrastructure.storage.ObjectStorage;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实 Word 97-2003 样本回归：
 * <ul>
 *   <li>{@code innertable.doc}、{@code table-merges.doc}、{@code simple-table.doc}：取自 Apache POI test-data（Apache-2.0）；</li>
 *   <li>{@code adjacent-tables.doc}：由 POI 生成 docx 后用 LibreOffice 另存为 Word 97 格式（本仓库自有内容）。</li>
 * </ul>
 */
class ParseServiceDocTest {

    @Test
    void innertableDocKeepsOuterCellsAndRendersInnerTable() throws Exception {
        String text = parse("innertable.doc");

        assertTrue(text.contains("| A | B | C |"), text);
        assertTrue(text.contains("| D | E | F | G |"), text);
        assertTrue(text.contains("| H | I | J |"), text);
        // 内嵌表格单独渲染，内容不串进外层单元格
        assertTrue(text.contains("| 1 | 2 |"), text);
        assertTrue(text.contains("| 3 | 4 |"), text);
    }

    @Test
    void tableMergesDocKeepsMergedBlankCells() throws Exception {
        String text = parse("table-merges.doc");

        assertTrue(text.contains("| A | B |"), text);
        assertTrue(text.contains("| C | D | E | F |"), text);
        assertTrue(text.contains("|  | G | H | I J |"), text);
        assertTrue(text.contains("| K |"), text);
    }

    @Test
    void simpleTableDocRendersTableAndSurroundingParagraphs() throws Exception {
        String text = parse("simple-table.doc");

        assertTrue(text.contains("contains a paragraph, a table"), text);
        assertTrue(text.contains("| Cell 1,1 | Cell 1,2 | Cell 1,3 |"), text);
        assertTrue(text.contains("| Cell 2,1 | Cell 2,2 | Cell 2,3 |"), text);
        assertTrue(text.contains("This text is below the table."), text);
        // 段落顺序：正文 → 表格 → 正文
        assertTrue(text.indexOf("| Cell 1,1 |") < text.indexOf("This text is below the table."), text);
    }

    @Test
    void adjacentTablesMergeIntoOneWithoutLosingRows() throws Exception {
        String text = parse("adjacent-tables.doc");

        // .doc 二进制不区分"两张相邻表"和"一张两行表"，这里固化为合并但内容不丢
        assertTrue(text.contains("| T1A | T1B |"), text);
        assertTrue(text.contains("| T2A | T2B |"), text);
        assertEquals(1, text.split("\\| --- \\| --- \\|", -1).length - 1, text);
    }

    private String parse(String resource) throws Exception {
        byte[] bytes = getClass().getResourceAsStream("/doc/" + resource).readAllBytes();
        ObjectStorage minio = mock(ObjectStorage.class);
        when(minio.download(anyString())).thenReturn(new ByteArrayInputStream(bytes));
        ParseService service = new ParseService(minio, mock(OcrService.class), mock(VisionClient.class));
        DocumentEntity doc = new DocumentEntity();
        doc.setFileName(resource);
        doc.setObjectKey("tenant/kb/doc");
        return service.parse(doc, null).pages().get(0).text();
    }
}
