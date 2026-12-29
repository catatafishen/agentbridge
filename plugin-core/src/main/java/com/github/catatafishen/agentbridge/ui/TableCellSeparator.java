package com.github.catatafishen.agentbridge.ui;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.text.Document;
import javax.swing.text.Element;
import javax.swing.text.StyleConstants;
import javax.swing.text.html.HTML;

/**
 * Puts tabs between the table cells of text taken from a Swing HTML document. Swing makes every cell a paragraph
 * of its own, so in the plain text each one ends with a line break and the columns of a copied table are lost.
 */
final class TableCellSeparator {

    private TableCellSeparator() {
    }

    /**
     * Replaces the line break after each cell with a tab, except after the last cell of a row.
     *
     * @param text     text of the document, starting at {@code offset}
     * @param offset   where {@code text} starts in the document
     * @param document the HTML document the text comes from
     * @return the text, with the same length
     */
    static @NotNull String separateWithTabs(@NotNull String text, int offset, @NotNull Document document) {
        StringBuilder result = new StringBuilder(text);
        for (int i = text.indexOf('\n'); i >= 0; i = text.indexOf('\n', i + 1)) {
            Element cell = cellAt(document, offset + i);
            if (cell != null && !isLastInRow(cell)) result.setCharAt(i, '\t');
        }
        return result.toString();
    }

    private static @Nullable Element cellAt(@NotNull Document document, int offset) {
        Element element = document.getDefaultRootElement();
        while (element != null && !isCell(element)) {
            element = element.isLeaf() ? null : element.getElement(element.getElementIndex(offset));
        }
        return element;
    }

    private static boolean isCell(@NotNull Element element) {
        Object tag = element.getAttributes().getAttribute(StyleConstants.NameAttribute);
        return tag == HTML.Tag.TD || tag == HTML.Tag.TH;
    }

    private static boolean isLastInRow(@NotNull Element cell) {
        return cell.getEndOffset() == cell.getParentElement().getEndOffset();
    }
}
