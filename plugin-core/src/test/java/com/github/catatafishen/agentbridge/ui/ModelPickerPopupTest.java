package com.github.catatafishen.agentbridge.ui;

import com.github.catatafishen.agentbridge.session.db.ConversationDatabase;
import com.github.catatafishen.agentbridge.ui.util.ModelGrouper;
import com.intellij.icons.AllIcons;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.util.Disposer;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.UIUtil;
import kotlin.Unit;

import javax.swing.JComponent;
import java.awt.event.ActionEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.util.ArrayList;
import java.util.List;

/**
 * The model picker marks the selected model, shows it even in a collapsed section, and starts keyboard navigation on it.
 */
public class ModelPickerPopupTest extends BasePlatformTestCase {

    private static final String OPEN_SECTION = "Picker Test Open";
    private static final String COLLAPSED_SECTION = "Picker Test Collapsed";
    private static final String EXPANDED_KEY_PREFIX = "agentbridge.picker.expanded.";
    private static final String ACTIVATE = "activateRow";
    private static final int NONE = -1;

    private final List<Integer> picked = new ArrayList<>();

    @Override
    protected void tearDown() throws Exception {
        try {
            PropertiesComponent.getInstance().unsetValue(EXPANDED_KEY_PREFIX + OPEN_SECTION);
            PropertiesComponent.getInstance().unsetValue(EXPANDED_KEY_PREFIX + COLLAPSED_SECTION);
            // PsiBridgeStartup opens the conversation DB when the test project opens; close it before the
            // framework deletes the project dir (Windows: "being used by another process").
            ConversationDatabase.getInstance(getProject()).dispose();
        } finally {
            super.tearDown();
        }
    }

    public void testOnlyTheSelectedModelHasACheckmark() {
        assertEquals(List.of("Model 1"), checkedModels(open(1)));
    }

    public void testNoModelHasACheckmarkWhenNoneIsSelected() {
        assertEquals(List.of(), checkedModels(open(NONE)));
    }

    public void testEveryModelNameStartsAtTheSameOffset() {
        List<Integer> iconWidths = modelLabels(open(1)).stream().map(l -> l.getIcon().getIconWidth()).distinct().toList();

        assertEquals(List.of(AllIcons.Actions.Checked.getIconWidth()), iconWidths);
    }

    public void testACollapsedSectionOpensForTheSelectedModelWithoutSavingIt() {
        assertTrue(isShown(open(3), "Model 3"));

        assertNull(PropertiesComponent.getInstance().getValue(EXPANDED_KEY_PREFIX + COLLAPSED_SECTION));
    }

    public void testASectionTheUserCollapsedOpensForTheSelectedModelAndStaysSavedAsCollapsed() {
        PropertiesComponent.getInstance().setValue(EXPANDED_KEY_PREFIX + OPEN_SECTION, "false");

        assertTrue(isShown(open(1), "Model 1"));

        assertEquals("false", PropertiesComponent.getInstance().getValue(EXPANDED_KEY_PREFIX + OPEN_SECTION));
    }

    public void testACollapsedSectionWithoutTheSelectedModelStaysCollapsed() {
        assertFalse(isShown(open(1), "Model 3"));
    }

    public void testEnterRightAfterOpeningKeepsTheSelectedModel() {
        press(open(1), ACTIVATE);

        assertEquals(List.of(1), picked);
    }

    public void testArrowKeysStartFromTheSelectedModel() {
        JBPopup popup = open(1);

        press(popup, "moveUp");
        press(popup, ACTIVATE);

        assertEquals(List.of(0), picked);
    }

    public void testEnterKeepsTheSelectedModelAfterASectionAboveItWasCollapsed() {
        JBPopup popup = open(3);

        click(header(popup, OPEN_SECTION));
        assertFalse(isShown(popup, "Model 1"));
        press(popup, ACTIVATE);

        assertEquals(List.of(3), picked);
    }

    public void testCollapsingTheSelectedModelsSectionMovesFocusToItsHeader() {
        JBPopup popup = open(1);
        click(header(popup, OPEN_SECTION));
        assertFalse(isShown(popup, "Model 1"));

        press(popup, ACTIVATE);

        assertTrue(isShown(popup, "Model 1"));
        assertEquals(List.of(), picked);
    }

