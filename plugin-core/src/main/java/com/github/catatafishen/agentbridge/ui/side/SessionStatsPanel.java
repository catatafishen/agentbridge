package com.github.catatafishen.agentbridge.ui.side;

import com.github.catatafishen.agentbridge.model.PlanUsage;
import com.github.catatafishen.agentbridge.services.ActiveAgentManager;
import com.github.catatafishen.agentbridge.services.PlanUsageService;
import com.github.catatafishen.agentbridge.session.db.ConversationDatabase;
import com.github.catatafishen.agentbridge.session.db.ConversationStatistics;
import com.github.catatafishen.agentbridge.ui.AgentIconProvider;
import com.github.catatafishen.agentbridge.ui.BillingDisplayData;
import com.github.catatafishen.agentbridge.ui.BillingManager;
import com.github.catatafishen.agentbridge.ui.ProcessingTimerPanel;
import com.github.catatafishen.agentbridge.ui.SessionStatsSnapshot;
import com.github.catatafishen.agentbridge.ui.TimerDisplayFormatter;
import com.github.catatafishen.agentbridge.ui.UsageGraphPanel;
import com.github.catatafishen.agentbridge.ui.renderers.ToolRenderers;
import com.github.catatafishen.agentbridge.ui.util.VerticalScrollablePanel;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.messages.MessageBusConnection;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Side panel tab displaying session statistics as labeled rows: an optional
 * "Active turn" section (visible while the agent is processing, with elapsed time
 * inline in the header) and cumulative session totals (time, turns, tools, lines,
 * tokens, cost), followed by a thin billing usage graph with quota information,
 * the plan usage limits the connected agent reports (the Claude CLI does),
 * and a project-files tree at the bottom.
 *
 * <p>Lines-changed values are rendered with colored numbers (green for additions,
 * red for removals) and animate smoothly when the counts update.
 *
 * <p>Subscribes to change callbacks from both {@link ProcessingTimerPanel} and
 * {@link BillingManager} for a single, consistent refresh model.
 */
public final class SessionStatsPanel extends JPanel implements Disposable {

    private static final DateTimeFormatter RESET_DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy");
    private static final String LABEL_TOKENS = "Tokens";
    private static final String TOKENS_IN_OUT_SEP = " in / ";
    private static final String TOKENS_OUT_SUFFIX = " out";
    private static final String LABEL_TOOL_CALLS = "Tool calls";
    private static final String LABEL_LINES_CHANGED = "Lines changed";
    private static final String LABEL_FOREGROUND_KEY = "Label.foreground";

    private final transient ProcessingTimerPanel timerPanel;
    private final transient BillingManager billing;
    private final transient ActiveAgentManager agentManager;
    private Font smallFont;
    private final Color dimColor;
    private final transient Runnable switchListener;

    /**
     * Labels that use {@code smallFont} — re-populated in the constructor and refreshed in
     * {@link #updateUI()} so font size stays correct after IDE zoom-level changes.
     */
    private final List<JLabel> scalableLabels = new ArrayList<>();
    private final List<JLabel> boldScalableLabels = new ArrayList<>();

    private final transient SessionDiffAnimator sessionDiffAnimator = new SessionDiffAnimator();
    private final transient SessionDiffAnimator turnDiffAnimator = new SessionDiffAnimator();
    private final Timer animationTimer;

    // Selected client section
    private final JLabel clientIconLabel = new JLabel();
    private final JLabel clientNameLabel = new JLabel();

    // Current turn section (also displays the most recent completed turn between turns)
    private final JLabel turnHeaderLabel = new JLabel("Active turn");
    private final JLabel turnTimeValue = new JLabel();
    private final JLabel turnToolsValue = new JLabel();
    private final JLabel turnLinesValue = new JLabel();
    private final JLabel turnTokensRowLabel = new JLabel(LABEL_TOKENS);
    private final JLabel turnTokensValue = new JLabel();
    private final JLabel turnCostRowLabel = new JLabel("Cost");
    private final JLabel turnCostValue = new JLabel();
    private final JPanel turnToolsRow;
    private final JPanel turnLinesRow;
    private final JPanel turnTokensRow;
    private final JPanel turnCostRow;
    private final JPanel turnSection;

    // Session stats value labels
    private final JLabel timeValue = new JLabel();
    private final JLabel turnsValue = new JLabel();
    private final JLabel toolsValue = new JLabel();
    private final JLabel linesValue = new JLabel();
    private final JLabel tokensValue = new JLabel();
    private final JLabel costValue = new JLabel();

    // Dynamic labels whose text changes based on provider mode
    private final JLabel tokensRowLabel = new JLabel(LABEL_TOKENS);
    private final JLabel costRowLabel = new JLabel("Cost");
    private final JPanel turnsRow;
    private final JPanel sessionToolsRow;
    private final JPanel linesRow;
    private final JPanel tokensRow;
    private final JPanel costRow;

