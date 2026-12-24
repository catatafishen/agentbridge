package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.bridge.EntryData
import com.github.catatafishen.agentbridge.bridge.MessageFormatter
import com.github.catatafishen.agentbridge.bridge.NudgeSource
import com.github.catatafishen.agentbridge.bridge.PermissionResponse
import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.client.nested.NestedSessionChatView
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat
import com.github.catatafishen.agentbridge.psi.review.EditApprovalDiffTabs
import com.github.catatafishen.agentbridge.services.*
import com.github.catatafishen.agentbridge.session.BackgroundSubAgentNotes
import com.github.catatafishen.agentbridge.session.SubAgentTextBreaks
import com.github.catatafishen.agentbridge.settings.McpServerSettings
import com.github.catatafishen.agentbridge.ui.renderers.ToolRenderers
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import org.jetbrains.annotations.TestOnly
import org.jetbrains.annotations.VisibleForTesting
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.*
import javax.swing.*
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import kotlin.math.max
import kotlin.math.min

/**
 * Native Swing implementation of [ChatPanelApi] with styled chat bubbles,
 * tool chips with animated ring indicators, and collapsible thinking sections.
 *
 * Agent text bubbles use [NativeMarkdownPane] to render markdown as HTML via
 * [MarkdownRenderer], supporting tables, code blocks, headings, lists, bold,
 * inline code, blockquotes, and clickable file/git links.
 *
 * Visually matches the JCEF panel layout: user bubbles are right-aligned with
 * a blue tint, agent bubbles are left-aligned with a green tint, tool calls
 * appear as compact colored chips in a horizontal strip, and thinking text
 * is displayed in a collapsible gray block.
 */
class NativeChatPanel(private val project: Project) : ChatPanelApi {

    override var onQuickReply: ((String) -> Unit)? = null
    override var onStatusMessage: ((type: String, message: String) -> Unit)? = null
    var onLoadMoreRequested: (() -> Unit)? = null
    var onAutoScrollDisabled: (() -> Unit)? = null
    var onAutoScrollEnabled: (() -> Unit)? = null

    /** The name the agent gives a model id, or null when it does not list that model. */
    var modelName: (String) -> String? = { null }

    /** Invoked when the user clicks the ↓ button on a pending nudge bubble. */
    var onCancelNudge: ((id: String) -> Unit)? = null

    /**
     * Whether thinking (reasoning) content is rendered as chip + bubble in the chat.
     * Read once at construction from the project preference [PREF_SHOW_THINKING]
     * (default on) and updated through [setThinkingDisplayEnabled], which persists
     * the new value and applies it to already-rendered strips.
     */
    @Volatile
    var thinkingDisplayEnabled: Boolean = PropertiesComponent.getInstance(project)
        .getBoolean(PREF_SHOW_THINKING, true)
        private set

    /**
     * Toggles the thinking display at runtime. Hiding collapses every visible thought
     * bubble immediately, including those of earlier turns and sub-agents; the
     * Thinking…/Thought chips stay mounted so the user can still see (and click open)
     * what the agent thought. Re-showing expands only the bubble of the turn that is
     * still streaming (even if the user had collapsed it by hand); bubbles of finished
     * turns and sub-agents stay collapsed until the user opens them.
     */
    fun setThinkingDisplayEnabled(enabled: Boolean) {
        if (thinkingDisplayEnabled == enabled) return
        thinkingDisplayEnabled = enabled
        PropertiesComponent.getInstance(project).setValue(PREF_SHOW_THINKING, enabled, true)
        applyThinkingDisplay()
    }

    /**
     * Whether sub-agent sections (the prompt bubble and the row with the sub-agent's own chips, reasoning and
     * text) are shown in the chat. Their chips in the main agent's row always stay. Nested sessions are not
     * sub-agents here and always show. Read from the project preference [PREF_SHOW_SUB_AGENTS] (default on).
     */
    @Volatile
    var subAgentSectionsVisible: Boolean = PropertiesComponent.getInstance(project)
        .getBoolean(PREF_SHOW_SUB_AGENTS, true)
        private set

    /**
     * Shows or hides every sub-agent section already in the chat and those still to come, and persists the
     * choice. Hidden sections keep receiving content, so showing them again shows everything.
     */
    fun setSubAgentSectionsVisible(visible: Boolean) {
        if (subAgentSectionsVisible == visible) return
        subAgentSectionsVisible = visible
        PropertiesComponent.getInstance(project).setValue(PREF_SHOW_SUB_AGENTS, visible, true)
        for (section in subAgentSections.values) applySectionVisibility(section)
        contentPanel.revalidate()
        contentPanel.repaint()
        if (autoScrollEnabled) scrollToBottom()
    }

    private fun applySectionVisibility(section: SubAgentSection) {
        if (section.nested) return
        section.row.isVisible = subAgentSectionsVisible
        section.promptRow?.isVisible = subAgentSectionsVisible
    }

    private fun applyThinkingDisplay() {
        if (thinkingDisplayEnabled) {
            val turn = currentTurn
            if (turn?.thinkingChip?.isActive == true && turn.thinkingPane != null) {
                turn.chipStrip.showThinkingBubble()
            }
        } else {
            forEachChipStrip { it.hideThinkingBubble() }
        }
        component.revalidate()
        component.repaint()
        if (autoScrollEnabled) scrollToBottom()
    }

    /** Runs [action] on every [ChipStripPanel] currently mounted in the chat. */
    private fun forEachChipStrip(action: (ChipStripPanel) -> Unit) {
        fun walk(c: Container) {
            for (child in c.components) {
                if (child is ChipStripPanel) action(child)
                (child as? Container)?.let { walk(it) }
            }
        }
        walk(contentPanel)
    }

    /** Invoked when the user clicks the ↓ button on a queued message bubble to restore it to the input. */
    var onRestoreQueuedMessage: ((id: String, text: String) -> Unit)? = null

    private val fileNavigator = FileNavigator(project)
    private val toolRegistry = ToolRegistry.getInstance(project)

    /**
     * Accent color for the currently active agent, derived from its profile ID and any
     * per-client custom color override. Bubbles created for agent content sample this color
     * at creation time to produce their background and border.
     */
    private var currentAgentAccent: Color = ChatTheme.AGENT_COLOR

    /**
     * Index into [ChatTheme.SA_COLORS] for the current main agent, or -1 when using the
     * default [ChatTheme.AGENT_COLOR] (not in the SA palette). Used to ensure sub-agent
     * color assignments start from a different slot so they never look identical to the
     * main agent's bubbles.
     */
    private var currentAgentColorIndex: Int = -1

    private fun agentBg(): Color = NativeChatColors.agentBubbleBg(currentAgentAccent)
    private fun agentBorder(): Color = NativeChatColors.agentBubbleBorder(currentAgentAccent)

    /**
     * Last-known identifiers for the active agent — remembered so the current agent
     * accent can be re-resolved when appearance settings change without waiting for the
     * next [setCurrentAgent] call.
     */
    private var currentAgentClientType: String = ""
    private var currentAgentProfileId: String = ""

    /**
     * Resolves the agent bubble accent color for the given identifiers.
     * Precedence: per-client override → project-wide default → SA_COLORS by profile ID →
     * hardcoded [ChatTheme.AGENT_COLOR].
     *
     * Returns the accent together with the SA_COLORS slot index that was used (or -1
     * when the accent came from an override / default / hardcoded fallback). The index
     * is what sub-agent color allocation relies on to skip the parent's slot.
     */
    private fun resolveAgentAccent(clientType: String, profileId: String): Pair<Color, Int> {
        val perClient = if (clientType.isNotEmpty())
            ThemeColor.fromKey(AcpClient.loadAgentBubbleColorKey(clientType))?.color else null
        if (perClient != null) return perClient to -1

        val projectDefault = ThemeColor.fromKey(
            McpServerSettings.getInstance(project).agentBubbleColorKey
        )?.color
        if (projectDefault != null) return projectDefault to -1

        if (profileId.isNotEmpty()) {
            val idx = ChatTheme.agentColorIndex(profileId)
            return ChatTheme.SA_COLORS[idx] to idx
        }
        return ChatTheme.AGENT_COLOR to -1
    }

    /**
     * Resolves the user bubble accent color from project settings, falling back
     * to the default [ChatTheme.USER_COLOR].
     */
    private fun userAccent(): Color {
        val settings = McpServerSettings.getInstance(project)
        val key = settings.userBubbleColorKey
        return ThemeColor.fromKey(key)?.color ?: ChatTheme.USER_COLOR
    }

    private fun userBg(): Color = NativeChatColors.userBubbleBg(userAccent())
    private fun userBorder(): Color = NativeChatColors.userBubbleBorder(userAccent())

    /** Stored tool call data for popup display when chips are clicked. */
    private data class ToolCallData(
        var title: String,
        val kind: String,
        val rawToolName: String,
        var arguments: String? = null,
        var status: String = "running",
        var result: String? = null,
        var description: String? = null,
        var autoDenied: Boolean = false,
        var denialReason: String? = null,
    )

    private val toolCallData = mutableMapOf<String, ToolCallData>()

    /** Weak references to user-bubble RoundedPanels for live color updates. */
    private val userBubbles = java.util.Collections.synchronizedList(
        mutableListOf<java.lang.ref.WeakReference<RoundedPanel>>()
    )

    private fun trackUserBubble(bubble: RoundedPanel) {
        bubble.bubbleStyle = McpServerSettings.getInstance(project).bubbleStyle
        userBubbles.removeIf { it.get() == null }
        userBubbles.add(java.lang.ref.WeakReference(bubble))
    }

    /** Weak references to all agent-side bubble RoundedPanels for live style updates. */
    private val agentBubbles = java.util.Collections.synchronizedList(
        mutableListOf<java.lang.ref.WeakReference<RoundedPanel>>()
    )

    private fun trackAgentBubble(bubble: RoundedPanel) {
        bubble.bubbleStyle = McpServerSettings.getInstance(project).bubbleStyle
        agentBubbles.removeIf { it.get() == null }
        agentBubbles.add(java.lang.ref.WeakReference(bubble))
    }

    /**
     * Re-paints all tracked bubbles with the current settings colors/style, and
     * re-resolves the current agent's accent so **future** agent messages pick up any
     * changed default. Existing agent bubbles keep their painted color (main-agent and
     * sub-agent bubbles share the same tracking list and can't be safely repainted in
     * bulk with a single accent).
     */
    fun refreshBubbleColors() {
        val bg = userBg()
        val border = userBorder()
        val style = McpServerSettings.getInstance(project).bubbleStyle
        val (accent, colorIndex) = resolveAgentAccent(
            currentAgentClientType, currentAgentProfileId
        )
        ApplicationManager.getApplication().invokeLater {
            currentAgentAccent = accent
            currentAgentColorIndex = colorIndex
            userBubbles.removeIf { it.get() == null }
            userBubbles.forEach { it.get()?.updateAppearance(bg, border, style) }
            agentBubbles.removeIf { it.get() == null }
            agentBubbles.forEach { it.get()?.updateStyle(style) }
        }
    }

    /** Buttons of the last-shown quick-reply strip; disabled on reply or new turn. */
    private var currentQuickReplyButtons: List<JButton> = emptyList()