    public void testStarringAnotherModelKeepsTheFocusedModel() {
        JBPopup popup = open(1);
        press(popup, "moveDown");

        click(star(popup, "Model 0"));
        press(popup, ACTIVATE);

        assertEquals(List.of(2), picked);
    }

    public void testUnstarringTheSelectedModelKeepsItInViewInACollapsedSection() {
        JBPopup popup = open(3, List.of(
            new ModelGrouper.Group(ModelGrouper.FAVORITES, List.of(model(3, COLLAPSED_SECTION, true)), false),
            new ModelGrouper.Group(COLLAPSED_SECTION, List.of(model(4, COLLAPSED_SECTION, false)), true)));
        assertFalse(isShown(popup, "Model 4"));

        click(star(popup, "Model 3"));

        assertTrue(isShown(popup, "Model 3"));
        assertEquals(List.of("Model 3"), checkedModels(popup));
        assertNull(PropertiesComponent.getInstance().getValue(EXPANDED_KEY_PREFIX + COLLAPSED_SECTION));
    }

    /** Models 0 to 2 are in a section that starts open, 3 and 4 in one that starts collapsed. */
    private JBPopup open(int selectedModelIndex) {
        return open(selectedModelIndex, List.of(
            new ModelGrouper.Group(OPEN_SECTION, List.of(
                model(0, OPEN_SECTION, false), model(1, OPEN_SECTION, false), model(2, OPEN_SECTION, false)), false),
            new ModelGrouper.Group(COLLAPSED_SECTION, List.of(
                model(3, COLLAPSED_SECTION, false), model(4, COLLAPSED_SECTION, false)), true)));
    }

    private JBPopup open(int selectedModelIndex, List<ModelGrouper.Group> groups) {
        ModelPickerPopup picker = new ModelPickerPopup(groups, selectedModelIndex);
        picker.setOnModelSelected(index -> {
            picked.add(index);
            return Unit.INSTANCE;
        });
        JBPopup popup = picker.createPopup();
        Disposer.register(getTestRootDisposable(), popup);
        return popup;
    }

    private static ModelGrouper.GroupedModel model(int index, String section, boolean favorite) {
        return new ModelGrouper.GroupedModel(index, "model-" + index, "Model " + index, favorite, null, section, null);
    }

    private static List<JBLabel> modelLabels(JBPopup popup) {
        return UIUtil.findComponentsOfType(popup.getContent(), JBLabel.class).stream()
            .filter(label -> label.getText().startsWith("Model "))
            .toList();
    }

    private static List<String> checkedModels(JBPopup popup) {
        return modelLabels(popup).stream()
            .filter(label -> label.getIcon() == AllIcons.Actions.Checked)
            .map(JBLabel::getText)
            .toList();
    }

    private static boolean isShown(JBPopup popup, String modelName) {
        return label(popup, modelName).getParent().isVisible();
    }

    private static JBLabel header(JBPopup popup, String section) {
        return UIUtil.findComponentsOfType(popup.getContent(), JBLabel.class).stream()
            .filter(label -> label.getText().endsWith(section))
            .findFirst().orElseThrow();
    }

    private static JBLabel star(JBPopup popup, String modelName) {
        return UIUtil.findComponentsOfType((JComponent) label(popup, modelName).getParent(), JBLabel.class).stream()
            .filter(label -> !label.getText().equals(modelName))
            .findFirst().orElseThrow();
    }

    private static JBLabel label(JBPopup popup, String modelName) {
        return modelLabels(popup).stream()
            .filter(label -> label.getText().equals(modelName))
            .findFirst().orElseThrow();
    }

    private static void click(JBLabel label) {
        MouseEvent click = new MouseEvent(label, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false);
        for (MouseListener listener : label.getMouseListeners()) listener.mouseClicked(click);
    }

    private static void press(JBPopup popup, String action) {
        JBScrollPane list = UIUtil.findComponentOfType(popup.getContent(), JBScrollPane.class);
        assertNotNull(list);
        list.getActionMap().get(action).actionPerformed(new ActionEvent(list, ActionEvent.ACTION_PERFORMED, action));
    }
}
