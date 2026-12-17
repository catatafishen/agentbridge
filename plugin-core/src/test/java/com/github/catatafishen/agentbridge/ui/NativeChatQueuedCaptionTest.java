package com.github.catatafishen.agentbridge.ui;

import kotlin.Unit;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * A prompt scheduled for when the usage limit resets is shown as a queued bubble with a countdown caption above it.
 * The caption must update in place, go away with the bubble, and restoring the bubble must hand back its text.
 */
public class NativeChatQueuedCaptionTest extends NativeMarkdownPaneTestBase {

    private static final String ID = "scheduled-send";
    private static final String TEXT = "Please continue with the task at hand.";
    private static final String CAPTION_PREFIX = "Usage limit reached";

    private final List<NativeChatPanel> panels = new ArrayList<>();

    @Override
    protected void tearDown() throws Exception {
        try {
            panels.forEach(NativeChatPanel::clear);
            panels.clear();
        } finally {
            super.tearDown();
        }
    }

    public void testTheCaptionIsShownAboveTheQueuedMessage() {
        NativeChatPanel panel = newPanel();

        panel.showQueuedMessage(ID, TEXT, "Usage limit reached. Sending at 18:21 (in 0:42:10)");

        assertEquals(List.of("Usage limit reached. Sending at 18:21 (in 0:42:10)"), captions(panel));
    }

    public void testUpdatingTheCaptionChangesItInPlace() {
        NativeChatPanel panel = newPanel();
        panel.showQueuedMessage(ID, TEXT, "Usage limit reached. Sending at 18:21 (in 0:42:10)");

        panel.updateQueuedMessageCaption(ID, "Usage limit reached. Sending at 18:21 (in 0:42:09)");

        assertEquals(List.of("Usage limit reached. Sending at 18:21 (in 0:42:09)"), captions(panel));
    }

    public void testShowingTheSameIdAgainReplacesTheBubble() {
        NativeChatPanel panel = newPanel();
        panel.showQueuedMessage(ID, TEXT, "Usage limit reached. first");

        panel.showQueuedMessage(ID, TEXT, "Usage limit reached. second");

        assertEquals(List.of("Usage limit reached. second"), captions(panel));
    }

    public void testRemovingTheMessageRemovesItsCaption() {
        NativeChatPanel panel = newPanel();
        panel.showQueuedMessage(ID, TEXT, "Usage limit reached. Sending soon");

        panel.removeQueuedMessage(ID);
        panel.updateQueuedMessageCaption(ID, "Usage limit reached. stale tick");

        assertTrue("a tick after removal must not bring the caption back", captions(panel).isEmpty());
    }

    public void testUpdatingAnUnknownIdDoesNothing() {
        NativeChatPanel panel = newPanel();

        panel.updateQueuedMessageCaption("nothing-here", "Usage limit reached. ignored");

        assertTrue(captions(panel).isEmpty());
    }

    public void testAMessageWithoutCaptionShowsNone() {
        NativeChatPanel panel = newPanel();

        panel.showQueuedMessage("queued-1", "a follow-up", null);

        assertTrue(captions(panel).isEmpty());
    }

    public void testRestoreToInputHandsBackTheScheduledText() {
        NativeChatPanel panel = newPanel();
        List<String> restored = new ArrayList<>();
        panel.setOnRestoreQueuedMessage((id, text) -> {
            restored.add(id + ":" + text);
            return Unit.INSTANCE;
        });
        panel.showQueuedMessage(ID, TEXT, "Usage limit reached. Sending soon");

        restoreButton(panel).doClick();

        assertEquals(List.of(ID + ":" + TEXT), restored);
    }

    private NativeChatPanel newPanel() {
        NativeChatPanel panel = new NativeChatPanel(getProject());
        panels.add(panel);
        return panel;
    }

    private static List<String> captions(NativeChatPanel panel) {
        List<JLabel> found = new ArrayList<>();
        collect(root(panel), JLabel.class, l -> l.getText() != null && l.getText().startsWith(CAPTION_PREFIX), found);
        return found.stream().map(JLabel::getText).toList();
    }

    private static JButton restoreButton(NativeChatPanel panel) {
        List<JButton> found = new ArrayList<>();
        collect(root(panel), JButton.class, b -> "Restore to input".equals(b.getToolTipText()), found);
        assertEquals("one restore button", 1, found.size());
        return found.get(0);
    }

    private static JComponent root(NativeChatPanel panel) {
        return ((ChatPanelApi) panel).getComponent();
    }

    private static <T extends Component> void collect(Component c, Class<T> type, Predicate<T> match, List<T> out) {
        if (type.isInstance(c) && match.test(type.cast(c))) out.add(type.cast(c));
        if (c instanceof Container container) {
            for (Component child : container.getComponents()) collect(child, type, match, out);
        }
    }
}