    private val contentPanel = JBPanel<JBPanel<*>>(null).apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = contentBorder(railShown = false)
        background = UIUtil.getPanelBackground()
    }

    /**
     * Wraps [contentPanel] in a host that pins it to the bottom of the viewport when the
     * chat is shorter than the visible area. Without this, [BoxLayout] inside [contentPanel]
     * has nothing to absorb the extra vertical space, so the row containers' unbounded
     * `getMaximumSize().height` lets the bubbles stretch to fill the viewport — making
     * them unnaturally tall on an empty/short chat.
     *
     * Implements [Scrollable] so the viewport matches the host to its own height whenever
     * there is room, which lets [BorderLayout.SOUTH] do the bottom-pinning. When content
     * exceeds the viewport, [getScrollableTracksViewportHeight] returns false and normal
     * scrolling kicks in.
     */
    private val bottomAlignedHost = object : JBPanel<JBPanel<*>>(BorderLayout()), Scrollable {
        init {
            background = UIUtil.getPanelBackground()
            add(contentPanel, BorderLayout.SOUTH)
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        override fun getScrollableUnitIncrement(
            visibleRect: Rectangle, orientation: Int, direction: Int
        ): Int = 16

        override fun getScrollableBlockIncrement(
            visibleRect: Rectangle, orientation: Int, direction: Int
        ): Int =
            if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

        override fun getScrollableTracksViewportWidth(): Boolean = true

        override fun getScrollableTracksViewportHeight(): Boolean {
            val vp = parent as? JViewport ?: return false
            return vp.height > preferredSize.height
        }
    }

    private val scrollPane = JBScrollPane(bottomAlignedHost).apply {
        border = JBUI.Borders.empty()
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        background = UIUtil.getPanelBackground()
        viewport.background = UIUtil.getPanelBackground()
        // Tick the process-wide burst clock whenever the viewport is resized (i.e. the chat
        // panel is being dragged/resized). NativeMarkdownPane instances observe this clock to
        // skip expensive HTML re-layouts on every pixel of drag. Placing the tick here — driven
        // by the real viewport ComponentResized event — avoids the cascading settle-timer
        // renewal bug that occurred when the tick lived inside getPreferredSize(): each
        // settle-phase layout pass would retick the clock, keeping the burst perpetually active
        // and leaving bubble backgrounds stale after a resize.
        viewport.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = ResizeBurstClock.tick()
        })
    }

    /**
     * One dot per prompt, between the chat and its scrollbar; also the registry of prompt rows that
     * [scrollToEntry] uses.
     */
    private val promptRail = PromptRail(
        scrollPane.viewport,
        { userAccent() },
        { entryId -> scrollToEntry(entryId) },
        PropertiesComponent.getInstance(project).getBoolean(PREF_SHOW_PROMPT_RAIL, true)
    ).also { rail ->
        rail.installIn(scrollPane)
        fitContentToRail(rail.isVisible)
        rail.addComponentListener(object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent) = fitContentToRail(true)
            override fun componentHidden(e: ComponentEvent) = fitContentToRail(false)
        })
    }

    /** The rail's own width is the chat's right margin while it is shown, so its dots sit midway to the scrollbar. */
    private fun fitContentToRail(railShown: Boolean) {
        contentPanel.border = contentBorder(railShown)
        contentPanel.revalidate()
    }

    override val component: JComponent = scrollPane

    /** Whether the prompt rail is shown; persisted in the project preference [PREF_SHOW_PROMPT_RAIL]. */
    val promptRailEnabled: Boolean
        get() = promptRail.isRailEnabled

    fun setPromptRailEnabled(enabled: Boolean) {
        PropertiesComponent.getInstance(project).setValue(PREF_SHOW_PROMPT_RAIL, enabled, true)
        promptRail.setRailEnabled(enabled)
    }

    private var currentTurn: TurnContext? = null
    private val allChips = mutableMapOf<String, ToolChipComponent>()
    private val allMarkdownPanes = mutableListOf<NativeMarkdownPane>()
    private val spinTimer = Timer(50) {
        allChips.values.filter { it.isSpinning() }.forEach { it.advanceSpin() }
    }.apply { isRepeats = true }

    private var autoScrollEnabled = true

    /**
     * Fires every 300 ms while auto-scroll is active to recover from any scroll drift caused by
     * layout timing (height-estimate updates, collapse animations, etc.). Started/stopped together
     * with [autoScrollEnabled] so it never runs when the user has scrolled up intentionally.
     */
    private val autoScrollSafetyTimer = Timer(300) { scrollToBottom() }.apply { isRepeats = true }

    /** Guards the AdjustmentListener against reacting to programmatic scroll operations. */
    private var suppressScrollListener = false

    /**
     * Tracks the last observed scrollbar value so the AdjustmentListener can tell the difference
     * between the user scrolling up (value decreases) and the scrollbar max growing because new
     * content was appended (value stays the same). Only a value decrease should disable auto-scroll.
     */
    private var lastScrollValue = 0

    /**
     * Disables auto-scroll when the user scrolls UP while auto-scroll is active.
     * Down-scroll events (rotation >= 0) are treated as no-ops so that trailing
     * wheel events from the same gesture that reached the bottom cannot flip
     * auto-scroll back off after the AdjustmentListener just re-enabled it.
     * Self-removes only on an up-scroll (when auto-scroll is actually being disabled).
     * Re-registered via [setAutoScroll] or [SwingUtilities.invokeLater] in the
     * AdjustmentListener when auto-scroll transitions back on.
     */
    private val mouseWheelDisabler: MouseWheelListener = MouseWheelListener { e ->
        if (e.wheelRotation < 0) {
            // Scroll up — disable auto-scroll and stop listening.
            if (autoScrollEnabled) {
                autoScrollEnabled = false
                autoScrollSafetyTimer.stop()
                onAutoScrollDisabled?.invoke()
            }
            scrollPane.removeMouseWheelListener(mouseWheelDisabler)
        }
        // Scroll down (rotation >= 0): no-op — auto-scroll remains active.
    }

    private val schemeDisposable = Disposer.newDisposable("NativeChatPanel")

    /**
     * Updates chip icons from outline→filled when MCP correlation arrives after chip creation.
     * The chip is always created with isMcpHandled=false (MCP hasn't run yet at ACP report time).
     */
    private val trackerListener = object : ToolCallTracker.Listener {
        override fun onCorrelated(record: ToolCallRecord) {
            allChips[record.recordId]?.setMcpHandled()
        }

        override fun onAgentStopped(record: ToolCallRecord, reason: String) {
            updateToolCall(record.recordId, StoppedToolCall.status(record), StoppedToolCall.update(record, reason))
        }
    }

    private val pauseListener = McpPauseService.PauseListener { state ->
        SwingUtilities.invokeLater {
            when (state) {
                McpPauseService.PauseState.PAUSED,
                McpPauseService.PauseState.PENDING -> pauseWorkingIndicator(state)

                McpPauseService.PauseState.RUNNING -> resumeWorkingIndicator()
            }
        }
    }

    fun setAutoScroll(enabled: Boolean) {
        autoScrollEnabled = enabled
        if (enabled) {
            scrollToBottom()
            autoScrollSafetyTimer.start()
            scrollPane.removeMouseWheelListener(mouseWheelDisabler)
            scrollPane.addMouseWheelListener(mouseWheelDisabler)
        } else {
            autoScrollSafetyTimer.stop()
            scrollPane.removeMouseWheelListener(mouseWheelDisabler)
        }
    }

    /** Scrolls so the prompt's row is near the top of the chat; auto-scroll stays on only if that is the bottom. */
    fun scrollToEntry(entryId: String) {
        val row = promptRail.rowFor(entryId)
        if (row == null || !SwingUtilities.isDescendingFrom(row, bottomAlignedHost)) {
            LOG.warn("Cannot scroll to prompt $entryId: its row is ${if (row == null) "unknown" else "not in the chat"}")
            return
        }
        val viewport = scrollPane.viewport
        val rowY = SwingUtilities.convertPoint(row, 0, 0, bottomAlignedHost).y
        val top = PromptRailLayout.scrollTarget(
            rowY, bottomAlignedHost.height, viewport.extentSize.height, JBUI.scale(ROW_SPACING)
        )
        val atBottom = top >= bottomAlignedHost.height - viewport.extentSize.height
        if (autoScrollEnabled && !atBottom) {
            setAutoScroll(false)
            onAutoScrollDisabled?.invoke()
        }
        viewport.viewPosition = Point(0, top)
    }

    private var placeholderLabel: JBLabel? = null
    private var workingIndicatorWrapper: JPanel? = null
    private var workingIndicator: JComponent? = null
    private var workingLabel: JBLabel? = null
    private var workingStartMs = 0L
    private val workingTimer = Timer(1000) { updateWorkingLabel() }.apply { isRepeats = true }

    /** Ids of the unanswered permission cards shown while the current working indicator exists. */
    private val cardsHidingWorkingIndicator = HashSet<String>()

    /** True when the indicator is counting elapsed/total time waiting for a prompt_user response. */
    private var isWaitingMode = false
    private var waitStartMs = 0L
    private var waitDeadlineMs = 0L
    private var waitExtendButton: JButton? = null
    private var waitTimeoutAction: (() -> Unit)? = null

    /** The countdown created the indicator because no turn showed one (a late sleep or prompt_user); it goes with it. */
    private var indicatorOnlyForCountdown = false

    /** Verb shown in the countdown label: "Waiting" for prompt_user, "Sleeping" for sleep. */
    private var waitLabelPrefix = "Waiting"

    /** Holds the sleep tool's "+10s" / "+30s" / "Skip" buttons; empty unless a sleep is running. */
    private var waitActionsPanel: JPanel? = null

    /** Tracks the sleep the indicator is currently showing, so a stale [endSleepRequest] is ignored. */
    private val sleepTracker = SleepRequestTracker()

    /**
     * Set to true when a tool call or sub-agent reaches a terminal state.
     * The next [appendThinkingText] or [appendText] call checks this flag via
     * [maybeStartNewSegment] to finalize the current turn and start a fresh one,
     * matching the JCEF panel's segment splitting behaviour.
     */
    private var toolJustCompleted = false

    /** HH:mm of the last timestamp label shown. Used to suppress duplicate timestamps within the same minute. */
    private var lastShownTimestampMinute = ""

    /**
     * When set, overrides `MessageFormatter.timestamp()` for timestamp label creation and deduplication.
     * Used during history replay so entries show their historical timestamps instead of "now".
     */
    private var overrideTimestamp: String? = null

    /** True while [replayEntries] is running; suppresses [showWorkingIndicator] during replay. */
    private var isReplaying = false

    init {
        instances[project] = this
        scrollPane.verticalScrollBar.addAdjustmentListener { e ->
            if (!e.valueIsAdjusting && !suppressScrollListener) {
                val bar = scrollPane.verticalScrollBar
                val currentValue = bar.value
                val atBottom = currentValue + bar.visibleAmount >= bar.maximum - 4
                if (atBottom && !autoScrollEnabled && currentValue >= lastScrollValue) {
                    // Re-enable when the user scrolled back to the bottom (or layout brought
                    // them there). Uses >= so that a layout-induced max shrinkage that clamps
                    // currentValue to exactly lastScrollValue still re-enables auto-scroll.
                    autoScrollEnabled = true
                    autoScrollSafetyTimer.start()
                    onAutoScrollEnabled?.invoke()
                    // Re-register wheel disabler via invokeLater so it does not fire for the
                    // wheel event that just triggered this re-enable. In Swing, the AdjustmentEvent
                    // is dispatched synchronously inside JScrollPane.processMouseWheelEvent before
                    // the registered MouseWheelListeners are called. Deferring registration ensures
                    // the current event's listener chain completes before the disabler is active.
                    SwingUtilities.invokeLater {
                        scrollPane.removeMouseWheelListener(mouseWheelDisabler)
                        scrollPane.addMouseWheelListener(mouseWheelDisabler)
                    }
                } else if (!atBottom && autoScrollEnabled && lastScrollValue - currentValue > SCROLL_DISABLE_THRESHOLD_PX) {
                    // Disable only on a meaningful upward scroll. Tiny value drops below the
                    // threshold are sub-pixel rounding artefacts from layout passes and must
                    // not suppress auto-scroll.
                    autoScrollEnabled = false
                    autoScrollSafetyTimer.stop()
                    onAutoScrollDisabled?.invoke()
                }
                lastScrollValue = currentValue
            }
        }
        // Wheel disabler starts registered because auto-scroll is on by default.
        scrollPane.addMouseWheelListener(mouseWheelDisabler)
        contentPanel.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                if (autoScrollEnabled) scrollToBottom()
            }
        })
        PlatformApiCompat.subscribeEditorColorSchemeChanges(schemeDisposable) {
            SwingUtilities.invokeLater { updateAllChatFonts() }
        }
        PlatformApiCompat.subscribeLafChanges(schemeDisposable) {
            SwingUtilities.invokeLater {
                val bg = UIUtil.getPanelBackground()
                contentPanel.background = bg
                bottomAlignedHost.background = bg
                scrollPane.background = bg
                scrollPane.viewport.background = bg
                contentPanel.repaint()
            }
        }
        ToolCallTracker.getInstance(project).addListener(trackerListener)
        McpPauseService.getInstance(project).addListener(pauseListener)
    }

    private class TurnContext(
        val chipStrip: ChipStripPanel,
        var thinkingChip: ThinkingChipComponent? = null,
        var thinkingPane: NativeMarkdownPane? = null,
        var markdownPane: NativeMarkdownPane? = null,
    )

    private class SubAgentSection(
        val colorIndex: Int,
        /** Display name of the sub-agent type; OpenCode reveals the real type only in a later update. */
        var label: String,
        /** What the sub-agent was asked to do, as shown in its chip title after the label. */
        var description: String,
        /** Where the sub-agent's next tool calls and reasoning go; null after a text bubble until one is added. */
        var chipStrip: ChipStripPanel?,
        val contentBox: JPanel,
        /** The row in [contentPanel] holding this section; the late prompt bubble is inserted before it. */
        val row: JPanel,
        var promptRow: JPanel? = null,
        var resultRow: JPanel? = null,
        var transcriptPanel: JPanel? = null,
        /** The bubble [appendSubAgentText] streams into unless [textBreaks] starts a new one; null before any text. */
        var textPane: NativeMarkdownPane? = null,
        /** The hidden bubble [appendSubAgentThought] streams into, opened by the thought chip in [chipStrip]. */
        var thinkingPane: NativeMarkdownPane? = null,
        val textBreaks: SubAgentTextBreaks = SubAgentTextBreaks(),
        /** Whether the sub-agent streamed text, reasoning or tool calls into the section. */
        var streamed: Boolean = false,
        /** Whether this is a nested session's entry; it is drawn with its own accent, frame and header. */
        val nested: Boolean = false,
        /** The status in a nested session's header, kept current by [updateSubAgentResult]. */
        var statusLabel: JBLabel? = null,
        /** The context gauge in a nested session's header, kept current by [updateSubAgentContext]. */
        var gaugeLabel: JBLabel? = null,
        /** The latest context figures of a nested session, the same state the chat input's gauge uses. */
        val contextGauge: ContextGaugeState = ContextGaugeState(),
    ) {
        /** Accent of the section's bubbles: the nested one, or the sub-agent's slot in [ChatTheme.SA_COLORS]. */
        val accent: Color
            get() = if (nested) ChatTheme.NESTED_COLOR else ChatTheme.SA_COLORS[colorIndex]
    }

    private val subAgentSections = mutableMapOf<String, SubAgentSection>()
    private var nextSubAgentColor = 0

    private fun ensureTurn(): TurnContext {
        currentTurn?.let { return it }

        val currentMinute = MessageFormatter.formatTimestamp(overrideTimestamp ?: MessageFormatter.timestamp())
        val showTimestamp = currentMinute != lastShownTimestampMinute
        if (showTimestamp) {
            lastShownTimestampMinute = currentMinute
            addRow(createTimestampLabel())
        }

        val chipStrip = ChipStripPanel().apply {
            isVisible = false
        }
        addRow(chipStrip)

        val turn = TurnContext(chipStrip)
        currentTurn = turn
        return turn
    }

    private fun finalizeTurn() {
        collapseThinking()
        currentTurn?.markdownPane?.notifyStreamDone()
        // thinkingPane is handled by collapseThinking(); no second call needed.
        currentTurn = null
    }

    /**
     * Mirrors the JCEF panel's segment splitting: when a tool just completed and
     * new content (thinking or text) arrives, finalize the current turn so the new
     * content appears in a fresh visual section below the completed tool chips.
     */
    private fun maybeStartNewSegment() {
        if (!toolJustCompleted) return
        toolJustCompleted = false
        finalizeTurn()
    }

    private fun addRow(comp: JComponent): JPanel {
        placeholderLabel?.let { contentPanel.remove(it); placeholderLabel = null }
        val container = rowContainer(comp)
        // Insert above the rows already shown while older history is prepended; otherwise before the working
        // indicator, or before queued messages when no indicator is present (the gap between turns while
        // queued messages are still waiting).
        val insertBefore = prependAnchor
            ?: workingIndicatorWrapper
            ?: queuedMessages.values.minByOrNull { contentPanel.getComponentZOrder(it) }
        if (insertBefore != null) {
            val idx = contentPanel.getComponentZOrder(insertBefore)
            if (idx >= 0) contentPanel.add(container, idx) else contentPanel.add(container)
        } else {
            contentPanel.add(container)
        }
        contentPanel.revalidate()
        if (autoScrollEnabled) scrollToBottom()
        return container
    }

    private fun rowContainer(comp: JComponent): JPanel {
        val inset = JBUI.scale(ROW_SPACING)
        return object : JPanel(BorderLayout()) {
            override fun isVisible() = super.isVisible() && comp.isVisible
            override fun getMaximumSize(): Dimension {
                val compMax = comp.maximumSize
                // Preserve unbounded child heights; Short.MAX_VALUE clips long markdown bubbles.
                val maxHeight = when {
                    compMax.height <= 0 -> Int.MAX_VALUE
                    compMax.height >= Int.MAX_VALUE - inset -> Int.MAX_VALUE
                    else -> compMax.height + inset
                }
                return Dimension(Short.MAX_VALUE.toInt(), maxHeight)
            }
        }.apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(inset)
            alignmentX = Component.LEFT_ALIGNMENT
            add(comp, BorderLayout.CENTER)
        }
    }

    /** Creates a small left-aligned timestamp label (HH:mm) with a full-date tooltip. */
    private fun createTimestampLabel(): JBLabel {
        val iso = overrideTimestamp ?: MessageFormatter.timestamp()
        val ts = MessageFormatter.formatTimestamp(iso)
        val tooltip = MessageFormatter.formatTimestamp(iso, MessageFormatter.TimestampStyle.TOOLTIP)
        return JBLabel(ts).apply {
            foreground = UIUtil.getContextHelpForeground()
            applyChatFont(-1)
            horizontalAlignment = SwingConstants.LEFT
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(0, 2, 1, 2)
            toolTipText = tooltip
        }
    }

    private fun scrollToBottom() {
        SwingUtilities.invokeLater {
            // Auto-scroll can be turned off after this was queued, e.g. by a prompt-rail jump.
            if (!autoScrollEnabled) return@invokeLater
            // While the user drags the thumb the scroll listener sees only "adjusting" changes; the release decides.
            if (scrollPane.verticalScrollBar.valueIsAdjusting) return@invokeLater
            // Do NOT call scrollPane.validate() here. A synchronous validate() walks every
            // NativeMarkdownPane in the chat history and triggers a full Swing HTML layout
            // (BasicTextUI$RootView.setSize + BoxView.updateLayoutArray) which is O(n²) in
            // the document size — causing 30+ second EDT freezes for long responses.
            //
            // The layout pass we need has already been queued by contentPanel.revalidate()
            // (called in addRow() before scrollToBottom()) and runs on the EDT before our
            // invokeLater fires. The componentResized listener on contentPanel also fires
            // after every layout, providing a second correct-position scroll for deferred
            // renders. bar.maximum is therefore always up-to-date when we read it here.
            suppressScrollListener = true
            try {
                scrollPane.verticalScrollBar.value = Int.MAX_VALUE
                // Capture the clamped position immediately so the AdjustmentListener has an
                // accurate baseline for the next user-initiated scroll event (re-enable uses >).
                lastScrollValue = scrollPane.verticalScrollBar.value
            } finally {
                suppressScrollListener = false
            }
        }
    }

    fun scrollToTop() {
        SwingUtilities.invokeLater {
            scrollPane.verticalScrollBar.value = 0
        }
    }

    private fun showWorkingIndicator() {
        if (isReplaying) return
        hideWorkingIndicator()
        isWaitingMode = false
        workingStartMs = System.currentTimeMillis()
        val label = JBLabel("Working…").apply {
            foreground = UIUtil.getContextHelpForeground()
            applyChatFont()
        }
        val extendBtn = JButton("I need more time").apply {
            applyChatFont(-1)
            isVisible = false
        }
        val actionsPanel = JPanel(WrapLayout(FlowLayout.LEFT, 4, 0)).apply {
            isOpaque = false
            isVisible = false
        }
        val labelRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            isOpaque = false
            add(label)
            add(extendBtn)
        }
        // Buttons get their own full-width row so WrapLayout can wrap them on narrow panels;
        // a FlowLayout reports a single row as its height and clips the wrapped buttons.
        val innerPanel = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(labelRow, BorderLayout.NORTH)
            add(actionsPanel, BorderLayout.CENTER)
        }
        val (row, bubble) = createBubble(agentBg(), explicitBorder = agentBorder())
        bubble.add(innerPanel, BorderLayout.CENTER)
        workingIndicator = row
        workingLabel = label
        waitExtendButton = extendBtn
        waitActionsPanel = actionsPanel
        val wrapper = rowContainer(row)
        workingIndicatorWrapper = wrapper
        // Insert before any queued messages so they remain at the very bottom.
        val firstQueuedIdx = queuedMessages.values
            .mapNotNull { contentPanel.getComponentZOrder(it).takeIf { i -> i >= 0 } }
            .minOrNull()
        if (firstQueuedIdx != null) contentPanel.add(wrapper, firstQueuedIdx)
        else contentPanel.add(wrapper)
        contentPanel.revalidate()
        if (autoScrollEnabled) scrollToBottom()
        workingTimer.start()
    }

    private fun hideWorkingIndicator() {
        workingTimer.stop()
        workingLabel = null
        waitExtendButton = null
        waitActionsPanel = null
        sleepTracker.clear()
        waitLabelPrefix = "Waiting"
        waitTimeoutAction = null
        isWaitingMode = false
        indicatorOnlyForCountdown = false
        cardsHidingWorkingIndicator.clear()
        workingIndicatorWrapper?.let {
            contentPanel.remove(it)
            contentPanel.revalidate()
            contentPanel.repaint()
        }
        workingIndicatorWrapper = null
        workingIndicator = null
    }

    private fun updateWorkingLabel() {
        val label = workingLabel ?: return
        if (isWaitingMode) {
            val now = System.currentTimeMillis()
            label.text = WaitCountdown.label(waitLabelPrefix, waitStartMs, waitDeadlineMs, now)
            if (now >= waitDeadlineMs) {
                val action = waitTimeoutAction
                waitTimeoutAction = null
                action?.invoke()
            }
        } else {
            val elapsed = (System.currentTimeMillis() - workingStartMs) / 1000
            label.text = "Working\u2026 ${elapsed}s"
        }
        // No scrollToBottom() here — the streaming path handles scrolling during active
        // streaming, and when idle the working indicator height is fixed so no scroll is needed.
    }

    private fun pauseWorkingIndicator(state: McpPauseService.PauseState) {
        if (isWaitingMode) return
        val label = workingLabel ?: return
        workingTimer.stop()
        label.text = if (state == McpPauseService.PauseState.PAUSED) "Paused" else "Pausing\u2026"
    }

    private fun resumeWorkingIndicator() {
        if (isWaitingMode) return
        val label = workingLabel ?: return
        workingStartMs = System.currentTimeMillis()
        label.text = "Working\u2026"
        workingTimer.start()
    }

    /**
     * Switches the working indicator to "waiting for user" countdown mode.
     * Creates the indicator if not yet shown.
     *
     * @param deadlineEpochMs absolute epoch-ms when the ask-user request expires
     * @param onExtend called when the user clicks "I need more time"; returns the new deadline epoch-ms
     * @param onTimeout called once when [deadlineEpochMs] is reached without a response
     */
    private fun showWaitingMode(deadlineEpochMs: Long, onExtend: () -> Long, onTimeout: () -> Unit) {
        beginWaiting("Waiting", deadlineEpochMs, onTimeout)
        waitExtendButton?.apply {
            actionListeners.forEach { removeActionListener(it) }
            addActionListener {
                val newDeadline = onExtend()
                waitDeadlineMs = newDeadline
            }
            isVisible = true
        }
        updateWorkingLabel()
        if (autoScrollEnabled) scrollToBottom()
    }

    /**
     * Puts the working indicator into countdown mode without choosing which buttons it offers —
     * callers add their own ([showWaitingMode] for prompt_user, [showSleepRequest] for sleep).
     * Creates the indicator if it is not yet shown.
     */
    private fun beginWaiting(labelPrefix: String, deadlineEpochMs: Long, onTimeout: (() -> Unit)?) {
        if (workingLabel == null) {
            showWorkingIndicator()
            indicatorOnlyForCountdown = true
        }
        isWaitingMode = true
        waitLabelPrefix = labelPrefix
        waitStartMs = System.currentTimeMillis()
        waitDeadlineMs = deadlineEpochMs
        waitTimeoutAction = onTimeout
        updateWorkingIndicatorVisibility()
    }

    override fun showSleepRequest(reqId: String, deadlineEpochMs: Long, controls: SleepControls) {
        // A sleep never waits on the human, so there is no timeout action: the tool wakes itself at
        // the deadline and calls endSleepRequest. The countdown label just keeps counting until then.
        beginWaiting("Sleeping", deadlineEpochMs, null)
        sleepTracker.begin(reqId)
        waitExtendButton?.isVisible = false

        val panel = waitActionsPanel ?: return
        panel.removeAll()
        val extendButtons = SLEEP_EXTENSION_SECONDS.map { seconds ->
            JButton("+${seconds}s").apply {
                applyChatFont(-1)
                toolTipText = "Sleep $seconds seconds longer"
            }
        }
        val skipButton = JButton("Skip").apply {
            applyChatFont(-1)
            toolTipText = "End the sleep now"
        }
        val refreshExtendButtons = {
            val canExtend = WaitCountdown.canExtend(waitDeadlineMs, controls.maxDeadlineEpochMs)
            extendButtons.forEach { it.isEnabled = canExtend }
        }
        SLEEP_EXTENSION_SECONDS.zip(extendButtons).forEach { (seconds, button) ->
            button.addActionListener {
                waitDeadlineMs = controls.extend(seconds)
                refreshExtendButtons()
                updateWorkingLabel()
            }
            panel.add(button)
        }
        skipButton.addActionListener {
            extendButtons.forEach { it.isEnabled = false }
            skipButton.isEnabled = false
            controls.skip()
        }
        panel.add(skipButton)
        refreshExtendButtons()
        panel.isVisible = true
        panel.revalidate()
        updateWorkingLabel()
        if (autoScrollEnabled) scrollToBottom()
    }

    override fun endSleepRequest(reqId: String) {
        if (!sleepTracker.end(reqId)) return
        stopWaitingMode()
    }

    /** A "waiting for review" message kept in the chat; [operation] is needed to rewrite its text. */
    private class ReviewPendingCard(
        val operation: String,
        val fileCount: Int,
        val pane: NativeMarkdownPane,
        val buttons: List<JButton>,
    )

    private val reviewPendingCards = HashMap<String, ReviewPendingCard>()

    override fun showReviewPending(
        reqId: String, operation: String, fileCount: Int, controls: ReviewPendingControls
    ) {
        if (reviewPendingCards.containsKey(reqId)) return
        val pane = createMarkdownPane(reviewPendingText(operation, fileCount))
        val (bubbleRow, _) = createMessageRow(pane, agentBg(), explicitBorder = agentBorder())
        addRow(bubbleRow)

        val approveButton = JButton("Approve changes").apply {
            applyChatFont()
            toolTipText = "Approve the pending edits so the tool call can continue"
        }
        val openButton = JButton("Open review").apply {
            applyChatFont()
            toolTipText = "Show the diffs in the review panel"
        }
        approveButton.addActionListener {
            approveButton.isEnabled = false
            controls.approve()
        }
        openButton.addActionListener { controls.openReview() }

        val buttonsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyLeft(8)
            add(approveButton)
            add(openButton)
        }
        addRow(buttonsPanel)
        reviewPendingCards[reqId] = ReviewPendingCard(operation, fileCount, pane, listOf(approveButton, openButton))
    }

    override fun endReviewPending(reqId: String, released: Boolean) {
        val card = reviewPendingCards.remove(reqId) ?: return
        card.buttons.forEach { it.isEnabled = false }
        card.pane.setCompleteMarkdown(reviewResolvedText(card.operation, released))
        contentPanel.revalidate()
        contentPanel.repaint()
    }

    private fun reviewPendingText(operation: String, fileCount: Int): String {
        val noun = if (fileCount == 1) "file" else "files"
        return "**Waiting for your review**\n\n`$operation` is paused until the agent's edits to " +
            "$fileCount $noun are approved."
    }

    /**
     * [released] means the gate let the call go: every edit it waited on was approved or reverted. It does not
     * say which, so the text must not claim the edits were approved.
     */
    private fun reviewResolvedText(operation: String, released: Boolean): String =
        if (released) "**Review finished**\n\n`$operation` is no longer waiting: the edits it was waiting on were reviewed."
        else "**Review no longer pending**\n\n`$operation` stopped waiting without the review finishing."

    /** Reverts the working indicator to normal "Working… Xs" mode after an ask-user or sleep completes. */
    private fun stopWaitingMode() {
        if (indicatorOnlyForCountdown) {
            hideWorkingIndicator()
            return
        }
        isWaitingMode = false
        sleepTracker.clear()
        waitLabelPrefix = "Waiting"
        waitActionsPanel?.apply {
            removeAll()
            isVisible = false
        }
        workingStartMs = System.currentTimeMillis()
        waitTimeoutAction = null
        waitExtendButton?.isVisible = false
        workingLabel?.text = "Working\u2026"
        if (!workingTimer.isRunning && workingLabel != null) workingTimer.start()
        updateWorkingIndicatorVisibility()
    }

    /** Creates a markdown pane pre-filled with [text] and registers it for disposal. */
    private fun createMarkdownPane(text: String): NativeMarkdownPane =
        NativeMarkdownPane(fileNavigator).also { pane ->
            pane.setCompleteMarkdown(text)
            allMarkdownPanes += pane
        }

    /** Creates a streaming bubble: an aligned row ready to add to a container, plus its pane and [BubbleRow]. */
    private fun createMarkdownBubble(
        bg: Color,
        explicitBorder: Color? = null
    ): Triple<JPanel, NativeMarkdownPane, BubbleRow> {
        val bubbleRow = createBubble(bg, explicitBorder = explicitBorder)
        val pane = NativeMarkdownPane(fileNavigator).also {
            it.onHeightGrew = { if (autoScrollEnabled) scrollToBottom() }
            allMarkdownPanes += it
        }
        bubbleRow.bubble.add(pane, BorderLayout.CENTER)
        return Triple(bubbleRow.row, pane, bubbleRow)
    }

    /** Creates a message row: an aligned bubble (no timestamp — timestamps live above the chip row). */
    private fun createMessageRow(
        content: JComponent,
        bg: Color,
        rightAligned: Boolean = false,
        explicitBorder: Color? = null,
        noBorder: Boolean = false,
        onBubbleRow: ((BubbleRow) -> Unit)? = null,
    ): Pair<JPanel, RoundedPanel> {
        val bubbleRow = createBubble(bg, rightAligned, explicitBorder, noBorder)
        onBubbleRow?.invoke(bubbleRow)
        bubbleRow.bubble.add(content, BorderLayout.CENTER)
        return bubbleRow.row to bubbleRow.bubble
    }

    override fun addPromptEntry(
        text: String,
        contextFiles: List<Triple<String, String, Int>>?,
        bubbleHtml: String?
    ): String {
        // Sending a prompt is an explicit "show me the response" signal.
        // Re-enable auto-scroll so the working indicator and streaming reply are visible,
        // regardless of where the user was scrolled before sending.
        // Guarded against replay, where addPromptEntry is called to restore history.
        if (!isReplaying) {
            setAutoScroll(true)
            onAutoScrollEnabled?.invoke()
        }
        return addPromptRow(text)
    }

    override fun removePromptEntry(entryId: String) { /* Native panel doesn't track entry IDs for removal */
    }

    override fun startStreaming() {
        finalizeTurn()
    }

    override fun appendText(text: String) {
        collapseThinking()
        maybeStartNewSegment()
        workingStartMs = System.currentTimeMillis()
        val turn = ensureTurn()
        if (turn.markdownPane == null) {
            val (row, pane, bubbleRow) = createMarkdownBubble(agentBg(), agentBorder())
            turn.markdownPane = pane
            trackAgentBubble(bubbleRow.bubble)
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
            addRow(row)
        }
        turn.markdownPane!!.appendMarkdown(text)
        if (autoScrollEnabled) scrollToBottom()
    }

    override fun appendThinkingText(text: String) {
        maybeStartNewSegment()
        workingStartMs = System.currentTimeMillis()
        val turn = ensureTurn()
        if (turn.thinkingChip == null) {
            val (contentWrapper, pane, bubbleRow) = createMarkdownBubble(NativeChatColors.THINK_BG)

            turn.thinkingPane = pane
            trackAgentBubble(bubbleRow.bubble)
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }

            // Top gap between chip row and the thinking bubble; collapses with the panel
            // when hidden because BoxLayout skips invisible components entirely.
            contentWrapper.border = JBUI.Borders.emptyTop(4)
            turn.chipStrip.setThinkingBubble(contentWrapper)
            // The chip always mounts (the user keeps seeing that the agent is thinking);
            // the display toggle only controls whether the bubble auto-expands while
            // streaming. The pane still receives the text so it is complete when peeked.
            if (thinkingDisplayEnabled) turn.chipStrip.showThinkingBubble()

            val chip = ThinkingChipComponent(active = true) {
                turn.chipStrip.toggleThinkingBubble()
                turn.chipStrip.revalidate()
                turn.chipStrip.repaint()
            }
            turn.thinkingChip = chip
            turn.chipStrip.addThinkingChip(chip)
        }
        turn.thinkingPane!!.appendMarkdown(text)
        if (autoScrollEnabled) scrollToBottom()
    }

    override fun collapseThinking() {
        val turn = currentTurn ?: return
        val chip = turn.thinkingChip ?: return
        turn.thinkingPane?.notifyStreamDone()
        chip.setActive(false)
        chip.collapseWhenReady {
            turn.chipStrip.hideThinkingBubble()
            turn.chipStrip.revalidate()
            // The collapse shrinks the panel, which can scroll us away from the bottom.
            // Re-anchor immediately so auto-scroll is not lost.
            if (autoScrollEnabled) scrollToBottom()
        }
    }

    override fun closeCurrentTextEntry() {
        // No-op: the entry store's current-text pointer lives in BroadcastChatPanel, not here.
    }

    override fun addToolCallEntry(
        id: String, title: String, arguments: String?, kind: String?, isMcpHandled: Boolean
    ) {
        // If text was streaming, finalize it before adding the tool chip —
        // so the chip appears below the text, not interleaved with it.
        if (currentTurn?.markdownPane != null) {
            finalizeTurn()
        }
        if (!isWaitingMode) workingStartMs = System.currentTimeMillis()
        val turn = ensureTurn()
        // declared ToolDefinition.Kind over the ACP-supplied kind string. This keeps the
        // chip color in the chat strip and the tool card color in Settings perfectly in
        // sync — both ultimately route through cssKindName() → NativeChatColors.kindColor().
        // Otherwise the agent's runtime classification (e.g. Copilot CLI mapping TERMINAL
        // → EXECUTE for read_terminal_output) would diverge from the tool's declared Kind.
        val localDef = findTool(title)
        val effectiveKind = localDef?.cssKindName() ?: kind
        val resolvedKind = effectiveKind ?: "other"
        val toolDisplayName = localDef?.displayName() ?: resolveToolDisplayName(title)
        val displayTitle = ToolCallArgParser.extractChipTitle(arguments)
            ?: ToolCallArgParser.defaultChipTitle(title, arguments)
            ?: toolDisplayName
        toolCallData[id] = ToolCallData(displayTitle, resolvedKind, title, arguments)
        val chip = ToolChipComponent(
            displayTitle,
            effectiveKind,
            "running",
            isMcpHandled,
            McpServerSettings.getInstance(project)
        ) { showToolPopup(id) }
        allChips[id] = chip
        turn.chipStrip.addToolChip(chip)
        if (!spinTimer.isRunning) spinTimer.start()
        if (autoScrollEnabled) scrollToBottom()
    }

    /**
     * Resolves a tool title to a human-readable display name.
     * If the title looks like a raw tool ID (e.g. "agentbridge-read_file"),
     * we look it up in the [ToolRegistry] for a friendlier name.
     */
    private fun resolveToolDisplayName(title: String): String {
        if (title.contains(' ') || title.contains('(')) return title
        val def = findTool(title)
        return def?.displayName() ?: title
    }

    /**
     * The tool an agent's [title] names, however the agent writes it: see [ToolTitleResolver]. An exact id is
     * looked up directly, which is what almost every call is.
     */
    private fun findTool(title: String): ToolDefinition? {
        toolRegistry.findById(title)?.let { return it }
        val byId = toolRegistry.allTools.associateBy { it.id() }
        val id = ToolTitleResolver.resolve(title, byId.keys) { toolRegistry.findByDisplayName(it)?.id() }
        return id?.let { byId[it] }
    }

    override fun updateToolCall(id: String, status: String, update: ChatPanelApi.ToolCallUpdate) {
        val chip = allChips[id] ?: return
        chip.updateStatus(status)
        toolCallData[id]?.let { data ->
            data.status = status
            update.details?.let { data.result = it }
            update.description?.let { data.description = it }
            update.kind?.let { data.status = status }
            // OpenCode streams session/tool_call with an empty rawInput and only reveals
            // the input in a later session/tool_call_update. The entry store already
            // captures update.arguments (issue #1008); the live panel must too, or the
            // tool popup keeps showing "Inputs 0 chars" for the rest of the session.
            val hadArguments = !data.arguments.isNullOrBlank()
            update.arguments?.takeIf { it.isNotBlank() }?.let { data.arguments = it }
            if (!hadArguments && !data.arguments.isNullOrBlank()) {
                // The chip label was derived from absent arguments at creation; re-derive
                // it now that the input is known (e.g. a "title" or sleep-style label).
                val lateTitle = ToolCallArgParser.extractChipTitle(data.arguments)
                    ?: ToolCallArgParser.defaultChipTitle(data.rawToolName, data.arguments)
                if (lateTitle != null) {
                    data.title = lateTitle
                    chip.updateTitle(lateTitle)
                }
            }
            if (update.autoDenied) data.autoDenied = true
            update.denialReason?.let { data.denialReason = it }
        }
        // Only a chip of the current turn ends its text segment: a sub-agent's tool calls complete while the
        // main agent is mid-sentence.
        val inCurrentTurn = currentTurn?.chipStrip?.hasToolChip(chip) == true
        if (inCurrentTurn && (status == "complete" || status == "completed" || status == "failed" || status == "denied")) {
            toolJustCompleted = true
        }
        if (allChips.values.none { it.isSpinning() }) spinTimer.stop()
    }

    /** The inputs a tool chip's popup shows. */
    @TestOnly
    fun popupInputs(toolId: String): String? = toolCallData[toolId]?.arguments

    /** The output a tool chip's popup shows. */
    @TestOnly
    fun popupOutput(toolId: String): String? = toolCallData[toolId]?.result

    private fun showToolPopup(toolId: String) {
        val data = toolCallData[toolId] ?: return
        val toolDef = toolRegistry?.findById(data.rawToolName)
        val mcpDescription = if (toolDef != null && !toolDef.isBuiltIn) toolDef.description() else null
        val failed = data.status == "failed"

        val resultPanel = when {
            !data.result.isNullOrBlank() ->
                ToolRenderers.codePanel(data.result!!)

            failed ->
                JBLabel("No error output was captured.").apply { foreground = JBColor.RED }

            else ->
                JBLabel("No result available").apply { foreground = UIUtil.getContextHelpForeground() }
        }

        ApplicationManager.getApplication().invokeLater {
            ToolCallPopup.show(
                ToolCallPopup.Request(
                    project = project,
                    title = data.title,
                    kind = data.kind,
                    toolName = data.rawToolName,
                    toolDisplayName = toolDef?.displayName(),
                    paramsJson = data.arguments,
                    resultPanel = resultPanel,
                    outputContent = data.result,
                    toolDescription = mcpDescription,
                    autoDenied = data.autoDenied,
                    denialReason = data.denialReason,
                    tabTarget = ToolTabTargetResolver.resolve(data.rawToolName, data.arguments, data.result),
                )
            )
        }
    }

    override fun addSubAgentEntry(
        id: String, agentType: String, description: String,
        prompt: String?, initialState: ChatPanelApi.SubAgentInitialState
    ) {
        if (currentTurn?.markdownPane != null) finalizeTurn()
        val nested = NestedSessionChatView.isNestedEntryId(id)
        val label = subAgentLabel(agentType)
        // Start allocation one slot past the main agent's color so sub-agents never share
        // the same accent as the parent (e.g. both "copilot" and the first sub-agent would
        // otherwise both land on SA_COLORS[0]). A nested session has an accent of its own and
        // takes no slot, so it does not shift the colors of the sub-agents that follow it.
        val startOffset = if (currentAgentColorIndex >= 0) currentAgentColorIndex + 1 else 0
        val colorIndex = if (nested) 0 else (startOffset + nextSubAgentColor++) % ChatTheme.SA_COLOR_COUNT
        val accent: Color = if (nested) ChatTheme.NESTED_COLOR else ChatTheme.SA_COLORS[colorIndex]

        // Sub-agent chip in the parent turn's chip strip. A nested session has none: the chip of the
        // run_nested_session call is already there, in its colour, and the entry's header shows the state.
        if (!nested) {
            val chipTitle = "[$label] $description"
            toolCallData[id] =
                ToolCallData(chipTitle, "think", agentType, SubAgentArguments.popupParams(null, agentType, description, prompt))
            val chip = ToolChipComponent(
                chipTitle, "think", "running", false,
                McpServerSettings.getInstance(project)
            ) { showToolPopup(id) }
            allChips[id] = chip
            ensureTurn().chipStrip.addToolChip(chip)
            if (!spinTimer.isRunning) spinTimer.start()
        }

        // Prompt bubble: shows what was sent to the sub-agent. Agents that only reveal it later
        // (OpenCode) get it from updateSubAgentDetails instead.
        var promptRow: JPanel? = null
        if (!prompt.isNullOrBlank()) {
            finalizeTurn()
            promptRow = addRow(createSubAgentPromptBubble(label, accent, prompt))
        }
        val subChipStrip = ChipStripPanel().apply { isVisible = false }
        val contentBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        contentBox.add(subChipStrip)

        val statusLabel = if (nested) JBLabel(NestedState.RUNNING.icon).apply {
            name = NESTED_STATUS_NAME
            toolTipText = NestedState.RUNNING.description
        } else null
        // Same icon and tooltip as the chat input's gauge; grey and "no usage reported yet" until figures arrive.
        val gaugeLabel = if (nested) JBLabel(ContextGaugeIcon(null)).apply {
            name = NESTED_GAUGE_NAME
            toolTipText = ContextGauge.tooltip(null, null)
            border = JBUI.Borders.emptyRight(6)
        } else null
        val sectionWrapper = if (statusLabel != null && gaugeLabel != null) {
            createNestedFrame(accent, label, statusLabel, gaugeLabel, contentBox)
        } else {
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(4, 12, 4, 0)
                alignmentX = Component.LEFT_ALIGNMENT
                add(contentBox, BorderLayout.CENTER)
            }
        }
        val sectionRow = addRow(sectionWrapper)
        val section = SubAgentSection(
            colorIndex, label, description, subChipStrip, contentBox, sectionRow, promptRow,
            nested = nested, statusLabel = statusLabel, gaugeLabel = gaugeLabel
        )
        subAgentSections[id] = section
        applySectionVisibility(section)

        if (initialState.status != null) {
            updateSubAgentResult(
                id, initialState.status, initialState.result,
                initialState.description, initialState.autoDenied, initialState.denialReason
            )
        }
    }

    /**
     * The frame of a nested session's entry: a rounded border and tint in the nested accent around a header (icon,
     * title and live status) and the entry's content, so it reads as one unit apart from the chat's own agents.
     */
    private fun createNestedFrame(
        accent: Color, label: String, status: JBLabel, gauge: JBLabel, content: JPanel
    ): JPanel {
        val title = JBLabel("Nested session \u00B7 $label", AllIcons.Hierarchy.Subtypes, SwingConstants.LEADING).apply {
            foreground = accent
            font = font.deriveFont(Font.BOLD)
            iconTextGap = JBUI.scale(6)
        }
        // Top right: the context gauge, then the state of the session.
        val indicators = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            add(gauge)
            add(status)
        }
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.emptyBottom(6)
            add(title, BorderLayout.WEST)
            add(indicators, BorderLayout.EAST)
        }
        val frame = RoundedPanel(
            NativeChatColors.nestedFrameBg(accent), NativeChatColors.nestedFrameBorder(accent), JBUI.scale(12)
        ).apply {
            border = JBUI.Borders.empty(8, 10)
            alignmentX = Component.LEFT_ALIGNMENT
            add(header, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 12, 4, 0)
            alignmentX = Component.LEFT_ALIGNMENT
            add(frame, BorderLayout.CENTER)
        }
    }

    private fun subAgentLabel(agentType: String): String = SUB_AGENT_INFO[agentType]?.displayName ?: agentType

    /**
     * Puts the session's state into a nested entry's header as an icon, so it takes no more room than the icon
     * itself; other sub-agents have none. The words are in the tooltip.
     */
    private fun showNestedStatus(section: SubAgentSection, status: String) {
        val label = section.statusLabel ?: return
        val state = nestedState(status)
        label.icon = state.icon
        label.text = ""
        label.toolTipText = state.description
    }

    /** What the header's status icon stands for. */
    private enum class NestedState(val icon: Icon, val description: String) {
        RUNNING(AnimatedIcon.Default(), "Running"),
        DONE(AllIcons.RunConfigurations.TestPassed, "Completed"),
        FAILED(AllIcons.RunConfigurations.TestFailed, "Failed"),
    }

    private fun nestedState(status: String): NestedState = when (status) {
        "completed", "complete" -> NestedState.DONE
        "running", "in_progress", "pending" -> NestedState.RUNNING
        else -> NestedState.FAILED
    }

    private fun createSubAgentPromptBubble(label: String, accent: Color, prompt: String): JPanel =
        createSubAgentBubble(accent, "**@$label** $prompt")

    override fun updateSubAgentDetails(id: String, agentType: String?, description: String?, prompt: String?) {
        val section = subAgentSections[id] ?: return
        if (!agentType.isNullOrBlank()) section.label = subAgentLabel(agentType)
        if (!description.isNullOrBlank()) section.description = description
        // A nested session has no chip of its own, see addSubAgentEntry.
        if (!section.nested) {
            val chipTitle = "[${section.label}] ${section.description}"
            toolCallData[id]?.title = chipTitle
            allChips[id]?.updateTitle(chipTitle)
            toolCallData[id]?.let { it.arguments = SubAgentArguments.popupParams(it.arguments, agentType, description, prompt) }
        }
        if (prompt.isNullOrBlank() || section.promptRow != null) return
        val at = contentPanel.getComponentZOrder(section.row)
        if (at < 0) return
        val promptRow = rowContainer(createSubAgentPromptBubble(section.label, section.accent, prompt))
        contentPanel.add(promptRow, at)
        section.promptRow = promptRow
        applySectionVisibility(section)
        contentPanel.revalidate()
        if (autoScrollEnabled) scrollToBottom()
    }

    /**
     * Shows a nested session's context fill in its header with the same gauge as the chat input: icon from
     * [ContextGaugeIcon], tooltip from [ContextGauge.tooltip]. Other sub-agents have no gauge.
     */
    override fun updateSubAgentContext(id: String, used: Long?, size: Long?) {
        val section = subAgentSections[id] ?: return
        val label = section.gaugeLabel ?: return
        section.contextGauge.update(used, size)
        label.icon = ContextGaugeIcon(section.contextGauge.fraction())
        label.toolTipText = section.contextGauge.tooltip()
        label.repaint()
    }

    override fun updateSubAgentResult(
        id: String, status: String, result: String?,
        description: String?, autoDenied: Boolean, denialReason: String?
    ) {
        // The chip's popup shows the answer as its output, never a background sub-agent's status note.
        val output = result?.takeIf { it.isNotBlank() && !BackgroundSubAgentNotes.isNote(it) }
        updateToolCall(
            id, status,
            ChatPanelApi.ToolCallUpdate(
                details = output, description = description, autoDenied = autoDenied, denialReason = denialReason
            )
        )

        val section = subAgentSections[id] ?: return
        val accent = section.accent
        showNestedStatus(section, status)
        if (status != MessageFormatter.ChipStatus.RUNNING) {
            section.textPane?.notifyStreamDone()
            section.thinkingPane?.notifyStreamDone()
        }

        // Show the result text in the sub-agent's indented section. A nested session shows its state in its header,
        // so without an answer it has nothing more to say: a line that only repeats the state would cost room.
        val resultText = when {
            !result.isNullOrBlank() -> result
            section.nested -> null
            status == "completed" || status == "complete" -> "\u2713 Completed"
            else -> "\u2716 Failed"
        }
        if (resultText == null) {
            section.contentBox.revalidate()
            return
        }

        // If we already have a result row, replace its content instead of appending a duplicate.
        if (section.resultRow != null) {
            val existingBubble = section.resultRow!!
            val pane = findMarkdownPane(existingBubble)
            pane?.setCompleteMarkdown(resultText)
        } else {
            section.resultRow = createSpacedSubAgentBubble(accent, resultText).also { section.contentBox.add(it) }
        }
        section.contentBox.revalidate()
        if (autoScrollEnabled) scrollToBottom()
    }

    /** Creates a sub-agent colored markdown bubble row; the caller adds it to a container. */
    private fun createSubAgentBubble(accent: Color, markdown: String): JPanel {
        val pane = createSubAgentPane()
        pane.setCompleteMarkdown(markdown)
        return createSubAgentBubbleRow(accent, pane)
    }

    private fun createSubAgentPane(): NativeMarkdownPane = NativeMarkdownPane(fileNavigator).also {
        it.onHeightGrew = { if (autoScrollEnabled) scrollToBottom() }
        allMarkdownPanes += it
    }

    private fun createSubAgentBubbleRow(accent: Color, pane: NativeMarkdownPane): JPanel {
        val bubbleRow = createBubble(
            NativeChatColors.agentBubbleBg(accent),
            explicitBorder = NativeChatColors.agentBubbleBorder(accent)
        )
        trackAgentBubble(bubbleRow.bubble)
        bubbleRow.bubble.add(pane, BorderLayout.CENTER)
        bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        return bubbleRow.row
    }

    /** A sub-agent bubble inside a sub-agent section, spaced like the top-level rows that addRow wraps. */
    private fun createSpacedSubAgentBubble(accent: Color, markdown: String): JPanel =
        rowContainer(createSubAgentBubble(accent, markdown))

    /**
     * Builds the subagent's conversation from the chat's own components: agent bubbles for its
     * text, a tool chip per tool call (opening the usual tool popup), and a collapsed thinking
     * chip for its reasoning. The prompt is not part of [children]; it is shown above the section.
     */
    private fun buildTranscriptPanel(children: List<EntryData>, accent: Color): JPanel {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        var strip: ChipStripPanel? = null
        val reasoning = StringBuilder()

        fun closeStrip() {
            strip?.let { if (reasoning.isNotBlank()) addReasoningTo(it, reasoning.toString()) }
            reasoning.setLength(0)
            strip = null
        }

        fun currentStrip(): ChipStripPanel = strip ?: ChipStripPanel().also {
            panel.add(rowContainer(it))
            strip = it
        }

        for (child in children) {
            when (child) {
                is EntryData.Text -> {
                    closeStrip()
                    panel.add(createSpacedSubAgentBubble(accent, child.raw))
                }

                is EntryData.Thinking -> {
                    currentStrip()
                    if (reasoning.isNotEmpty()) reasoning.append("\n\n")
                    reasoning.append(child.raw)
                }

                is EntryData.ToolCall -> addTranscriptToolChip(currentStrip(), child)
                else -> Unit
            }
        }
        closeStrip()
        return panel
    }

    private fun addTranscriptToolChip(strip: ChipStripPanel, call: EntryData.ToolCall) {
        addToolChipTo(
            strip, call.entryId, call.title, call.arguments,
            findTool(call.title)?.cssKindName() ?: call.kind,
            call.status ?: "complete"
        )
        toolCallData[call.entryId]?.result = call.result
    }

    /** Adds a collapsed thinking chip + bubble holding [markdown] to [strip]. */
    private fun addReasoningTo(strip: ChipStripPanel, markdown: String) {
        addThoughtChipTo(strip).setCompleteMarkdown(markdown)
    }

    /** Adds a collapsed "Thought" chip to [strip] and returns the pane of the hidden bubble it opens. */
    private fun addThoughtChipTo(strip: ChipStripPanel): NativeMarkdownPane {
        val (wrapper, pane, bubbleRow) = createMarkdownBubble(NativeChatColors.THINK_BG)
        trackAgentBubble(bubbleRow.bubble)
        bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        wrapper.border = JBUI.Borders.emptyTop(4)
        strip.setThinkingBubble(wrapper)
        strip.addThinkingChip(ThinkingChipComponent(active = false) {
            strip.toggleThinkingBubble()
            strip.revalidate()
            strip.repaint()
        })
        return pane
    }

    /** Fills a replayed sub-agent's section from its stored children. */
    @VisibleForTesting
    fun setSubAgentTranscript(id: String, children: List<EntryData>) {
        val section = subAgentSections[id] ?: return
        // A section that streamed its sub-agent's session already shows the transcript's text and tools.
        if (section.transcriptPanel != null || section.streamed) return
        // The result bubble already shows the sub-agent's final answer, which is also its last
        // text part; showing it in both places would duplicate it.
        val answer = section.resultRow?.let { findMarkdownPane(it)?.getRawText() }?.trim()
        val last = children.lastOrNull()
        val shown = if (last is EntryData.Text && last.raw.trim() == answer) children.dropLast(1) else children
        if (shown.isEmpty()) return

        val panel = buildTranscriptPanel(shown, section.accent)
        addAboveResult(section, panel)
        section.transcriptPanel = panel
        if (autoScrollEnabled) scrollToBottom()
    }

    /** Adds [component] to the section's content; the result bubble stays last, as with other agents' sub-agents. */
    private fun addAboveResult(section: SubAgentSection, component: JComponent) {
        val resultIndex = section.resultRow?.let { section.contentBox.components.indexOf(it) } ?: -1
        if (resultIndex >= 0) section.contentBox.add(component, resultIndex) else section.contentBox.add(component)
        section.contentBox.revalidate()
    }

    private fun chipStripOf(section: SubAgentSection): ChipStripPanel = section.chipStrip ?: ChipStripPanel().also {
        addAboveResult(section, rowContainer(it))
        section.chipStrip = it
    }

    /** Finds the first NativeMarkdownPane inside a component tree (for updating existing bubbles). */
    private fun findMarkdownPane(container: Container): NativeMarkdownPane? {
        for (comp in container.components) {
            if (comp is NativeMarkdownPane) return comp
            if (comp is Container) {
                val found = findMarkdownPane(comp)
                if (found != null) return found
            }
        }
        return null
    }

    override fun addSubAgentToolCall(
        subAgentId: String, toolId: String, title: String, arguments: String?, kind: String?
    ) {
        val section = subAgentSections[subAgentId]
        if (section == null) {
            // Fallback: add to the current turn if the section is missing.
            addToolCallEntry(toolId, title, arguments, kind, false)
            return
        }
        section.streamed = true
        section.textBreaks.chipAdded()
        addToolChipTo(chipStripOf(section), toolId, title, arguments, kind)
        if (autoScrollEnabled) scrollToBottom()
    }

    override fun appendSubAgentText(subAgentId: String, text: String, messageId: String?) {
        val section = subAgentSections[subAgentId] ?: run {
            LOG.warn("No sub-agent section $subAgentId for streamed sub-agent text; dropping ${text.length} chars")
            return
        }
        section.streamed = true
        val newBlock = section.textBreaks.startsNewBlock(messageId)
        val current = section.textPane
        if (!newBlock && current != null) {
            current.appendMarkdown(text)
        } else {
            current?.notifyStreamDone()
            section.thinkingPane?.notifyStreamDone()
            val pane = createSubAgentPane()
            addAboveResult(section, rowContainer(createSubAgentBubbleRow(section.accent, pane)))
            section.textPane = pane
            section.chipStrip = null
            section.thinkingPane = null
            pane.appendMarkdown(SubAgentTextBreaks.blockStart(text))
        }
        if (autoScrollEnabled) scrollToBottom()
    }

    override fun appendSubAgentThought(subAgentId: String, text: String) {
        val section = subAgentSections[subAgentId] ?: run {
            LOG.warn("No sub-agent section $subAgentId for streamed sub-agent reasoning; dropping ${text.length} chars")
            return
        }
        if (section.thinkingPane == null && text.isBlank()) return
        section.streamed = true
        section.textBreaks.chipAdded()
        // Collapsed, unlike the main agent's live thinking: a sub-agent's reasoning is there to look up.
        val pane = section.thinkingPane ?: addThoughtChipTo(chipStripOf(section)).also { section.thinkingPane = it }
        pane.appendMarkdown(text)
    }

    /**
     * Adds a tool chip to [strip] whose click opens the usual tool popup. [status] is the chip's
     * initial status; only a "running" chip starts the spinner.
     */
    private fun addToolChipTo(
        strip: ChipStripPanel, toolId: String, title: String, arguments: String?, kind: String?,
        status: String = "running"
    ) {
        val resolvedKind = kind ?: "other"
        val displayTitle = ToolCallArgParser.extractChipTitle(arguments)
            ?: ToolCallArgParser.defaultChipTitle(title, arguments)
            ?: resolveToolDisplayName(title)
        toolCallData[toolId] = ToolCallData(displayTitle, resolvedKind, title, arguments, status)
        val chip = ToolChipComponent(
            displayTitle, kind, status, false,
            McpServerSettings.getInstance(project)
        ) { showToolPopup(toolId) }
        allChips[toolId] = chip
        strip.addToolChip(chip)
        if (chip.isSpinning() && !spinTimer.isRunning) spinTimer.start()
    }

    override fun updateSubAgentToolCall(
        toolId: String, status: String, details: String?,
        description: String?, autoDenied: Boolean, denialReason: String?, arguments: String?
    ) = updateToolCall(
        toolId,
        status,
        ChatPanelApi.ToolCallUpdate(
            details = details,
            description = description,
            autoDenied = autoDenied,
            denialReason = denialReason,
            arguments = arguments
        )
    )

    override fun addErrorEntry(message: String) {
        finalizeTurn()
        val pane = createMarkdownPane("✗ $message")
        val (row, bubble) = createMessageRow(pane, NativeChatColors.ERROR_BG) { bubbleRow ->
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        trackAgentBubble(bubble)
        addRow(row)
    }

    override fun addInfoEntry(message: String) {
        val pane = createMarkdownPane("ℹ $message")
        val (row, bubble) = createMessageRow(pane, agentBg(), explicitBorder = agentBorder()) { bubbleRow ->
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        trackAgentBubble(bubble)
        addRow(row)
    }

    override fun hasContent(): Boolean = contentPanel.componentCount > 0

    override fun addSessionSeparator(timestamp: String, agent: String) {
        finalizeTurn()
        lastShownTimestampMinute = ""
        addRow(createSessionSeparatorRow(timestamp, agent))
    }

    override fun showPlaceholder(text: String) {
        if (contentPanel.componentCount > 0) return
        val label = JBLabel(text).apply {
            foreground = UIUtil.getContextHelpForeground()
            horizontalAlignment = SwingConstants.CENTER
            alignmentX = Component.CENTER_ALIGNMENT
        }
        placeholderLabel = label
        contentPanel.add(label)
        contentPanel.revalidate()
    }

    override fun clear() {
        allMarkdownPanes.forEach { it.dispose() }
        allMarkdownPanes.clear()
        hideWorkingIndicator()
        contentPanel.removeAll()
        contentPanel.revalidate()
        contentPanel.repaint()
        currentTurn = null
        workingIndicatorWrapper = null
        loadMoreContainer = null
        allChips.clear()
        toolCallData.clear()
        subAgentSections.clear()
        nextSubAgentColor = 0
        promptRail.clearPrompts()
        nudgeBubbles.clear()
        queuedMessages.clear()
        currentModelLabel = null
        if (spinTimer.isRunning) spinTimer.stop()
        pendingAskUserRespond.set(null)
        pendingAskUserActions = null
        pendingPermissionResolvers.clear()
        pendingPermissionExpiries.clear()
        placeholderLabel = null
    }

    override fun finishResponse(toolCallCount: Int, modelId: String, multiplier: String) {
        hideWorkingIndicator()
        collapseThinking()
        finalizeTurn()
    }

    override fun emitTurnStats(stats: TurnStatsData) {
        addRow(createTurnStatsRow(stats, modelName(stats.model)))
    }

    override fun showButtonStrip(strip: ButtonStrip) {
        if (strip.isEmpty) return
        val panel = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        // Same presentation as the blocking question: an agent bubble with the buttons below it.
        strip.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            val pane = createMarkdownPane(caption)
            val (bubbleRow, bubble) = createMessageRow(pane, agentBg(), explicitBorder = agentBorder()) { row ->
                row.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
            }
            trackAgentBubble(bubble)
            addRow(bubbleRow)
        }
        val buttons = mutableListOf<JButton>()
        var stripRow: JComponent? = null
        // Any choice (or dismissal) consumes the whole strip: remove it from the chat.
        val consumeStrip = {
            currentQuickReplyButtons = emptyList()
            stripRow?.let { contentPanel.remove(it) }
            contentPanel.revalidate()
            contentPanel.repaint()
        }
        strip.replies.forEach { reply ->
            val btn = createStyledButton(reply.label, reply.style, reply.dismiss)
            btn.addActionListener {
                consumeStrip()
                if (!reply.dismiss) onQuickReply?.invoke(reply.text)
            }
            buttons.add(btn)
            panel.add(btn)
        }
        strip.actions.forEach { action ->
            val btn = createStyledButton(action.label, action.style, false)
            btn.toolTipText = actionTooltip(action)
            btn.addActionListener {
                consumeStrip()
                addUserDecisionBubble(action.label)
                val chipId = startActionChip(action)
                ButtonActionRunner.run(project, action) { outcome ->
                    finishActionChip(chipId, outcome)
                    // Nobody is waiting for the result: tell the agent on its next prompt.
                    ButtonActionRunner.recordNote(project, outcome)
                }
            }
            buttons.add(btn)
            panel.add(btn)
        }
        val close = JButton(AllIcons.Actions.Close).apply {
            toolTipText = "Dismiss"
            isBorderPainted = false
            isContentAreaFilled = false
            addActionListener { consumeStrip() }
        }
        panel.add(close)
        currentQuickReplyButtons = buttons + close
        stripRow = addRow(panel)
    }

    /** Shows a running tool chip for a clicked action button; returns its id for [finishActionChip]. */
    private fun startActionChip(action: ActionButton): String {
        val id = "button-action-${java.util.UUID.randomUUID()}"
        // Start a fresh turn so the chip lands below the question and the user's reply bubble,
        // not in the earlier chip strip above them.
        finalizeTurn()
        addToolCallEntry(id, action.tool, action.arguments.toString(), null, isMcpHandled = true)
        return id
    }

    private fun finishActionChip(id: String, outcome: ButtonActionRunner.Outcome) {
        updateToolCall(
            id,
            if (outcome.success) "completed" else "failed",
            ChatPanelApi.ToolCallUpdate(details = outcome.summary)
        )
    }

    private fun createStyledButton(label: String, style: ButtonStyle, dismiss: Boolean): JButton =
        JButton(ellipsize(label)).apply {
            if (label.length > BUTTON_LABEL_MAX_CHARS) toolTipText = label
            applyChatFont()
            foreground = when {
                dismiss -> UIUtil.getContextHelpForeground()
                style == ButtonStyle.DANGER -> JBColor.RED
                style == ButtonStyle.PRIMARY -> USER_COLOR
                style == ButtonStyle.WARNING -> JBColor.ORANGE
                style == ButtonStyle.SUCCESS -> JBColor(0x2E7D32, 0x6AAB73)
                else -> null
            }
        }

    private fun ellipsize(label: String): String =
        if (label.length > BUTTON_LABEL_MAX_CHARS) label.take(BUTTON_LABEL_MAX_CHARS - 1).trimEnd() + "…" else label

    private fun actionTooltip(action: ActionButton): String {
        val args = action.arguments.toString().let { if (it.length > 300) it.take(300) + "…" else it }
        return "Runs ${action.tool} $args"
    }

    override fun disableQuickReplies() {
        currentQuickReplyButtons.forEach { it.isEnabled = false }
        currentQuickReplyButtons = emptyList()
    }

    override fun cancelAllRunning() {
        hideWorkingIndicator()
        finalizeTurn()
    }

    override fun getConversationText(): String = ""
    override fun getCompressedSummary(maxChars: Int): String = ""
    override fun getConversationHtml(): String = ""
    override fun getLastResponseText(): String = ""
    override fun getPageHtml(): String? = null

    /**
     * Collapsible card for the unified diff of a proposed edit: a header bar showing the
     * target file name (with its file-type icon, full path on hover) and colored +/-
     * change statistics with a show/hide toggle, over the bounded scrollable monospace
     * diff block ({@link #createDiffBlock}). When {@code oldText}/{@code newText} are
     * supplied, the header also offers an "Open in editor" link that shows the diff view
     * (Current vs Proposed by agent) in the editor area — with syntax highlighting and
     * line numbers — while the decision buttons stay in the chat.
     */
    private fun createDiffCard(
        diff: String, path: String?, added: Int, removed: Int,
        oldText: String?, newText: String?, reqId: String
    ): JComponent {
        val diffBlock = createDiffBlock(diff)
        var toggleDiff: () -> Unit = {}
        val toggleButton = InplaceButton("Hide diff", AllIcons.General.ChevronDown) { toggleDiff() }
        val header = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(2, 6)
            add(toggleButton, BorderLayout.WEST)
            val title = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                isOpaque = false
                val fileName = path?.let { it.substringAfterLast('/').substringAfterLast('\\') } ?: ""
                val typeIcon = FileTypeManager.getInstance()
                    .getFileTypeByFileName(if (fileName.isEmpty()) "file.txt" else fileName).icon
                add(JBLabel(typeIcon).apply { border = JBUI.Borders.emptyRight(2) })
                val nameLabel = JBLabel(if (fileName.isEmpty()) "proposed change" else fileName)
                nameLabel.foreground = UIUtil.getContextHelpForeground()
                if (path != null) nameLabel.toolTipText = path
                add(nameLabel)
            }
            add(title, BorderLayout.CENTER)
            val stats = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                isOpaque = false
                val addLabel = JBLabel("+$added")
                addLabel.foreground = ToolRenderers.SUCCESS_COLOR
                val delLabel = JBLabel("\u2212$removed")
                delLabel.foreground = ToolRenderers.FAIL_COLOR
                add(addLabel)
                add(delLabel)
                if (newText != null) {
                    add(Box.createHorizontalStrut(JBUI.scale(2)))
                    add(InplaceButton("Open diff in editor", AllIcons.Actions.Diff) {
                        EditApprovalDiffTabs.getInstance(project).open(project, reqId, path, oldText, newText)
                    })
                }
            }
            add(stats, BorderLayout.EAST)
            val clickToggle = object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) toggleDiff()
                }
            }
            for (c in listOf<JComponent>(this, title, stats) + title.components.filterIsInstance<JComponent>()
                + stats.components.filterIsInstance<JLabel>()) {
                c.addMouseListener(clickToggle)
                c.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }
        }
        val card = object : JPanel(BorderLayout()) {
            // Keep the diff block's full width available when the panel is wide.
            override fun getAlignmentX(): Float = Component.LEFT_ALIGNMENT

            // The card must always prefer the same width the approval bubble above it
            // caps at (94% of the viewport) — both expanded and collapsed. When the
            // diff block is hidden it contributes nothing to the preferred size, and
            // the header alone is much narrower, so the wrapping bubble would shrink.
            // Resolved at layout time by walking up to the nearest JViewport (a value
            // computed at construction time would be stale — nothing is parented yet),
            // exactly like createBubble does.
            override fun getPreferredSize(): Dimension {
                val pref = super.getPreferredSize()
                var insetH = 0
                var anc: Container? = parent
                while (anc != null) {
                    if (anc is JViewport && anc.width > 0) {
                        val available = (anc.width - insetH).coerceAtLeast(0)
                        val w = ((available * MAX_BUBBLE_WIDTH_FRACTION).toInt())
                            .coerceAtLeast(JBUI.scale(200))
                        return Dimension(max(pref.width, min(w, available)), pref.height)
                    }
                    insetH += anc.insets.left + anc.insets.right
                    anc = anc.parent
                }
                return pref
            }
        }
        toggleDiff = {
            diffBlock.isVisible = !diffBlock.isVisible
            toggleButton.setIcon(if (diffBlock.isVisible) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight)
            toggleButton.toolTipText = if (diffBlock.isVisible) "Hide diff" else "Show diff"
            card.revalidate()
            card.repaint()
        }
        card.add(header, BorderLayout.NORTH)
        card.add(diffBlock, BorderLayout.CENTER)
        card.border = JBUI.Borders.empty(2, 0)
        return card
    }

    /**
     * Horizontally scrollable monospace block for the unified diff of a proposed edit.
     * A JTextPane (never soft-wraps long lines) inside a JBScrollPane that does not track
     * the viewport width, so a horizontal scrollbar appears when the diff is wider than
     * the card. +/- lines colored with the theme-aware success/fail colors the tool
     * renderers use; escape character is irrelevant (styled text, not HTML).
     */
    private fun createDiffBlock(diff: String): JComponent {
        val addAttr = SimpleAttributeSet().apply {
            StyleConstants.setForeground(this, ToolRenderers.SUCCESS_COLOR)
            StyleConstants.setFontFamily(this, "JetBrains Mono")
            StyleConstants.setFontSize(this, UIUtil.getLabelFont().size)
        }
        val delAttr = SimpleAttributeSet().apply {
            StyleConstants.setForeground(this, ToolRenderers.FAIL_COLOR)
            StyleConstants.setFontFamily(this, "JetBrains Mono")
            StyleConstants.setFontSize(this, UIUtil.getLabelFont().size)
        }
        val ctxAttr = SimpleAttributeSet().apply {
            StyleConstants.setForeground(this, UIUtil.getContextHelpForeground())
            StyleConstants.setFontFamily(this, "JetBrains Mono")
            StyleConstants.setFontSize(this, UIUtil.getLabelFont().size)
        }
        val textPane = object : JTextPane() {
            override fun getScrollableTracksViewportWidth(): Boolean = false
            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        }.apply {
            isEditable = false
            background = NativeChatColors.CODE_BG
            border = JBUI.Borders.empty(6, 8)
            val doc = styledDocument
            // Drop trailing empty artifacts: the diff text ends with a newline and the
            // loop appends one per line, which would otherwise render blank rows.
            for (line in diff.lines().dropLastWhile { it.isEmpty() }) {
                val attr = when {
                    line.startsWith("+") -> addAttr
                    line.startsWith("-") -> delAttr
                    else -> ctxAttr
                }
                doc.insertString(doc.length, line + "\n", attr)
            }
            caretPosition = 0
        }
        val maxViewportHeight = JBUI.scale(320)
        val scroll = object : JBScrollPane(textPane) {
            override fun getPreferredSize(): Dimension {
                val content = textPane.preferredSize
                val ins = insets
                val viewportHeight = DiffViewportSizing.viewportHeight(
                    content.height, content.width, width - ins.left - ins.right,
                    horizontalScrollBar.preferredSize.height, maxViewportHeight
                )
                return Dimension(0, viewportHeight + ins.top + ins.bottom)
            }
        }.apply {
            border = BorderFactory.createLineBorder(NativeChatColors.TABLE_BORDER)
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            alignmentX = Component.LEFT_ALIGNMENT
        }
        scroll.addComponentListener(object : ComponentAdapter() {
            private var lastWidth = -1
            override fun componentResized(e: ComponentEvent) {
                if (scroll.width != lastWidth) {
                    lastWidth = scroll.width
                    scroll.revalidate()
                }
            }
        })
        return scroll
    }

    override fun showPermissionRequest(
        reqId: String, toolDisplayName: String, description: String,
        onRespond: (PermissionResponse) -> Unit
    ) {
        // Hidden, not removed, so its timer and countdown state survive the card.
        if (workingIndicatorWrapper != null) {
            cardsHidingWorkingIndicator += reqId
            updateWorkingIndicatorVisibility()
        }
        val parsed = PermissionRequestContent.parse(toolDisplayName, description)
        // Unified diff of the proposed edit renders as a collapsible card (see below);
        // its header carries the path and +/- stats, so those args must not also appear
        // as summary rows — but only when the card actually renders.
        val diffArg = parsed.args.firstOrNull { it.isDiff }
        val hasDiffCard = diffArg != null
        val markdown = buildString {
            if (parsed.question != null) {
                append(parsed.question)
            } else {
                append("**").append(PermissionRequestContent.DEFAULT_HEADLINE).append("**")
            }
            append("\n\ntool: `").append(parsed.toolName).append("`")
            for (arg in parsed.args) {
                if (arg.isDiff) continue  // rendered as the diff card below
                if (hasDiffCard && (arg.key == "path" || arg.key == "diffAdded"
                        || arg.key == "diffRemoved" || arg.key == "oldText"
                        || arg.key == "newText" || arg.key == "autoOpenDiff")
                ) continue
                append("\n\n").append(arg.key).append(": ").append(arg.value)
            }
        }
        val pane = createMarkdownPane(markdown)
        val (bubbleRow, _) = createMessageRow(pane, agentBg(), explicitBorder = agentBorder()) { row ->
            row.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        addRow(bubbleRow)

        // Unified diff of the proposed edit renders as a collapsible card: header bar with
        // the target path and +/- change stats over a bounded scrollable monospace diff
        // (no soft wrap — long code lines scroll horizontally).
        if (diffArg != null) {
            // renderValue wraps string args in display quotes; the diff card wants the raw
            // values, so strip one pair of surrounding double quotes (never more).
            fun rawValue(key: String): String? =
                parsed.args.firstOrNull { it.key == key }?.value?.let { v ->
                    if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\""))
                        v.substring(1, v.length - 1) else v
                }

            val path = rawValue("path")
            val added = parsed.args.firstOrNull { it.key == "diffAdded" }?.value?.toIntOrNull() ?: 0
            val removed = parsed.args.firstOrNull { it.key == "diffRemoved" }?.value?.toIntOrNull() ?: 0
            val oldText = rawValue("oldText")
            val newText = rawValue("newText")
            // The diff string itself arrives quote-wrapped too; without stripping, the
            // first line renders as `"+…` (quote before the + breaks add-coloring) and
            // the last line ends with a stray quote.
            val diff = rawValue("diff") ?: diffArg.value
            // Wrap the card in the same rounded agent bubble (and width cap) as the
            // approval summary above it, so the two read as one unit visually.
            val (diffRow, _) = createMessageRow(
                createDiffCard(diff, path, added, removed, oldText, newText, reqId),
                agentBg(), explicitBorder = agentBorder()
            )
            addRow(diffRow)
        }

        val buttonsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.emptyLeft(8)
        }
        val buttons = mutableListOf<JButton>()
        var buttonsRow: JComponent? = null
        val choices = listOf(
            "Deny" to PermissionResponse.DENY,
            "Allow Once" to PermissionResponse.ALLOW_ONCE,
            "Allow Session" to PermissionResponse.ALLOW_SESSION,
            "Allow Always" to PermissionResponse.ALLOW_ALWAYS
        )
        // Single completion point: first resolution wins (card button, notification
        // action, web response); later triggers are no-ops.
        val resolved = java.util.concurrent.atomic.AtomicBoolean(false)
        val completeOnce: (String, PermissionResponse) -> Unit = { label, resp ->
            if (resolved.compareAndSet(false, true)) {
                pendingPermissionResolvers.remove(reqId)
                // Remove the expiry hook too: the request is decided, so a late
                // backend timeout/cancel must not re-disable anything — and the
                // closure pins the card's Swing components, so dropping it here
                // keeps the map from growing per answered request.
                pendingPermissionExpiries.remove(reqId)
                buttons.forEach { it.isEnabled = false }
                buttonsRow?.let { contentPanel.remove(it) }
                contentPanel.revalidate()
                contentPanel.repaint()
                addUserDecisionBubble(label)
                onPermissionCardResolved(reqId)
                // Close the editor diff tab opened for this request (auto-open or the
                // card's "Open in editor" link); no-op when none was opened.
                EditApprovalDiffTabs.getInstance(project).close(project, reqId)
                onRespond(resp)
            }
        }
        choices.forEach { (text, resp) ->
            val btn = JButton(text).apply {
                applyChatFont()
                addActionListener { completeOnce(text, resp) }
            }
            buttons.add(btn)
            buttonsPanel.add(btn)
        }
        buttonsRow = addRow(buttonsPanel)
        pendingPermissionResolvers[reqId] = { resp -> completeOnce(permissionDecisionLabel(resp), resp) }
        // Backend expiry (timeout/cancel) disables the card without recording a
        // decision: the request was answered on the agent side already.
        pendingPermissionExpiries[reqId] = {
            if (resolved.compareAndSet(false, true)) {
                pendingPermissionResolvers.remove(reqId)
                buttons.forEach { it.isEnabled = false }
                onPermissionCardResolved(reqId)
                contentPanel.revalidate()
                contentPanel.repaint()
            }
        }
    }

    /**
     * Hides the working indicator while a permission card waits on the user, but never during a sleep or
     * ask-user countdown, whose buttons must stay reachable.
     */
    private fun updateWorkingIndicatorVisibility() {
        val wrapper = workingIndicatorWrapper ?: return
        val visible = isWaitingMode || cardsHidingWorkingIndicator.isEmpty()
        if (wrapper.isVisible == visible) return
        wrapper.isVisible = visible
        contentPanel.revalidate()
        if (visible && autoScrollEnabled) scrollToBottom()
    }

    /** Ignores cards shown before the current indicator: they never hid it. */
    private fun onPermissionCardResolved(reqId: String) {
        if (!cardsHidingWorkingIndicator.remove(reqId)) return
        // The label counts from the agent's last activity; the time spent deciding is not activity.
        if (cardsHidingWorkingIndicator.isEmpty() && !isWaitingMode) workingStartMs = System.currentTimeMillis()
        updateWorkingIndicatorVisibility()
    }

    /** Display label for a permission decision, matching the card button texts. */
    private fun permissionDecisionLabel(resp: PermissionResponse): String = when (resp) {
        PermissionResponse.DENY -> "Deny"
        PermissionResponse.ALLOW_ONCE -> "Allow Once"
        PermissionResponse.ALLOW_SESSION -> "Allow Session"
        PermissionResponse.ALLOW_ALWAYS -> "Allow Always"
    }

    /**
     * Resolves a pending permission request from outside the chat card (notification
     * action button, web panel): runs the same cleanup as a card-button click —
     * buttons disappear, a user-decision bubble is added, the editor diff tab closes.
     * Must run on the EDT. Returns false when no pending card exists for the id
     * (e.g. the chat was cleared), so the caller can fall back to the raw callback.
     */
    fun resolvePermissionRequest(reqId: String, response: PermissionResponse): Boolean {
        val resolver = pendingPermissionResolvers.remove(reqId) ?: return false
        resolver(response)
        return true
    }

    /**
     * Retires a pending permission card whose request was resolved on the backend
     * without a user decision (timeout, cancel): disables the buttons without
     * recording a decision. Safe for unknown ids. Must run on the EDT.
     */
    fun expirePermissionRequest(reqId: String) {
        pendingPermissionResolvers.remove(reqId)
        pendingPermissionExpiries.remove(reqId)?.invoke()
    }

    private fun addUserDecisionBubble(label: String) {
        val pane = createMarkdownPane(label)
        val (row, bubble) = createMessageRow(
            pane,
            userBg(),
            explicitBorder = userBorder(),
            rightAligned = true
        ) { bubbleRow ->
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        trackUserBubble(bubble)
        addRow(row)
    }

    override fun showAskUserRequest(
        reqId: String, question: String, options: List<String>,
        deadlineEpochMs: Long, onRespond: (String) -> Unit,
        onExtend: () -> Long, onSuperseded: () -> Unit,
    ) {
        val strip = ButtonStrip(null, options.map { ReplyButton(it, it) }, emptyList())
        showAskUserButtons(reqId, question, strip, deadlineEpochMs, onRespond, onExtend, onSuperseded)
    }

    override fun showAskUserButtons(
        reqId: String, question: String, strip: ButtonStrip,
        deadlineEpochMs: Long, onRespond: (String) -> Unit,
        onExtend: () -> Long, onSuperseded: () -> Unit,
    ) {
        val pane = createMarkdownPane(question)
        val (bubbleRow, askBubble) = createMessageRow(pane, agentBg(), explicitBorder = agentBorder()) { row ->
            row.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        trackAgentBubble(askBubble)
        addRow(bubbleRow)

        val buttonsPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { isOpaque = false }
        val allButtons = mutableListOf<JButton>()
        var controlsRow: JComponent? = null

        // Single point of completion: revert waiting mode, disable the buttons, drop the
        // controls row, and add a user-decision bubble — guarded by an AtomicBoolean
        // so a late timer tick or a duplicate click can't fire onRespond twice.
        val resolved = java.util.concurrent.atomic.AtomicBoolean(false)
        val completeOnce: (String, String) -> Unit = { bubbleText, answer ->
            if (resolved.compareAndSet(false, true)) {
                pendingAskUserRespond.set(null)
                pendingAskUserActions = null
                stopWaitingMode()
                allButtons.forEach { it.isEnabled = false }
                controlsRow?.let { contentPanel.remove(it) }
                contentPanel.revalidate()
                contentPanel.repaint()
                addUserDecisionBubble(bubbleText)
                onRespond(answer)
            }
        }

        // Called when the working indicator countdown reaches zero. We deliberately do NOT
        // invoke onSuperseded() here — that would complete the backend future with the
        // "cancelled (superseded)" sentinel that's indistinguishable from an actual supersede.
        // Instead we stop the UI, disable the buttons, and let the backend's own
        // deadline-polling loop (PromptUserTool.awaitWithExtensibleDeadline) time out
        // naturally so the tool returns "user response timed out".
        val markTimedOut = {
            if (resolved.compareAndSet(false, true)) {
                pendingAskUserRespond.set(null)
                pendingAskUserActions = null
                if (indicatorOnlyForCountdown) {
                    // No turn is left to end and take the row down, so it goes with the countdown.
                    hideWorkingIndicator()
                } else {
                    isWaitingMode = false
                    waitTimeoutAction = null
                    workingTimer.stop()
                    waitExtendButton?.isVisible = false
                    workingLabel?.text = "\u23f1 Time expired"
                    updateWorkingIndicatorVisibility()
                }
                allButtons.forEach { it.isEnabled = false }
                controlsRow?.let { contentPanel.remove(it) }
                contentPanel.revalidate()
                contentPanel.repaint()
            }
        }

        // Populate the controls panel BEFORE handing it to addRow so the layout sees
        // every child on first realization (otherwise dynamic adds after addRow can
        // leave the option buttons invisible until the next revalidate).
        strip.replies.forEach { reply ->
            val btn = createStyledButton(reply.label, reply.style, reply.dismiss).apply {
                // Blocking prompt: the agent is waiting, so every reply (including a dismiss-styled one)
                // must answer; "dismiss" only means "just close the strip" for wait=false buttons.
                addActionListener { completeOnce(reply.text, reply.text) }
            }
            allButtons.add(btn)
            buttonsPanel.add(btn)
        }
        val actionButtons = mutableListOf<JButton>()
        strip.actions.forEach { action ->
            val btn = createStyledButton(action.label, action.style, false).apply {
                toolTipText = actionTooltip(action)
                addActionListener {
                    allButtons.forEach { it.isEnabled = false }
                    text = "${action.label}…"
                    ButtonActionRunner.run(project, action) { outcome ->
                        // Show the call as a tool chip (result viewable in its popup) rather than only
                        // reporting it to the agent, which would leave the user blind to the output.
                        completeOnce(action.label, outcome.summary)
                        // The chip goes below the "user said" bubble that completeOnce adds.
                        val chipId = startActionChip(action)
                        finishActionChip(chipId, outcome)
                    }
                }
            }
            allButtons.add(btn)
            actionButtons.add(btn)
            buttonsPanel.add(btn)
        }
        pendingAskUserActions = if (actionButtons.isEmpty()) null else reqId to actionButtons

        if (allButtons.isNotEmpty()) {
            val bottomRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.emptyLeft(8)
            }
            bottomRow.add(buttonsPanel)
            controlsRow = addRow(bottomRow)
        }
        pendingAskUserRespond.set { answer -> completeOnce(answer, answer) }
        showWaitingMode(deadlineEpochMs, onExtend) { markTimedOut() }
    }

    override fun resolvePendingAskUser(answer: String): Boolean {
        val respond = pendingAskUserRespond.get() ?: return false
        respond(answer)
        return true
    }

    /**
     * Clicks the pending ask-user request's action button at [index], so a press from elsewhere
     * (the web UI) runs exactly what a click in this panel runs. Must be called on the EDT.
     *
     * @return false when [reqId] is not the pending request, there is no such button, or the
     *         buttons are already disabled because one was pressed
     */
    fun pressAskUserAction(reqId: String, index: Int): Boolean {
        val (pendingId, buttons) = pendingAskUserActions ?: return false
        val button = buttons.getOrNull(index)
        if (pendingId != reqId || button == null || !button.isEnabled) return false
        button.doClick()
        return true
    }

    private val nudgeBubbles = mutableMapOf<String, JComponent>()

    private fun createNudgeRow(id: String, text: String, sent: Boolean): JPanel {
        val pane = createMarkdownPane(text)
        val (row, bubble) = createMessageRow(
            pane,
            userBg(),
            rightAligned = true,
            explicitBorder = userBorder(),
            noBorder = !sent,
        ) { bubbleRow ->
            if (!sent) {
                bubbleRow.addHoverButton(AllIcons.Actions.MoveDown, "Restore to input") {
                    onCancelNudge?.invoke(id)
                }
            }
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        trackUserBubble(bubble)
        return row
    }

    override fun showNudgeBubble(id: String, text: String, source: NudgeSource) {
        removeNudgeBubble(id)
        val row = createNudgeRow(id, text, sent = false)
        nudgeBubbles[id] = addRow(row)
    }

    override fun resolveNudgeBubble(id: String) {
        removeNudgeBubble(id)
    }

    override fun removeNudgeBubble(id: String) {
        nudgeBubbles.remove(id)?.let {
            contentPanel.remove(it)
            contentPanel.revalidate()
            contentPanel.repaint()
        }
    }

    override fun addNudgeEntry(id: String, text: String, source: NudgeSource) {
        addRow(createNudgeRow(id, text, sent = true))
    }

    private val queuedMessages = mutableMapOf<String, JComponent>()
    private val queuedCaptions = mutableMapOf<String, JBLabel>()

    override fun showQueuedMessage(id: String, text: String, caption: String?) {
        removeQueuedMessage(id)
        val pane = createMarkdownPane(text)
        val content: JComponent = if (caption != null) {
            val label = JBLabel(caption).apply {
                foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
                font = com.intellij.util.ui.JBUI.Fonts.smallFont()
            }
            queuedCaptions[id] = label
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(label, BorderLayout.NORTH)
                add(pane, BorderLayout.CENTER)
            }
        } else {
            pane
        }
        val (row, _) = createMessageRow(
            content,
            NativeChatColors.QUEUED_BUBBLE_BG,
            rightAligned = true,
            noBorder = true
        ) { bubbleRow ->
            bubbleRow.addHoverButton(AllIcons.Actions.MoveDown, "Restore to input") {
                onRestoreQueuedMessage?.invoke(id, pane.getRawText())
            }
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        // Queued messages live below the working indicator — append to the very end.
        placeholderLabel?.let { contentPanel.remove(it); placeholderLabel = null }
        val container = rowContainer(row)
        container.putClientProperty(QUEUED_TEXT_KEY, text)
        contentPanel.add(container)
        contentPanel.revalidate()
        if (autoScrollEnabled) scrollToBottom()
        queuedMessages[id] = container
    }

    override fun updateQueuedMessageCaption(id: String, caption: String) {
        queuedCaptions[id]?.text = caption
    }

    override fun removeQueuedMessage(id: String) {
        queuedCaptions.remove(id)
        queuedMessages.remove(id)?.let {
            contentPanel.remove(it)
            contentPanel.revalidate()
            contentPanel.repaint()
        }
    }

    override fun removeQueuedMessageByText(text: String) {
        val entry = queuedMessages.entries.firstOrNull { (_, row) ->
            row.getClientProperty(QUEUED_TEXT_KEY) == text
        } ?: return
        removeQueuedMessage(entry.key)
    }

    /** The text of the queued message shown with [id], or null when none is shown. */
    fun queuedMessageText(id: String): String? = queuedMessages[id]?.getClientProperty(QUEUED_TEXT_KEY) as? String

    private var currentModelLabel: JBLabel? = null

    /** The completion callback for the currently pending ask-user request; null when idle. */
    private val pendingAskUserRespond = java.util.concurrent.atomic.AtomicReference<((String) -> Unit)?>(null)

    /** The pending ask-user request's id and its action buttons, in order; null when there are none. EDT only. */
    private var pendingAskUserActions: Pair<String, List<JButton>>? = null

    /**
     * Resolution hooks for permission cards currently shown in this panel, keyed by
     * request id — lets responses arriving outside the card (notification actions,
     * web panel) run the same cleanup a card-button click does. EDT-confined.
     */
    private val pendingPermissionResolvers =
        java.util.concurrent.ConcurrentHashMap<String, (PermissionResponse) -> Unit>()

    /**
     * Expiry hooks for permission cards whose request was resolved on the backend
     * without a user decision (timeout, cancel): disable the buttons, no decision
     * bubble. EDT-confined.
     */
    private val pendingPermissionExpiries = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()

    override fun setCurrentModel(modelId: String) {
        updateMetaLabel(modelId.substringAfterLast('/').substringAfterLast(':'))
    }

    override fun setCurrentProfile(profileId: String) {
        // Profile is displayed in ProcessingTimerPanel — not duplicated here
    }

    override fun setCurrentAgent(
        agentName: String,
        profileId: String,
        clientType: String
    ) {
        currentAgentClientType = clientType
        currentAgentProfileId = profileId
        val (accent, colorIndex) = resolveAgentAccent(clientType, profileId)
        currentAgentAccent = accent
        // Track the SA_COLORS index so sub-agent color allocation can skip this slot.
        currentAgentColorIndex = colorIndex

        val display = buildString {
            append(agentName)
            if (clientType.isNotEmpty()) append(" · $clientType")
        }
        updateMetaLabel(display)
    }

    private fun updateMetaLabel(text: String) {
        if (text.isEmpty()) return
        val label = currentModelLabel
        if (label != null) {
            label.text = "$text"
        } else {
            val newLabel = JBLabel("$text").apply {
                foreground = UIUtil.getContextHelpForeground()
                applyChatFont(-1, Font.ITALIC)
                border = JBUI.Borders.empty(1, 0, 2, 0)
                alignmentX = Component.LEFT_ALIGNMENT
            }
            currentModelLabel = newLabel
            addRow(newLabel)
        }
    }

    override fun addImageThumbnails(images: List<ChatPanelApi.ImageAttachment>) {
        val panel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), JBUI.scale(2))).apply {
            isOpaque = false
        }
        addRow(panel)
        ApplicationManager.getApplication().executeOnPooledThread {
            val labels = images.map { img ->
                try {
                    val bytes = java.util.Base64.getDecoder().decode(img.base64Data)
                    val icon = scaledThumbnail(bytes, JBUI.scale(160))
                    JLabel(icon).apply { toolTipText = img.name }
                } catch (_: Exception) {
                    JBLabel("\uD83D\uDDBC ${img.name}").apply { applyChatFont(-1) }
                }
            }
            SwingUtilities.invokeLater {
                labels.forEach { panel.add(it) }
                panel.revalidate()
                panel.repaint()
            }
        }
    }

    private fun scaledThumbnail(bytes: ByteArray, maxSize: Int): ImageIcon {
        val original = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
            ?: return ImageIcon()
        val scale = maxSize.toDouble() / maxOf(original.width, original.height).coerceAtLeast(1)
        if (scale >= 1.0) return ImageIcon(original)
        val w = (original.width * scale).toInt()
        val h = (original.height * scale).toInt()
        val scaled = original.getScaledInstance(w, h, Image.SCALE_SMOOTH)
        return ImageIcon(scaled)
    }

    override fun dispose() {
        instances.remove(project, this)
        ToolCallTracker.getInstance(project).removeListener(trackerListener)
        McpPauseService.getInstance(project).removeListener(pauseListener)
        allMarkdownPanes.forEach { it.dispose() }
        currentTurn?.thinkingChip?.setActive(false)
        if (spinTimer.isRunning) spinTimer.stop()
        if (autoScrollSafetyTimer.isRunning) autoScrollSafetyTimer.stop()
        workingTimer.stop()
        Disposer.dispose(schemeDisposable)
    }

    private fun copyToClipboard(text: String) {
        val selection = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
    }

    /**
     * Walks [contentPanel]'s component tree and updates the font on every [JComponent]
     * that was tagged with [CHAT_FONT_DELTA] via [applyChatFont]. Called when the IDE
     * editor font size changes (Alt+Shift+. / Alt+Shift+,).
     */
    private fun updateAllChatFonts() {
        updateChatFonts(contentPanel)
        allMarkdownPanes.forEach { it.onFontSizeChanged() }
        contentPanel.revalidate()
        contentPanel.repaint()
    }

    private fun updateChatFonts(container: Container) {
        for (child in container.components) {
            if (child is JComponent) {
                val delta = child.getClientProperty(CHAT_FONT_DELTA) as? Int
                if (delta != null) {
                    val style = (child.getClientProperty(CHAT_FONT_STYLE) as? Int) ?: Font.PLAIN
                    child.font = chatFont(delta, style)
                }
            }
            if (child is Container) updateChatFonts(child)
        }
    }

    // ── History restore ────────────────────────────────────────────

    /** Replays a batch of [EntryData] items into the Swing panel for conversation restoration. */
    fun appendEntries(entries: List<EntryData>, @Suppress("UNUSED_PARAMETER") totalPromptCount: Int = -1) {
        if (entries.isEmpty()) return
        replayEntries(entries)
    }

    /**
     * Inserts older history above the rows already shown, below "Load more". A reply may be streaming meanwhile,
     * so its turn, its working time and the last timestamp shown are set aside and restored afterwards.
     */
    fun prependEntries(entries: List<EntryData>) {
        if (entries.isEmpty()) return
        val firstShown = loadMoreContainer?.let { contentPanel.getComponentZOrder(it) + 1 } ?: 0
        val liveTurn = currentTurn
        val liveToolJustCompleted = toolJustCompleted
        val liveTimestampMinute = lastShownTimestampMinute
        val liveWorkingStartMs = workingStartMs
        val savedAutoScroll = autoScrollEnabled
        placeholderLabel?.let { contentPanel.remove(it); placeholderLabel = null }
        prependAnchor = if (firstShown < contentPanel.componentCount) contentPanel.getComponent(firstShown) else null
        currentTurn = null
        toolJustCompleted = false
        lastShownTimestampMinute = ""
        autoScrollEnabled = false
        try {
            replayEntries(entries)
        } finally {
            prependAnchor = null
            currentTurn = liveTurn
            toolJustCompleted = liveToolJustCompleted
            lastShownTimestampMinute = liveTimestampMinute
            workingStartMs = liveWorkingStartMs
            autoScrollEnabled = savedAutoScroll
        }
    }

    private var loadMoreContainer: JPanel? = null

    /** While older history is prepended, [addRow] inserts above this row, the first one shown before. */
    private var prependAnchor: Component? = null

    fun showLoadMore(deferredCount: Int) {
        hideLoadMore()
        val btn = JButton("▲ Load $deferredCount more messages").apply {
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            applyChatFont(-1)
            addActionListener { onLoadMoreRequested?.invoke() }
        }
        val container = rowContainer(btn)
        contentPanel.add(container, 0)
        loadMoreContainer = container
        contentPanel.revalidate()
        contentPanel.repaint()
    }

    fun hideLoadMore() {
        loadMoreContainer?.let { contentPanel.remove(it) }
        loadMoreContainer = null
        contentPanel.revalidate()
        contentPanel.repaint()
    }

    /** Replays [EntryData] items into the panel through the ChatPanelApi methods; [addRow] decides where rows go. */
    private fun replayEntries(entries: List<EntryData>) {
        isReplaying = true

        for (entry in entries) {
            overrideTimestamp = entry.timestamp.ifEmpty { null }
            when (entry) {
                is EntryData.Prompt -> addPromptRow(entry.text, entry.entryId)

                is EntryData.Text -> {
                    appendText(entry.raw)
                }

                is EntryData.Thinking -> {
                    appendThinkingText(entry.raw)
                    collapseThinking()
                    // Reset chip reference so the next thinking entry creates a fresh chip
                    currentTurn?.thinkingChip = null
                    currentTurn?.thinkingPane = null
                }

                is EntryData.ToolCall -> {
                    val status = entry.status ?: "complete"
                    addToolCallEntry(entry.entryId, entry.title, entry.arguments, entry.kind, entry.pluginTool != null)
                    updateToolCall(
                        entry.entryId, status, ChatPanelApi.ToolCallUpdate(
                            details = entry.result,
                            autoDenied = entry.autoDenied,
                            denialReason = entry.denialReason,
                        )
                    )
                }

                is EntryData.SubAgent -> {
                    val status = entry.status ?: "complete"
                    addSubAgentEntry(entry.entryId, entry.agentType, entry.description, entry.prompt)
                    updateSubAgentResult(entry.entryId, status, entry.result, entry.description)
                    setSubAgentTranscript(entry.entryId, entry.children)
                }

                is EntryData.TurnStats -> {
                    // The turn ended here, as finishResponse() ends it live: what the agent sent after it
                    // (a background sub-agent's report) starts its own section instead of joining the
                    // turn's last bubble.
                    finalizeTurn()
                    emitTurnStats(
                        TurnStatsData(
                            durationMs = entry.durationMs,
                            inputTokens = entry.inputTokens.toInt(),
                            outputTokens = entry.outputTokens.toInt(),
                            costUsd = entry.costUsd,
                            toolCallCount = entry.toolCallCount,
                            linesAdded = entry.linesAdded,
                            linesRemoved = entry.linesRemoved,
                            model = entry.model,
                            multiplier = entry.multiplier,
                            contextUsed = entry.contextUsed,
                            contextSize = entry.contextSize,
                        )
                    )
                }

                is EntryData.SessionSeparator -> addSessionSeparator(entry.timestamp, entry.agent)
                is EntryData.ContextFiles -> addContextFilesEntry(entry.files.map { it.name to it.path })
                is EntryData.Status -> addInfoEntry("${entry.icon} ${entry.message}")
                is EntryData.Nudge -> if (entry.sent) addNudgeEntry(entry.id, entry.text, entry.source)
            }
        }
        overrideTimestamp = null
        finalizeTurn()
        isReplaying = false

        contentPanel.revalidate()
        contentPanel.repaint()
    }

    private fun addPromptRow(text: String, entryId: String = java.util.UUID.randomUUID().toString()): String {
        finalizeTurn()
        val pane = createMarkdownPane(text)
        val (row, bubble) = createMessageRow(
            pane,
            userBg(),
            explicitBorder = userBorder(),
            rightAligned = true
        ) { bubbleRow ->
            bubbleRow.addHoverButton(AllIcons.Actions.Copy, "Copy") { copyToClipboard(pane.getRawText()) }
        }
        trackUserBubble(bubble)
        promptRail.addPrompt(entryId, addRow(row), text)
        showWorkingIndicator()
        return entryId
    }

    companion object {
        private val LOG = Logger.getInstance(NativeChatPanel::class.java)
        private const val BUTTON_LABEL_MAX_CHARS = 40
        private const val QUEUED_TEXT_KEY = "queuedText"
        private const val ROW_SPACING = 8

        /** Component name of the state icon in a nested session's header, so it can be told apart from the gauge. */
        const val NESTED_STATUS_NAME = "agentbridge.nestedSession.status"

        /** Component name of the context gauge in a nested session's header. */
        const val NESTED_GAUGE_NAME = "agentbridge.nestedSession.contextGauge"

        /**
         * Project-level preference key controlling whether thinking (reasoning) content
         * is rendered in the chat. The entry store still records thinking in the DB either
         * way, so nothing is lost when the display is off; toggling back on shows it again
         * after a history reload.
         */
        const val PREF_SHOW_THINKING = "agentbridge.chat.showThinking"

        /** Project preference behind [subAgentSectionsVisible]. */
        const val PREF_SHOW_SUB_AGENTS = "agentbridge.chat.showSubAgents"

        private const val CONTENT_INSET_V = 8
        private const val CONTENT_INSET_H = 10

        private fun contentBorder(railShown: Boolean) =
            JBUI.Borders.empty(CONTENT_INSET_V, CONTENT_INSET_H, CONTENT_INSET_V, if (railShown) 0 else CONTENT_INSET_H)

        /** Project preference behind [promptRailEnabled]. */
        const val PREF_SHOW_PROMPT_RAIL = "agentbridge.chat.showPromptRail"

        /** The "+Ns" extension buttons offered while the sleep tool is running. */
        private val SLEEP_EXTENSION_SECONDS = listOf(10, 30)

        /** Minimum upward pixel movement required to disable auto-scroll, guarding against sub-pixel layout rounding. */
        private const val SCROLL_DISABLE_THRESHOLD_PX = 10

        /** Active panels keyed by project — used by MCP tools to deliver in-chat requests. */
        private val instances = java.util.concurrent.ConcurrentHashMap<Project, NativeChatPanel>()

        fun getInstance(project: Project): NativeChatPanel? = instances[project]
    }
}
