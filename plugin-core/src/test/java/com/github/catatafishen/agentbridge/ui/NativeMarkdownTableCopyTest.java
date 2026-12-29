package com.github.catatafishen.agentbridge.ui;

import javax.swing.TransferHandler;
import javax.swing.text.BadLocationException;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;

/**
 * A table selected in a chat bubble is copied with tabs between its columns and a line break after each row.
 */
public class NativeMarkdownTableCopyTest extends NativeMarkdownPaneTestBase {

    private static final String TABLE = """
        | Name | Size |
        |------|------|
        | alpha **bold** | 1 |
        | beta | 2 |
        """;

    private NativeMarkdownPane pane;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pane = new NativeMarkdownPane(new FileNavigator(getProject()));
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            pane.dispose();
        } finally {
            super.tearDown();
        }
    }

    public void testCellsAreSeparatedByTabsAndRowsByLineBreaks() {
        assertEquals("Name\tSize\nalpha bold\t1\nbeta\t2", selectAll(TABLE));
    }

    public void testAnEmptyCellKeepsItsColumn() {
        assertEquals("a\tb\tc\n1\t\t3", selectAll("""
            | a | b | c |
            |---|---|---|
            | 1 |  | 3 |
            """));
    }

    public void testTextAroundTheTableKeepsItsLineBreaks() {
        assertEquals("Before\nName\tSize\nalpha bold\t1\nbeta\t2\nAfter",
            selectAll("Before\n\n" + TABLE + "\nAfter"));
    }

    public void testACodeBlockKeepsItsLineBreaks() {
        assertEquals("one\ntwo", selectAll("```\none\ntwo\n```"));
    }

    public void testASelectionWithinOneCellIsCopiedAsItIs() throws BadLocationException {
        assertEquals("pha bo", select(TABLE, "pha", "ld"));
    }

    public void testASelectionFromTheMiddleOfOneRowToTheNextKeepsTheColumns() throws BadLocationException {
        assertEquals("bold\t1\nbe", select(TABLE, "bold", "ta"));
    }

    public void testCopyPutsTheTabsOnTheClipboard() throws Exception {
        Clipboard clipboard = new Clipboard("test");
        selectAll(TABLE);

        pane.getTransferHandler().exportToClipboard(pane, clipboard, TransferHandler.COPY);

        String copied = (String) clipboard.getData(DataFlavor.stringFlavor);
        assertEquals("Name\tSize\nalpha bold\t1\nbeta\t2", copied.strip());
    }

    public void testNothingSelectedIsNoText() {
        pane.setCompleteMarkdown(TABLE);

        assertNull(pane.getSelectedText());
    }

    private String selectAll(String markdown) {
        pane.setCompleteMarkdown(markdown);
        pane.selectAll();
        return pane.getSelectedText().strip();
    }

    /** Selects from the start of one text up to the start of another one after it. */
    private String select(String markdown, String from, String upTo) throws BadLocationException {
        pane.setCompleteMarkdown(markdown);
        String text = pane.getDocument().getText(0, pane.getDocument().getLength());
        int start = text.indexOf(from);
        pane.select(start, text.indexOf(upTo, start + from.length()));
        return pane.getSelectedText();
    }
}