    // Billing section widgets
    private final JLabel usageValue = new JLabel();
    private final JLabel remainingValue = new JLabel();
    private final JLabel resetsValue = new JLabel();
    private final JPanel usageRow;
    private final JPanel remainingRow;
    private final JPanel resetsRow;
    private final JPanel billingSection;

    // Plan usage section: the subscription limits the connected agent reports. Its rows are one per limit window,
    // so they are rebuilt when the agent lists other windows.
    private final transient PlanUsageService planUsageService = PlanUsageService.getInstance();
    private final transient MessageBusConnection planUsageConnection;
    private final JLabel planUsageSuffix = new JLabel();
    private final JPanel planUsageGrid = new JPanel(new GridBagLayout());
    private final JPanel planUsageSection;
    private final List<JLabel> planUsageRowLabels = new ArrayList<>();
    private final Map<String, JLabel> planUsageValues = new HashMap<>();
    private JLabel planUsageOverageValue;
    private String planUsageRowsKey = "";

    // "Today" section — aggregates persisted turn_stats rows for the current local date,
    // across all agents. Independent of the in-memory Session totals (which only track
    // the current chat session).
    private final transient Project project;
    private final JLabel todayTimeValue = new JLabel();
    private final JLabel todayTurnsValue = new JLabel();
    private final JLabel todayToolsValue = new JLabel();
    private final JLabel todayLinesValue = new JLabel();
    private final JLabel todayTokensRowLabel = new JLabel(LABEL_TOKENS);
    private final JLabel todayTokensValue = new JLabel();
    private final JPanel todayToolsRow;
    private final JPanel todayLinesRow;
    private final JPanel todayTokensRow;
    private final JPanel todaySection;
    private final AtomicReference<TodayTotals> todayTotalsRef = new AtomicReference<>(TodayTotals.EMPTY);
    private long lastTodayQueryNanos = 0L;
    private static final long TODAY_REFRESH_INTERVAL_NANOS = 5_000_000_000L;

