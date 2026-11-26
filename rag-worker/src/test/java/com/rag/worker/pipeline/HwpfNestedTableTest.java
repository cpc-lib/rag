package com.rag.worker.pipeline;

import org.apache.poi.hwpf.usermodel.Paragraph;
import org.apache.poi.hwpf.usermodel.Range;
import org.apache.poi.hwpf.usermodel.Table;
import org.apache.poi.hwpf.usermodel.TableCell;
import org.apache.poi.hwpf.usermodel.TableRow;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 三层嵌套的 .doc 样本无法获得（LibreOffice 导出 Word 97 时会把嵌套表压平成同级表），
 * 因此用 HWPF 对象构造出第 3 层表格，验证递归渲染与文本去重逻辑。
 */
class HwpfNestedTableTest {

    @Test
    void thirdLevelTableIsRenderedSeparately() {
        Paragraph level2Text = paragraph(2, "L2");
        Paragraph level3Text = paragraph(3, "L3");
        Table level3 = table(cell(List.of(level3Text)));

        Range range = mock(Range.class);
        when(range.getTable(level3Text)).thenReturn(level3);

        Table level2 = table(cell(List.of(level2Text, level3Text)));
        String markdown = ParseService.hwpfTableMarkdown(range, level2, 2);

        assertTrue(markdown.contains("| L2 |"), markdown);
        assertTrue(markdown.contains("| L3 |"), markdown);
        assertTrue(markdown.indexOf("| L2 |") < markdown.indexOf("| L3 |"), markdown);
        // 第 3 层内容只能出现在自己的表里，不能重复并入上层单元格
        assertFalse(markdown.contains("L2 L3"), markdown);
    }

    private static Paragraph paragraph(int level, String text) {
        Paragraph paragraph = mock(Paragraph.class);
        when(paragraph.isInTable()).thenReturn(true);
        when(paragraph.getTableLevel()).thenReturn(level);
        when(paragraph.text()).thenReturn(text);
        return paragraph;
    }

    private static TableCell cell(List<Paragraph> paragraphs) {
        TableCell cell = mock(TableCell.class);
        when(cell.numParagraphs()).thenReturn(paragraphs.size());
        for (int i = 0; i < paragraphs.size(); i++) {
            when(cell.getParagraph(i)).thenReturn(paragraphs.get(i));
        }
        return cell;
    }

    private static Table table(TableCell cell) {
        TableRow row = mock(TableRow.class);
        when(row.numCells()).thenReturn(1);
        when(row.getCell(0)).thenReturn(cell);
        Table table = mock(Table.class);
        when(table.numRows()).thenReturn(1);
        when(table.getRow(0)).thenReturn(row);
        return table;
    }
}
