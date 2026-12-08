package dev.dshstudio.jetbrains.ui

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefClient
import com.intellij.ui.jcef.JBCefCookie
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.DshScope
import dev.dshstudio.jetbrains.bridge.DshBridge
import dev.dshstudio.jetbrains.bridge.DshBridgeError
import dev.dshstudio.jetbrains.engine.DshCookie
import dev.dshstudio.jetbrains.host.DshHostHandlers
import dev.dshstudio.jetbrains.log.DshLogLevel
import dev.dshstudio.jetbrains.log.DshLogService
import dev.dshstudio.jetbrains.session.DshFailure
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.session.DshState
import dev.dshstudio.jetbrains.settings.DshSettings
import org.cef.CefSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingConstants
import javax.swing.Timer

/**
 * Editor-tab panel: toolbar on top, CardLayout in the center. The JCEF browser is
 * created lazily and outlives tab close; closing a tab only detaches the panel.
 */
class DshPanel(
    private val project: Project,
    private val session: DshSessionService,
) : JPanel(BorderLayout()), Disposable {

    private val log = project.service<DshLogService>()
    private val cards = CardLayout()
    private val cardHost = JPanel(cards)
    private val stateCard = JPanel(BorderLayout())
    private val browserCard = JPanel(BorderLayout())

    private val toolbarButtons = LinkedHashMap<String, JButton>()
    private val badge = JBLabel()

    private var browser: JBCefBrowser? = null
    private var bridge: DshBridge? = null
    private var loadHandler: CefLoadHandlerAdapter? = null
    private var displayHandler: CefDisplayHandlerAdapter? = null
    private var pageLoadTimer: Timer? = null
    private var helloTimer: Timer? = null
    private var revision = 0
    private var cookieRetries = 0
    private var cookieStoreReady = false
    private var jcefUnavailable = false
    private var pageStarted = false
    private var disposed = false

    private val sessionListener: () -> Unit = { render() }
    private val settingsListener: () -> Unit = { render() }

    init {
        border = JBUI.Borders.empty(2)
        add(buildToolbar(), BorderLayout.NORTH)

        stateCard.isOpaque = false
        browserCard.layout = BorderLayout()
        cardHost.add(stateCard, CARD_STATE)
        cardHost.add(browserCard, CARD_BROWSER)
        add(cardHost, BorderLayout.CENTER)

        session.addListener(sessionListener)
        DshSettings.getInstance().addListener(settingsListener)
        render()
    }

    override fun getMinimumSize(): Dimension = JBUI.size(220, 120)

    fun hasPageStarted(): Boolean = pageStarted

    fun focusTarget(): JComponent = browser?.component ?: this

    fun onSessionReady(reload: Boolean) {
        if (disposed) return
        // The attach path may load once and session-ready may arrive again; never load twice.
        if (!reload && pageStarted) {
            render()
            return
        }
        if (!ensureBrowser()) {
            render()
            return
        }
        val port = session.port
        val tokenUrl = session.tokenUrl
        if (port <= 0 || tokenUrl.isEmpty()) {
            render()
            return
        }
        pageStarted = true
        revision += 1
        val currentRevision = revision
        log.append(DshLogLevel.INFO, DshScope.HOST, "[host] load page port=" + port + " reload=" + reload)
        ApplicationManager.getApplication().executeOnPooledThread {
            val cookie = try {
                val value = DshCookie.exchange(tokenUrl, log)
                log.append(DshLogLevel.INFO, DshScope.HOST, "[host] cookie exchanged name=" + value.name)
                value
            } catch (error: Throwable) {
                log.append(DshLogLevel.WARN, DshScope.HOST, "[host] cookie exchange failed: " + error)
                ApplicationManager.getApplication().invokeLater {
                    if (!disposed) session.onPageLoadFailed("cookie exchange failed: " + error.message)
                }
                return@executeOnPooledThread
            }
            ApplicationManager.getApplication().invokeLater {
                if (disposed || currentRevision != revision) {
                    log.append(DshLogLevel.DEBUG, DshScope.HOST, "[host] stale cookie revision, skip load")
                    return@invokeLater
                }
                writeCookieThenLoad(port, cookie, reload)
            }
        }
    }

    fun callPage(method: String, params: JsonObject, timeoutMs: Long): CompletableFuture<JsonObject> {
        val active = bridge
        if (disposed || active == null) {
            val future = CompletableFuture<JsonObject>()
            future.completeExceptionally(DshBridgeError("E_BRIDGE_CLOSED", "the panel was released"))
            return future
        }
        return active.callPage(method, params, timeoutMs)
    }

    /** Releases the bridge before the browser. */
    fun releasePage() {
        pageStarted = false
        pageLoadTimer?.stop()
        helloTimer?.stop()
        bridge?.dispose()
        bridge = null
        loadHandler?.let { handler ->
            browser?.let { runCatching { it.jbCefClient.removeLoadHandler(handler, it.cefBrowser) } }
        }
        loadHandler = null
        displayHandler?.let { handler ->
            browser?.let { runCatching { it.jbCefClient.removeDisplayHandler(handler, it.cefBrowser) } }
        }
        displayHandler = null
        browser?.let {
            browserCard.remove(it.component)
            runCatching { it.dispose() }
        }
        browser = null
        cookieStoreReady = false
        render()
    }

    fun reloadPage() {
        if (disposed) return
        onSessionReady(reload = true)
    }


    private fun buildToolbar(): JPanel {
        val bar = JPanel(BorderLayout())

        val left = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0))
        left.isOpaque = false

        badge.border = JBUI.Borders.empty(0, 6)
        badge.cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        badge.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = runAction("Dsh.OpenPanel")
        })
        left.add(badge)
        addToolbarButton(left, "panel.button.start", AllIcons.Actions.Execute, "Dsh.Start")
        addToolbarButton(left, "panel.button.reload", AllIcons.Actions.Refresh, "Dsh.Reload")
        addToolbarButton(left, "panel.button.external", AllIcons.General.Web, "Dsh.OpenExternal")

        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0))
        right.isOpaque = false
        addToolbarButton(right, "panel.button.restart", AllIcons.Actions.Restart, "Dsh.Restart")
        addToolbarButton(right, "panel.button.stop", AllIcons.Actions.Suspend, "Dsh.Stop")
        addToolbarButton(right, "panel.button.logs", AllIcons.Debugger.Console, "Dsh.ShowLogs")

        bar.add(left, BorderLayout.WEST)
        bar.add(right, BorderLayout.EAST)
        return bar
    }

    private fun addToolbarButton(host: JPanel, key: String, icon: Icon?, actionId: String) {
        val label = DshMessages.get(key)
        val button = JButton(icon)
        button.isFocusable = false
        button.margin = JBUI.insets(2, 4)
        button.toolTipText = label
        button.accessibleContext.accessibleName = label
        button.addActionListener { runAction(actionId) }
        host.add(button)
        toolbarButtons[actionId] = button
    }

    private fun runAction(actionId: String) {
        if (disposed) return
        val action = ActionManager.getInstance().getAction(actionId)
        log.append(
            DshLogLevel.DEBUG,
            DshScope.HOST,
            "[host] panel action=" + actionId + " found=" + (action != null),
        )
        if (action == null) return
        // Public execution path: the event context is derived from the panel, which lives in the
        // project frame, so actions still see CommonDataKeys.PROJECT. Hand-building a DataContext
        // would override its internal getData(String) and fail the Marketplace verifier.
        ActionManager.getInstance().tryToExecute(action, null, this, "DshPanel", true)
    }


    private fun render() {
        if (disposed) return
        val state = session.state
        updateBadge(state)
        updateToolbar(state)
        if (state == DshState.READY && browser != null && !jcefUnavailable) {
            cards.show(cardHost, CARD_BROWSER)
            return
        }
        renderStateCard(state)
        cards.show(cardHost, CARD_STATE)
    }

    private fun updateBadge(state: DshState) {
        val badgeText = when (state) {
            DshState.IDLE -> DshMessages.get("badge.idle")
            DshState.STARTING -> DshMessages.get("badge.starting")
            DshState.READY -> DshMessages.get("badge.ready")
            DshState.FAILED -> DshMessages.get("badge.failed")
            DshState.STOPPING -> DshMessages.get("badge.stopping")
        }
        // The shared-engine marker is deliberately not appended here: the panel title row keeps a
        // single status word, and the status bar widget still reports the shared engine.
        val suffix =
            if (state == DshState.READY && !session.pageAnnounced) {
                " · " + DshMessages.get("badge.unresponsive")
            } else {
                ""
            }
        badge.text = badgeText + suffix
        badge.toolTipText = "DSH · " + badgeText
        badge.icon = iconFor(state)
    }

    private fun iconFor(state: DshState): Icon = when (state) {
        DshState.STARTING, DshState.STOPPING -> AllIcons.Actions.Refresh
        DshState.READY -> AllIcons.General.InspectionsOK
        DshState.FAILED -> AllIcons.General.Error
        DshState.IDLE -> AllIcons.General.Warning
    }

    private fun updateToolbar(state: DshState) {
        val visible = when (state) {
            DshState.IDLE -> setOf("Dsh.Start", "Dsh.ShowLogs")
            DshState.STARTING -> setOf("Dsh.Stop", "Dsh.ShowLogs")
            DshState.READY -> setOf(
                "Dsh.Reload", "Dsh.Restart", "Dsh.Stop", "Dsh.OpenExternal", "Dsh.ShowLogs",
            )
            DshState.FAILED -> if (session.isUnconfigured) {
                setOf("Dsh.ShowLogs", "Dsh.Diagnose")
            } else {
                setOf("Dsh.Restart", "Dsh.OpenExternal", "Dsh.ShowLogs", "Dsh.Diagnose")
            }
            DshState.STOPPING -> setOf("Dsh.Stop", "Dsh.ShowLogs")
        }
        toolbarButtons.forEach { (actionId, button) ->
            button.isVisible = actionId in visible
            button.isEnabled = !(actionId == "Dsh.Stop" && state == DshState.STOPPING)
        }
    }

    private fun renderStateCard(state: DshState) {
        stateCard.removeAll()
        val content = JPanel()
        content.layout = BoxLayout(content, BoxLayout.Y_AXIS)
        content.isOpaque = false
        content.border = JBUI.Borders.empty(16)

        when {
            session.isUnconfigured -> buildUnconfigured(content)
            state == DshState.FAILED -> buildFailure(content, session.failure)
            state == DshState.STARTING -> {
                content.add(textBlock(DshMessages.get("panel.starting"), 340, bold = true))
                content.add(Box.createVerticalStrut(6))
                content.add(textBlock(DshMessages.get("panel.starting.slow"), 340))
                content.add(Box.createVerticalStrut(14))
                content.add(buttonsRow(listOf("panel.button.logs" to "Dsh.ShowLogs")))
            }
            state == DshState.STOPPING -> {
                content.add(textBlock(DshMessages.get("panel.stopping"), 340, bold = true))
            }
            state == DshState.READY -> {
                content.add(textBlock(DshMessages.get("panel.note.connecting"), 340, bold = true))
                if (!session.pageAnnounced) {
                    content.add(Box.createVerticalStrut(6))
                    content.add(textBlock(DshMessages.get("panel.note.nopage"), 340))
                }
                content.add(Box.createVerticalStrut(14))
                content.add(buttonsRow(listOf("panel.button.logs" to "Dsh.ShowLogs")))
            }
            else -> {
                content.add(textBlock(DshMessages.get("panel.idle"), 340, bold = true))
                content.add(Box.createVerticalStrut(14))
                content.add(
                    buttonsRow(
                        listOf(
                            "panel.button.start" to "Dsh.Start",
                            "panel.button.logs" to "Dsh.ShowLogs",
                        ),
                    ),
                )
            }
        }

        val wrapper = JPanel(GridBagLayout())
        wrapper.isOpaque = false
        wrapper.add(
            content,
            GridBagConstraints().apply {
                gridx = 0
                gridy = 0
                weightx = 1.0
                weighty = 1.0
                fill = GridBagConstraints.BOTH
            },
        )
        stateCard.add(wrapper, BorderLayout.CENTER)
        stateCard.revalidate()
        stateCard.repaint()
    }

    private fun buildUnconfigured(content: JPanel) {
        content.add(textBlock(DshMessages.get("panel.unconfigured"), 340, bold = true))
        content.add(Box.createVerticalStrut(10))
        val failure = session.failure
        val nodeMissing = failure?.code == "E_NODE_MISSING" || failure?.code == "E_NODE_TOO_OLD"
        val engineMissing = failure?.code == "E_ENGINE_MISSING" || failure?.code == "E_ENGINE_UNSUPPORTED"

        val nodeStatus = if (failure?.code == "E_NODE_TOO_OLD") "panel.unconfigured.tooOld" else null
        content.add(
            rowLine(
                "panel.unconfigured.node",
                nodeMissing,
                showButton = nodeMissing,
                key = "panel.button.nodeSite",
                actionId = "Dsh.OpenNodeSite",
                statusKey = nodeStatus,
            ),
        )
        if (!nodeMissing) {
            content.add(
                rowLine(
                    "panel.unconfigured.engine",
                    engineMissing,
                    showButton = engineMissing,
                    key = "panel.button.copyCommand",
                    actionId = "Dsh.CopyInstallCommand",
                    statusKey = if (failure?.code == "E_ENGINE_UNSUPPORTED") "panel.unconfigured.unsupported" else null,
                ),
            )
        }
        content.add(Box.createVerticalStrut(6))
        content.add(rowLine("panel.unconfigured.advanced", false, showButton = true, key = "panel.button.settings", actionId = "Dsh.OpenSettings"))
        failure?.let {
            content.add(Box.createVerticalStrut(8))
            content.add(textBlock(DshMessages.get(it.summaryKey, *it.args.toTypedArray()), 320))
        }
        content.add(Box.createVerticalStrut(14))
        content.add(
            buttonsRow(
                listOf(
                    "panel.button.recheck" to "Dsh.Recheck",
                    "panel.button.logs" to "Dsh.ShowLogs",
                    "panel.button.diagnose" to "Dsh.Diagnose",
                ),
            ),
        )
    }

    private fun rowLine(
        labelKey: String,
        missing: Boolean,
        showButton: Boolean,
        key: String,
        actionId: String,
        statusKey: String? = null,
    ): JPanel {
        val row = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0))
        row.isOpaque = false
        row.alignmentX = Component.CENTER_ALIGNMENT
        val label = DshMessages.get(labelKey)
        val status = DshMessages.get(statusKey ?: if (missing) "panel.unconfigured.notFound" else "panel.unconfigured.ready")
        row.add(JBLabel(label + "  " + status))
        if (showButton) {
            val button = JButton(DshMessages.get(key))
            button.isFocusable = false
            button.margin = JBUI.insets(1, 8)
            button.addActionListener { runAction(actionId) }
            row.add(button)
        }
        return row
    }

    private fun buildFailure(content: JPanel, failure: DshFailure?) {
        if (failure == null) {
            content.add(textBlock(DshMessages.get("failure.internal"), 340, bold = true))
            return
        }
        content.add(textBlock(DshMessages.get(failure.summaryKey, *failure.args.toTypedArray()), 340, bold = true))
        if (failure.detail.isNotBlank()) {
            content.add(Box.createVerticalStrut(8))
            content.add(textBlock(DshMessages.get("failure.detail"), 340))
            content.add(Box.createVerticalStrut(4))
            content.add(detailBlock(failure.detail))
        }
        content.add(Box.createVerticalStrut(14))
        val buttons = mutableListOf("panel.button.restart" to "Dsh.Restart")
        if (failure.code == "E_PAGE_LOAD" || failure.code == "E_BAD_TOKEN" || failure.code == "E_TAKEOVER") {
            buttons.add("panel.button.external" to "Dsh.OpenExternal")
        }
        buttons.add("panel.button.diagnose" to "Dsh.Diagnose")
        buttons.add("panel.button.logs" to "Dsh.ShowLogs")
        content.add(buttonsRow(buttons))
    }

    private fun buttonsRow(buttons: List<Pair<String, String>>): JPanel {
        val row = JPanel(FlowLayout(FlowLayout.CENTER, 6, 0))
        row.isOpaque = false
        buttons.forEach { (key, actionId) ->
            val button = JButton(DshMessages.get(key))
            button.isFocusable = false
            button.margin = JBUI.insets(2, 10)
            button.addActionListener { runAction(actionId) }
            row.add(button)
        }
        return row
    }

    private fun textBlock(text: String, maxWidth: Int, bold: Boolean = false): JLabel {
        val label = JLabel(
            "<html><body><div style='text-align:center; width:" + maxWidth + "px;'>" + escapeHtml(text) + "</div></body></html>",
        )
        label.horizontalAlignment = SwingConstants.CENTER
        label.alignmentX = Component.CENTER_ALIGNMENT
        if (bold) label.font = label.font.deriveFont(Font.BOLD)
        return label
    }

    private fun detailBlock(detail: String): JPanel {
        val area = JTextArea(detail)
        area.isEditable = false
        area.isOpaque = false
        area.lineWrap = true
        area.wrapStyleWord = true
        area.font = Font(Font.MONOSPACED, Font.PLAIN, UIUtil.getLabelFont().size - 1)
        area.foreground = UIUtil.getContextHelpForeground()
        area.background = UIUtil.getPanelBackground()
        val holder = JPanel(BorderLayout())
        holder.isOpaque = false
        holder.add(area, BorderLayout.CENTER)
        holder.maximumSize = JBUI.size(320, 120)
        holder.preferredSize = JBUI.size(320, 80)
        holder.border = BorderFactory.createEmptyBorder()
        return holder
    }


    private fun ensureBrowser(): Boolean {
        if (browser != null) return true
        if (!JBCefApp.isSupported()) {
            jcefUnavailable = true
            log.append(DshLogLevel.WARN, DshScope.PAGE, "[page] JCEF is not supported in this IDE")
            return false
        }
        // JS query slots are preallocated when the browser is created; set the pool size first.
        val client = JBCefApp.getInstance().createClient()
        client.setProperty(JBCefClient.Properties.JS_QUERY_POOL_SIZE, 5)
        val created = JBCefBrowser.create(
            JBCefBrowser.createBuilder()
                .setClient(client)
                .setCreateImmediately(true)
                .setEnableOpenDevToolsMenuItem(true),
        )
        browser = created
        bridge = DshBridge(
            browser = created,
            project = project,
            log = log,
            onHello = { capabilities -> session.onPageHello(capabilities) },
            handlers = DshHostHandlers(project).handlers(),
        )
        val handler = object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(cefBrowser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                if (frame == null || !frame.isMain) return
                // onLoadEnd runs off the EDT; schedule page work on the EDT.
                ApplicationManager.getApplication().invokeLater { onMainFrameLoaded(httpStatusCode) }
            }

            override fun onLoadError(
                cefBrowser: CefBrowser?,
                frame: CefFrame?,
                errorCode: CefLoadHandler.ErrorCode?,
                errorText: String?,
                failedUrl: String?,
            ) {
                if (frame == null || !frame.isMain) return
                ApplicationManager.getApplication().invokeLater {
                    log.append(
                        DshLogLevel.WARN,
                        DshScope.PAGE,
                        "[page] load error " + errorCode + " " + errorText + " url=" + (failedUrl ?: ""),
                    )
                    session.onPageLoadFailed("load error " + errorCode + ": " + (errorText ?: ""))
                }
            }
        }
        loadHandler = handler
        created.jbCefClient.addLoadHandler(handler, created.cefBrowser)

        val display = object : CefDisplayHandlerAdapter() {
            override fun onConsoleMessage(
                cefBrowser: CefBrowser?,
                level: CefSettings.LogSeverity?,
                message: String?,
                source: String?,
                line: Int,
            ): Boolean {
                if (message == null) return false
                val text = message.take(1000)
                log.append(
                    if (level == CefSettings.LogSeverity.LOGSEVERITY_ERROR) DshLogLevel.WARN else DshLogLevel.INFO,
                    DshScope.PAGE,
                    "[page:console] " + text,
                )
                return false
            }
        }
        displayHandler = display
        created.jbCefClient.addDisplayHandler(display, created.cefBrowser)

        browserCard.removeAll()
        browserCard.add(created.component, BorderLayout.CENTER)
        browserCard.revalidate()
        log.append(DshLogLevel.INFO, DshScope.PAGE, "[page] JCEF browser created")
        return true
    }

    /**
     * The cookie manager is EDT-only and usable only once JCEF has started; polling
     * `JBCefApp.isStarted()` avoids "cef_server not established" errors.
     */
    private fun writeCookieThenLoad(port: Int, cookie: DshCookie.Value, reload: Boolean) {
        waitForCef(port, cookie, reload, 0)
    }

    private fun waitForCef(port: Int, cookie: DshCookie.Value, reload: Boolean, attempt: Int) {
        if (disposed) return
        if (!JBCefApp.isStarted() && attempt < 150) {
            Timer(100) {
                if (!disposed) waitForCef(port, cookie, reload, attempt + 1)
            }.apply { isRepeats = false; start() }
            return
        }
        if (!JBCefApp.isStarted()) {
            log.append(DshLogLevel.WARN, DshScope.PAGE, "[page] JCEF did not start within 15s, write the cookie anyway")
        }
        val url = "http://127.0.0.1:" + port + "/"
        val cookieValue = JBCefCookie(cookie.name, cookie.value, "127.0.0.1", "/", false, true)
        // Delete cookies only after a successful write; the cookie store may not be ready on first load.
        if (cookieStoreReady) {
            browser?.getJBCefCookieManager()?.let { manager ->
                runCatching { manager.deleteCookies(true) }
                    .onFailure { log.append(DshLogLevel.DEBUG, DshScope.HOST, "[host] deleteCookies skipped: " + it.message) }
            }
        }
        writeCookieAttempt(url, cookieValue, reload, 0)
    }

    private fun writeCookieAttempt(url: String, cookieValue: JBCefCookie, reload: Boolean, attempt: Int) {
        if (disposed) return
        val manager = browser?.getJBCefCookieManager() ?: return
        val written = runCatching { manager.cefCookieManager.setCookie(url, cookieValue.cefCookie) }
            .onFailure {
                log.append(
                    DshLogLevel.WARN,
                    DshScope.HOST,
                    "[host] setCookie threw (attempt " + attempt + "): " + it.javaClass.simpleName + ": " + it.message,
                )
            }
            .getOrDefault(false)
        if (written) cookieStoreReady = true
        // Windows cold start can reject setCookie until the cookie store is ready; retry for up to 10s.
        if (written || attempt >= 49) {
            log.append(DshLogLevel.INFO, DshScope.HOST, "[host] cookie written=" + written + " for " + url)
            loadEnginePage(url, reload)
            return
        }
        Timer(200) {
            if (!disposed) writeCookieAttempt(url, cookieValue, reload, attempt + 1)
        }.apply { isRepeats = false; start() }
    }

    private fun loadEnginePage(url: String, reload: Boolean) {
        val active = browser ?: return
        val target = if (reload) url + "?r=" + System.nanoTime() else url
        pageLoadTimer?.stop()
        pageLoadTimer = Timer(DshConstants.PAGE_LOAD_TIMEOUT_MS.toInt()) {
            log.append(DshLogLevel.WARN, DshScope.PAGE, "[page] no main frame load within 20s")
            session.onPageLoadFailed("the document did not load within 20s")
        }.apply { isRepeats = false; start() }
        helloTimer?.stop()
        log.append(DshLogLevel.INFO, DshScope.HOST, "[host] loadURL " + target)
        active.loadURL(target)
    }

    private fun onMainFrameLoaded(httpStatusCode: Int) {
        if (disposed) return
        pageLoadTimer?.stop()
        // On 401/403, re-exchange the cookie after a growing delay so the document settles; at most five times.
        if ((httpStatusCode == 401 || httpStatusCode == 403) && cookieRetries < 5) {
            cookieRetries += 1
            log.append(DshLogLevel.WARN, DshScope.HOST, "[host] page answered " + httpStatusCode + ", exchange the cookie again")
            Timer(800 * cookieRetries) {
                if (!disposed) onSessionReady(reload = false)
            }.apply { isRepeats = false; start() }
            return
        }
        if (httpStatusCode in 200..299) cookieRetries = 0
        session.onPageLoaded()
        bridge?.resetPending("the page was reloaded")
        bridge?.installShim()
        log.append(DshLogLevel.INFO, DshScope.PAGE, "[page] main frame loaded status=" + httpStatusCode)
        helloTimer?.stop()
        helloTimer = Timer(DshConstants.HELLO_TIMEOUT_MS.toInt()) {
            if (!session.pageAnnounced) {
                log.append(
                    DshLogLevel.WARN,
                    DshScope.PAGE,
                    "[page] no hello within 15s: patch file, unpack dir and plugin id are in the log above",
                )
            }
        }.apply { isRepeats = false; start() }
        render()
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    override fun dispose() {
        disposed = true
        pageStarted = false
        session.removeListener(sessionListener)
        DshSettings.getInstance().removeListener(settingsListener)
        session.detachPanel(this)
        pageLoadTimer?.stop()
        helloTimer?.stop()
        bridge?.dispose()
        bridge = null
        browser?.let {
            browserCard.remove(it.component)
            runCatching { it.dispose() }
        }
        browser = null
    }

    private companion object {
        const val CARD_STATE = "state"
        const val CARD_BROWSER = "browser"
    }
}