    public SessionStatsPanel(
        @NotNull Project project,
        @NotNull ProcessingTimerPanel timerPanel,
        @NotNull UsageGraphPanel usageGraphPanel,
        @NotNull BillingManager billing
    ) {
        super(new BorderLayout());
        this.project = project;
        this.timerPanel = timerPanel;
        this.billing = billing;
        this.agentManager = ActiveAgentManager.getInstance(project);

        this.smallFont = UIManager.getFont("Label.font").deriveFont((float) JBUI.scale(11));
        this.dimColor = JBUI.CurrentTheme.Label.disabledForeground();

        // Selected client section
        clientNameLabel.setFont(smallFont);
        scalableLabels.add(clientNameLabel);
        JPanel clientRow = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0));
        clientRow.setOpaque(false);
        clientRow.setBorder(BorderFactory.createEmptyBorder(0, JBUI.scale(8), JBUI.scale(4), JBUI.scale(8)));
        clientRow.add(clientIconLabel);
        clientRow.add(clientNameLabel);

        JPanel clientSection = new JPanel();
        clientSection.setLayout(new BoxLayout(clientSection, BoxLayout.Y_AXIS));
        clientSection.setOpaque(false);
        clientSection.add(createSectionHeader("Selected client"));
        clientSection.add(clientRow);
        leftAlignSection(clientSection);
        // Populate the icon + name BEFORE measuring preferred size in leftAlignChild —
        // otherwise the row is capped at the empty-label height (≈0px) and the value
        // becomes invisible after the asynchronous refreshClientSection() updates it.
        refreshClientSection();
        leftAlignChild(clientRow);

        // Current turn section — mirrors the Session grid layout (Time row first) so the
        // two visually align. Stays visible after the turn ends, then re-labels as "Last turn".
        JPanel turnHeader = createSectionHeader(turnHeaderLabel);

        JPanel turnGrid = new JPanel(new GridBagLayout());
        turnGrid.setOpaque(false);
        turnGrid.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(2), JBUI.scale(8), JBUI.scale(4), JBUI.scale(8)));

        int tRow = 0;
        addStatRow(turnGrid, tRow++, "Time", turnTimeValue);
        turnToolsRow = addStatRow(turnGrid, tRow++, LABEL_TOOL_CALLS, turnToolsValue);
        turnLinesRow = addStatRow(turnGrid, tRow++, LABEL_LINES_CHANGED, turnLinesValue);
        turnTokensRow = addStatRowWithLabel(turnGrid, tRow++, turnTokensRowLabel, turnTokensValue);
        turnCostRow = addStatRowWithLabel(turnGrid, tRow, turnCostRowLabel, turnCostValue);

        turnSection = new JPanel();
        turnSection.setLayout(new BoxLayout(turnSection, BoxLayout.Y_AXIS));
        turnSection.setOpaque(false);
        turnSection.add(turnHeader);
        turnSection.add(turnGrid);
        turnSection.setVisible(false);
        leftAlignSection(turnSection);
        leftAlignChild(turnGrid);

        // Session stats grid
        JPanel statsGrid = new JPanel(new GridBagLayout());
        statsGrid.setOpaque(false);
        statsGrid.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(4), JBUI.scale(8), JBUI.scale(4), JBUI.scale(8)));

        int row = 0;
        addStatRow(statsGrid, row++, "Time", timeValue);
        turnsRow = addStatRow(statsGrid, row++, "Prompts", turnsValue);
        sessionToolsRow = addStatRow(statsGrid, row++, LABEL_TOOL_CALLS, toolsValue);
        linesRow = addStatRow(statsGrid, row++, LABEL_LINES_CHANGED, linesValue);

        tokensRow = addStatRowWithLabel(statsGrid, row++, tokensRowLabel, tokensValue);
        costRow = addStatRowWithLabel(statsGrid, row, costRowLabel, costValue);

        // Today section — same row layout as Session, sourced from the persistent turn_stats DB.
        // Spans across all chat sessions for the current local date so users see how much they've
        // used the assistant today regardless of how many times they've reopened the IDE.
        JPanel todayGrid = new JPanel(new GridBagLayout());
        todayGrid.setOpaque(false);
        todayGrid.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(2), JBUI.scale(8), JBUI.scale(4), JBUI.scale(8)));
        int dRow = 0;
        addStatRow(todayGrid, dRow++, "Time", todayTimeValue);
        addStatRow(todayGrid, dRow++, "Prompts", todayTurnsValue);
        todayToolsRow = addStatRow(todayGrid, dRow++, LABEL_TOOL_CALLS, todayToolsValue);
        todayLinesRow = addStatRow(todayGrid, dRow++, LABEL_LINES_CHANGED, todayLinesValue);
        todayTokensRow = addStatRowWithLabel(todayGrid, dRow, todayTokensRowLabel, todayTokensValue);

        todaySection = new JPanel();
        todaySection.setLayout(new BoxLayout(todaySection, BoxLayout.Y_AXIS));
        todaySection.setOpaque(false);
        todaySection.add(createSectionHeader("Today"));
        todaySection.add(todayGrid);
        todaySection.setVisible(false);
        leftAlignSection(todaySection);
        leftAlignChild(todayGrid);

        // Usage graph — full-width sparkline rendered last in the Monthly quota section.
        // 5x taller than the original 20px to make trends visually readable at a glance.
        JPanel graphSection = new JPanel(new BorderLayout());
        graphSection.setOpaque(false);
        graphSection.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(6), JBUI.scale(8), JBUI.scale(2), JBUI.scale(8)));
        int graphH = JBUI.scale(100);
        usageGraphPanel.setPreferredSize(new Dimension(0, graphH));
        usageGraphPanel.setMinimumSize(new Dimension(0, graphH));
        usageGraphPanel.setMaximumSize(new Dimension(Integer.MAX_VALUE, graphH));
        graphSection.add(usageGraphPanel, BorderLayout.CENTER);

        // Billing stats grid
        JPanel billingGrid = new JPanel(new GridBagLayout());
        billingGrid.setOpaque(false);
        billingGrid.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(2), JBUI.scale(8), JBUI.scale(2), JBUI.scale(8)));

        // Section header inlines the data-source note ("via gh CLI") next to the bold
        // title — replacing the old standalone subtitle row that looked disconnected.
        JPanel billingHeader = createSectionHeaderWithSuffix("Monthly quota", "via gh CLI");

        int brow = 0;
        usageRow = addStatRow(billingGrid, brow++, "Used", usageValue);
        remainingRow = addStatRow(billingGrid, brow++, "Remaining", remainingValue);
        resetsRow = addStatRow(billingGrid, brow, "Resets", resetsValue);

        // Wrap the entire billing area in one section so we can hide all of it (including
        // the now-tall graph) when no billing data is available — avoids leaving a 100px gap.
        billingSection = new JPanel();
        billingSection.setLayout(new BoxLayout(billingSection, BoxLayout.Y_AXIS));
        billingSection.setOpaque(false);
        billingSection.add(billingHeader);
        billingSection.add(billingGrid);
        billingSection.add(graphSection);
        leftAlignSection(billingSection);
        leftAlignChild(billingGrid);
        leftAlignChild(graphSection);

        planUsageGrid.setOpaque(false);
        planUsageGrid.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(2), JBUI.scale(8), JBUI.scale(2), JBUI.scale(8)));
        planUsageSection = new JPanel();
        planUsageSection.setLayout(new BoxLayout(planUsageSection, BoxLayout.Y_AXIS));
        planUsageSection.setOpaque(false);
        planUsageSection.add(createSectionHeaderWithSuffix("Plan usage", planUsageSuffix));
        planUsageSection.add(planUsageGrid);
        planUsageSection.setVisible(false);
        leftAlignSection(planUsageSection);
        planUsageGrid.setAlignmentX(Component.LEFT_ALIGNMENT);

        // Assemble the stats content (pinned to the top)
        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setOpaque(false);
        JPanel sessionHeader = createSectionHeader("Session");
        content.add(clientSection);
        content.add(turnSection);
        content.add(sessionHeader);
        content.add(statsGrid);
        content.add(todaySection);
        content.add(billingSection);
        content.add(planUsageSection);
        // BoxLayout.Y_AXIS centers children with default CENTER_ALIGNMENT and sizes them
        // to their preferredWidth — section panels would visually float in the middle of
        // the side panel. Anchor each direct child of `content` at the left edge and let
        // it grow to the full width.
        leftAlignChild(sessionHeader);
        leftAlignChild(statsGrid);

        JPanel wrapper = new VerticalScrollablePanel();
        wrapper.setLayout(new BoxLayout(wrapper, BoxLayout.Y_AXIS));
        wrapper.setOpaque(false);
        content.setAlignmentX(Component.LEFT_ALIGNMENT);
        wrapper.add(content);

        JBScrollPane scrollPane = new JBScrollPane(wrapper);
        scrollPane.setBorder(JBUI.Borders.empty());
        scrollPane.setOpaque(false);
        scrollPane.getViewport().setOpaque(false);
        scrollPane.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scrollPane.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);

        add(scrollPane, BorderLayout.CENTER);

        animationTimer = new Timer(33, e -> {
            long now = System.currentTimeMillis();
            updateDiffLabels(now);
            repaint();
            if (!sessionDiffAnimator.isAnimating(now) && !turnDiffAnimator.isAnimating(now)) {
                ((Timer) e.getSource()).stop();
            }
        });
        animationTimer.setRepeats(true);

        switchListener = () -> ApplicationManager.getApplication().invokeLater(() -> {
            refreshClientSection();
            refresh();
        });
        agentManager.addSwitchListener(switchListener);
        planUsageConnection = ApplicationManager.getApplication().getMessageBus().connect();
        planUsageConnection.subscribe(PlanUsageService.TOPIC, (profileId, usage) -> {
            if (profileId.equals(agentManager.getActiveProfileId())) {
                ApplicationManager.getApplication().invokeLater(this::refresh);
            }
        });

        timerPanel.setOnStatsChanged(this::refresh);
        billing.setOnBillingChanged(this::refresh);
        refreshClientSection();
        refresh();
    }

    @Override
    public void dispose() {
        agentManager.removeSwitchListener(switchListener);
        timerPanel.setOnStatsChanged(null);
        billing.setOnBillingChanged(null);
        planUsageConnection.disconnect();
        animationTimer.stop();
    }

    /**
     * Re-derives {@code smallFont} at the new scale factor whenever the IDE zoom level changes.
     * IntelliJ fires {@code updateUI()} on all visible components when the user changes zoom,
     * but Swing won't re-apply a font that was explicitly set via {@code setFont()} — so labels
     * that use {@code smallFont} would stay at the pre-zoom pixel size without this override.
     *
     * <p>The {@code scalableLabels == null} guard is necessary: JPanel's constructor chain calls
     * {@code updateUI()} before this class's field initialisers run, so the lists are genuinely
     * null on that first invocation.
     */
    @Override
    @SuppressWarnings("java:S2583") // scalableLabels IS null on the first updateUI() call from super()
    public void updateUI() {
        super.updateUI();
        if (scalableLabels == null) return;
        smallFont = UIManager.getFont("Label.font").deriveFont((float) JBUI.scale(11));
        for (JLabel label : scalableLabels) label.setFont(smallFont);
        for (JLabel label : boldScalableLabels) label.setFont(smallFont.deriveFont(Font.BOLD));
        revalidate();
        repaint();
    }

    /**
     * Anchors a section wrapper panel (BoxLayout.Y_AXIS) at the left edge of its parent
     * BoxLayout.Y_AXIS container and stretches it horizontally so its left-aligned children
     * read against the side panel's left margin instead of being centered.
     */
    private static void leftAlignSection(JComponent section) {
        section.setAlignmentX(Component.LEFT_ALIGNMENT);
        section.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    /**
     * Anchors a single child component within a BoxLayout.Y_AXIS parent at the left edge
     * and lets it grow to full width while keeping its preferred height. Used for grids
     * and rows whose preferredWidth is less than the panel's width.
     */
    private static void leftAlignChild(JComponent child) {
        child.setAlignmentX(Component.LEFT_ALIGNMENT);
        Dimension pref = child.getPreferredSize();
        child.setMaximumSize(new Dimension(Integer.MAX_VALUE, pref.height));
    }

    private JPanel createSectionHeader(String title) {
        return createSectionHeader(new JLabel(title));
    }

    private JPanel createSectionHeader(JLabel label) {
        label.setFont(smallFont.deriveFont(Font.BOLD));
        label.setForeground(dimColor);
        boldScalableLabels.add(label);
        JPanel titleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0));
        titleRow.setOpaque(false);
        titleRow.setBorder(BorderFactory.createEmptyBorder(
            JBUI.scale(8), 0, JBUI.scale(2), 0));
        titleRow.add(label);

        // Hairline separator below the title visually unifies all section headers
        // across the side panel (Selected client / Active turn / Session / Monthly quota
        // / Project files) — the same divider treatment makes them read as a single
        // family of headers regardless of which createSectionHeader variant produced them.
        JSeparator divider = new JSeparator(SwingConstants.HORIZONTAL);
        divider.setForeground(JBUI.CurrentTheme.ToolWindow.borderColor());
        divider.setOpaque(false);
        divider.setAlignmentX(Component.LEFT_ALIGNMENT);

        JPanel header = new JPanel();
        header.setLayout(new BoxLayout(header, BoxLayout.Y_AXIS));
        header.setOpaque(false);
        header.setBorder(BorderFactory.createEmptyBorder(
            0, JBUI.scale(8), JBUI.scale(2), JBUI.scale(8)));
        titleRow.setAlignmentX(Component.LEFT_ALIGNMENT);
        header.add(titleRow);
        header.add(divider);
        // Force the header to fill the full width of its BoxLayout.Y_AXIS parent so
        // the FlowLayout-LEFT title row can anchor at the left edge. Without this,
        // BoxLayout sizes the header to its (small) preferredSize and the default
        // CENTER_ALIGNMENT centers it, making the title appear in the middle.
        header.setAlignmentX(Component.LEFT_ALIGNMENT);
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, header.getPreferredSize().height));
        return header;
    }

    /**
     * Section header with a non-bold dim suffix (e.g. data-source note) shown next to the
     * bold title. Keeps the title's visual weight while inlining the supplemental info that
     * would otherwise need its own subtitle row.
     */
    private JPanel createSectionHeaderWithSuffix(String title, String suffix) {
        return createSectionHeaderWithSuffix(title, new JLabel(suffix));
    }

    private JPanel createSectionHeaderWithSuffix(String title, JLabel suffixLabel) {
        JPanel header = createSectionHeader(title);
        suffixLabel.setFont(smallFont);
        suffixLabel.setForeground(dimColor);
        scalableLabels.add(suffixLabel);
        // The header is now a vertical box (title row + divider). The first child
        // is the title FlowLayout row — append the suffix label there so it appears
        // inline next to the bold title (matching the original behaviour).
        if (header.getComponentCount() > 0 && header.getComponent(0) instanceof JPanel titleRow) {
            titleRow.add(suffixLabel);
        } else {
            header.add(suffixLabel);
        }
        return header;
    }

    private JPanel addStatRow(JPanel grid, int row, String labelText, JLabel value) {
        return addStatRowWithLabel(grid, row, new JLabel(labelText), value);
    }

    private JPanel addStatRowWithLabel(JPanel grid, int row, JLabel label, JLabel value) {
        label.setFont(smallFont);
        label.setForeground(UIManager.getColor(LABEL_FOREGROUND_KEY));
        value.setFont(smallFont);
        scalableLabels.add(label);
        scalableLabels.add(value);
        // Right-align values so columns line up cleanly across sections; label stays left.
        value.setHorizontalAlignment(SwingConstants.RIGHT);

        JPanel rowPanel = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        rowPanel.setOpaque(false);
        rowPanel.add(label, BorderLayout.WEST);
        rowPanel.add(value, BorderLayout.CENTER);

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.weightx = 1.0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(0, 0, JBUI.scale(4), 0);
        grid.add(rowPanel, gbc);
        return rowPanel;
    }

    private void refresh() {
        SessionStatsSnapshot snap = timerPanel.getSessionSnapshot();
        BillingDisplayData bill = billing.getBillingDisplayData();
        long now = System.currentTimeMillis();

        sessionDiffAnimator.update(snap.getSessionLinesAdded(), snap.getSessionLinesRemoved(), now);
        turnDiffAnimator.update(snap.getTurnLinesAdded(), snap.getTurnLinesRemoved(), now);

        refreshTurnSection(snap);
        refreshSessionStats(snap);
        refreshTodayStats(snap);
        refreshBilling(bill);
        refreshPlanUsage(Instant.ofEpochMilli(now));
        updateDiffLabels(now);
        startAnimationTimerIfNeeded(now);

        revalidate();
        repaint();
    }

    private void refreshClientSection() {
        String profileId = agentManager.getActiveProfileId();
        Icon icon = AgentIconProvider.INSTANCE.getIconForProfile(profileId);
        clientIconLabel.setIcon(icon);
        clientNameLabel.setText(agentManager.getActiveProfile().getDisplayName());
    }

    private void refreshTurnSection(SessionStatsSnapshot snap) {
        // Show the section whenever there's any turn worth displaying — either an active
        // turn or at least one completed turn in this session. Previously the section was
        // hidden between turns, leaving users without a record of their last prompt's cost.
        boolean hasTurn = snap.isRunning() || snap.getSessionTurnCount() > 0;
        if (!hasTurn) {
            turnSection.setVisible(false);
            return;
        }
        turnSection.setVisible(true);
        turnHeaderLabel.setText(snap.isRunning() ? "Active prompt" : "Last prompt");

        // Time as a labeled row (mirrors the Session section) instead of inline in the
        // header — the two sections now align visually.
        turnTimeValue.setText(TimerDisplayFormatter.INSTANCE.formatElapsedTime(snap.getTurnElapsedSec()));
        int turnTools = snap.getTurnToolCalls();
        turnToolsValue.setText(String.valueOf(turnTools));
        // Hide zero-value rows to reduce visual noise — a row of "0"s conveys no signal.
        turnToolsRow.setVisible(turnTools > 0);
        long turnLines = (long) snap.getTurnLinesAdded() + snap.getTurnLinesRemoved();
        turnLinesRow.setVisible(turnLines > 0);

        refreshTurnTokenCostRows(snap);
    }

    private void refreshTurnTokenCostRows(SessionStatsSnapshot snap) {
        long turnTok = (long) snap.getTurnInputTokens() + snap.getTurnOutputTokens();
        Double turnCost = snap.getTurnCostUsd();
        boolean hasTurnUsage = turnTok > 0 || (turnCost != null && turnCost > 0.0);
        if (hasTurnUsage) {
            turnTokensRowLabel.setText(LABEL_TOKENS);
            turnTokensValue.setText(
                TimerDisplayFormatter.INSTANCE.formatTokenCount(snap.getTurnInputTokens()) +
                    TOKENS_IN_OUT_SEP +
                    TimerDisplayFormatter.INSTANCE.formatTokenCount(snap.getTurnOutputTokens()) +
                    TOKENS_OUT_SUFFIX);
            // Hide the token row when the agent reports no per-turn billing tokens; the cost
            // row still shows (cost-only usage_update agents).
            turnTokensRow.setVisible(turnTok > 0);
            turnCostRowLabel.setText("Cost");
            turnCostValue.setText(TimerDisplayFormatter.INSTANCE.formatCost(turnCost != null ? turnCost : 0.0));
            turnCostRow.setVisible(true);
        } else {
            turnTokensRow.setVisible(false);
            turnCostRow.setVisible(false);
        }
    }

    private void refreshSessionStats(SessionStatsSnapshot snap) {
        timeValue.setText(TimerDisplayFormatter.INSTANCE.formatElapsedTime(snap.getSessionTotalTimeSec()));
        int turns = snap.getSessionTurnCount();
        turnsValue.setText(String.valueOf(turns));
        turnsRow.setVisible(turns > 0);
        int sessionTools = snap.getSessionToolCalls();
        toolsValue.setText(String.valueOf(sessionTools));
        sessionToolsRow.setVisible(sessionTools > 0);
        long sessionLines = (long) snap.getSessionLinesAdded() + snap.getSessionLinesRemoved();
        linesRow.setVisible(sessionLines > 0);

        long totalTokens = snap.getSessionInputTokens() + snap.getSessionOutputTokens();
        if (totalTokens > 0 || snap.getSessionCostUsd() > 0.0) {
            tokensRowLabel.setText(LABEL_TOKENS);
            tokensValue.setText(
                TimerDisplayFormatter.INSTANCE.formatTokenCount(snap.getSessionInputTokens()) +
                    TOKENS_IN_OUT_SEP +
                    TimerDisplayFormatter.INSTANCE.formatTokenCount(snap.getSessionOutputTokens()) +
                    TOKENS_OUT_SUFFIX);
            // Hide the token row when the agent reports no billing tokens; the cost row still
            // shows (cost-only usage_update agents).
            tokensRow.setVisible(totalTokens > 0);
            costRowLabel.setText("Cost");
            costValue.setText(TimerDisplayFormatter.INSTANCE.formatCost(snap.getSessionCostUsd()));
            costRow.setVisible(true);
        } else {
            tokensRow.setVisible(false);
            costRow.setVisible(false);
        }
    }

    private void updateDiffLabels(long now) {
        Color addColor = ToolRenderers.INSTANCE.getADD_COLOR();
        Color delColor = ToolRenderers.INSTANCE.getDEL_COLOR();

        SessionDiffAnimator.DiffCounts sCounts = sessionDiffAnimator.displayCounts(now);
        String sHtml = TimerDisplayFormatter.formatDiffCountHtml(
            sCounts.added(), sCounts.removed(), addColor, delColor);
        linesValue.setText(sHtml.isEmpty() ? "—" : sHtml);

        if (turnSection.isVisible()) {
            SessionDiffAnimator.DiffCounts tCounts = turnDiffAnimator.displayCounts(now);
            String tHtml = TimerDisplayFormatter.formatDiffCountHtml(
                tCounts.added(), tCounts.removed(), addColor, delColor);
            turnLinesValue.setText(tHtml.isEmpty() ? "—" : tHtml);
        }
    }

    private void startAnimationTimerIfNeeded(long now) {
        if (sessionDiffAnimator.isAnimating(now) || turnDiffAnimator.isAnimating(now)) {
            if (!animationTimer.isRunning()) animationTimer.start();
        } else {
            animationTimer.stop();
        }
    }

    private void refreshBilling(BillingDisplayData bill) {
        boolean hasBilling = bill.getEntitlement() > 0 || bill.getUnlimited();
        // Hide the entire section (header + grid + 100px graph) when no billing data —
        // otherwise a tall empty graph leaves a visually broken gap in the side panel.
        billingSection.setVisible(hasBilling);

        if (bill.getUnlimited()) {
            usageValue.setText("Unlimited");
            usageRow.setVisible(true);
            remainingRow.setVisible(false);
        } else if (bill.getEntitlement() > 0) {
            usageValue.setText(bill.getEstimatedUsed() + " / " + bill.getEntitlement());
            usageRow.setVisible(true);
            int remaining = bill.getEstimatedRemaining();
            if (remaining < 0) {
                remainingValue.setText("Over by " + (-remaining));
                remainingValue.setForeground(JBUI.CurrentTheme.Label.errorForeground());
            } else {
                remainingValue.setText(String.valueOf(remaining));
                remainingValue.setForeground(UIManager.getColor(LABEL_FOREGROUND_KEY));
            }
            remainingRow.setVisible(true);
        } else {
            usageRow.setVisible(false);
            remainingRow.setVisible(false);
        }

        if (!bill.getResetDate().isEmpty()) {
            try {
                LocalDate reset = LocalDate.parse(bill.getResetDate(), DateTimeFormatter.ISO_LOCAL_DATE);
                resetsValue.setText(reset.format(RESET_DATE_FMT));
                resetsRow.setVisible(hasBilling);
            } catch (DateTimeParseException ignored) {
                resetsRow.setVisible(false);
            }
        } else {
            resetsRow.setVisible(false);
        }
    }

    private void refreshPlanUsage(Instant now) {
        PlanUsage usage = planUsageService.latest(agentManager.getActiveProfileId());
        planUsageSection.setVisible(usage != null);
        if (usage == null) return;
        planUsageSuffix.setText("via " + agentManager.getActiveProfile().getDisplayName());
        String overage = PlanUsageFormatter.overage(usage, now);
        List<String> windowIds = usage.windows().stream().map(PlanUsage.Window::id).toList();
        String rowsKey = String.join(",", windowIds) + (overage != null ? ";overage" : "");
        if (!rowsKey.equals(planUsageRowsKey)) rebuildPlanUsageRows(windowIds, overage != null, rowsKey);

        ZoneId zone = ZoneId.systemDefault();
        for (PlanUsage.Window window : usage.windows()) {
            JLabel value = planUsageValues.get(window.id());
            value.setText(PlanUsageFormatter.value(window, now, zone));
            value.setForeground(PlanUsageFormatter.isAlert(window, now)
                ? JBUI.CurrentTheme.Label.errorForeground()
                : UIManager.getColor(LABEL_FOREGROUND_KEY));
        }
        if (planUsageOverageValue != null) planUsageOverageValue.setText(overage);
    }

    private void rebuildPlanUsageRows(List<String> windowIds, boolean withOverage, String rowsKey) {
        scalableLabels.removeAll(planUsageRowLabels);
        planUsageRowLabels.clear();
        planUsageValues.clear();
        planUsageGrid.removeAll();
        int row = 0;
        for (String id : windowIds) {
            JLabel value = new JLabel();
            planUsageValues.put(id, value);
            addPlanUsageRow(row++, PlanUsageFormatter.label(id), value);
        }
        planUsageOverageValue = withOverage ? new JLabel() : null;
        if (planUsageOverageValue != null) addPlanUsageRow(row, "Extra usage", planUsageOverageValue);
        planUsageRowsKey = rowsKey;
        // The grid's height cap follows its rows (see leftAlignChild).
        leftAlignChild(planUsageGrid);
    }

    private void addPlanUsageRow(int row, String labelText, JLabel value) {
        JLabel label = new JLabel(labelText);
        addStatRowWithLabel(planUsageGrid, row, label, value);
        planUsageRowLabels.add(label);
        planUsageRowLabels.add(value);
    }

    /**
     * Aggregates today's persisted turn_stats rows across all agents and updates the
     * Today section. Throttled — at most one DB query every {@code TODAY_REFRESH_INTERVAL_NANOS}
     * nanoseconds, executed on a pooled thread; UI updates are marshalled to the EDT.
     * The cached {@link TodayTotals} is rendered immediately so the panel stays responsive
     * even when no fresh query has fired yet.
     */
    private void refreshTodayStats(SessionStatsSnapshot snap) {
        long nowNanos = System.nanoTime();
        if (nowNanos - lastTodayQueryNanos > TODAY_REFRESH_INTERVAL_NANOS) {
            lastTodayQueryNanos = nowNanos;
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                try {
                    LocalDate today = LocalDate.now();
                    String iso = today.format(DateTimeFormatter.ISO_LOCAL_DATE);
                    List<ConversationStatistics.DailyTurnAggregate> rows =
                        ConversationStatistics.queryDailyTurnStats(ConversationDatabase.getInstance(project), iso, iso);
                    int turns = 0;
                    int tools = 0;
                    long inTok = 0;
                    long outTok = 0;
                    long linesAdded = 0;
                    long linesRemoved = 0;
                    long durMs = 0;
                    for (ConversationStatistics.DailyTurnAggregate r : rows) {
                        turns += r.turns();
                        tools += r.toolCalls();
                        inTok += r.inputTokens();
                        outTok += r.outputTokens();
                        linesAdded += r.linesAdded();
                        linesRemoved += r.linesRemoved();
                        durMs += r.durationMs();
                    }
                    TodayTotals totals = new TodayTotals(turns, tools, inTok, outTok,
                        linesAdded, linesRemoved, durMs);
                    todayTotalsRef.set(totals);
                    ApplicationManager.getApplication().invokeLater(() -> {
                        SessionStatsSnapshot currentSnap = timerPanel.getSessionSnapshot();
                        applyTodayTotals(totals, currentSnap);
                    });
                } catch (Exception ignored) {
                    // Stats are advisory — never let a query failure crash the UI refresh loop.
                }
            });
        }
        applyTodayTotals(todayTotalsRef.get(), snap);
    }

    private void applyTodayTotals(TodayTotals t, SessionStatsSnapshot snap) {
        // Add the active turn's elapsed time on top of the DB-persisted aggregate so the
        // "Today — Time" counter ticks live during a turn, matching Turn / Session timers.
        // Persisted rows only land in turn_stats on stop(), so without this addend the row
        // would freeze for the duration of every turn.
        long liveDurMs = t.durationMs() + (snap.isRunning() ? snap.getTurnElapsedSec() * 1000L : 0L);
        // Show the section as soon as a turn is in flight today, even before any turn has
        // been persisted, so the user gets immediate feedback on first use of the day.
        boolean hasActivity = t.turns() > 0 || (snap.isRunning() && snap.getTurnElapsedSec() > 0);
        if (!hasActivity) {
            todaySection.setVisible(false);
            return;
        }
        todaySection.setVisible(true);
        todayTimeValue.setText(TimerDisplayFormatter.INSTANCE.formatElapsedTime(liveDurMs / 1000));
        int liveTurns = t.turns() + (snap.isRunning() ? 1 : 0);
        todayTurnsValue.setText(String.valueOf(liveTurns));
        todayToolsValue.setText(String.valueOf(t.toolCalls()));
        todayToolsRow.setVisible(t.toolCalls() > 0);
        long lines = t.linesAdded() + t.linesRemoved();
        String linesHtml = TimerDisplayFormatter.formatDiffCountHtml(
            (int) t.linesAdded(), (int) t.linesRemoved(),
            ToolRenderers.INSTANCE.getADD_COLOR(), ToolRenderers.INSTANCE.getDEL_COLOR());
        todayLinesValue.setText(lines > 0 ? linesHtml : "0");
        todayLinesRow.setVisible(lines > 0);

        long totalTokens = t.inputTokens() + t.outputTokens();
        if (totalTokens > 0) {
            todayTokensRowLabel.setText(LABEL_TOKENS);
            todayTokensValue.setText(
                TimerDisplayFormatter.INSTANCE.formatTokenCount(t.inputTokens()) +
                    TOKENS_IN_OUT_SEP +
                    TimerDisplayFormatter.INSTANCE.formatTokenCount(t.outputTokens()) +
                    TOKENS_OUT_SUFFIX);
            todayTokensRow.setVisible(true);
        } else {
            todayTokensRow.setVisible(false);
        }
    }

    /**
     * Snapshot of today's aggregated turn stats across all agents. Held in an
     * {@link AtomicReference} so the pooled-thread query and the EDT render path
     * never trip over each other.
     */
    private record TodayTotals(
        int turns,
        int toolCalls,
        long inputTokens,
        long outputTokens,
        long linesAdded,
        long linesRemoved,
        long durationMs
    ) {
        static final TodayTotals EMPTY = new TodayTotals(0, 0, 0, 0, 0, 0, 0);
    }

}
