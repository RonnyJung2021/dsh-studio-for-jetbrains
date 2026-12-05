package dev.dshstudio.jetbrains.editor

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.ui.JBUI
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.ui.DshPanel
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * Attaches the long-lived panel into this editor or shows the "panel is in
 * another split" placeholder; disposing detaches the panel without disposing JCEF.
 */
class DshPanelFileEditor(
    private val project: Project,
    private val file: DshPanelVirtualFile,
) : UserDataHolderBase(), FileEditor {

    private val host = project.service<DshPanelHost>()
    private val support = PropertyChangeSupport(this)
    private val cards = CardLayout()
    private val cardHost = JPanel(cards)
    private val panelSlot = JPanel(BorderLayout())
    private val placeholder = JPanel(BorderLayout())
    private val root = JPanel(BorderLayout())

    init {
        root.isOpaque = false
        cardHost.isOpaque = false
        panelSlot.isOpaque = false
        placeholder.isOpaque = false

        placeholder.add(buildPlaceholder(), BorderLayout.CENTER)
        cardHost.add(panelSlot, CARD_PANEL)
        cardHost.add(placeholder, CARD_PLACEHOLDER)
        cards.show(cardHost, CARD_PLACEHOLDER)
        root.add(cardHost, BorderLayout.CENTER)
    }

    override fun getComponent(): JComponent = root

    override fun getPreferredFocusedComponent(): JComponent = host.focusTarget(this) ?: root

    override fun getName(): String = DshMessages.get("panel.title")

    override fun getFile(): VirtualFile = file

    override fun getState(level: FileEditorStateLevel): FileEditorState = FileEditorState.INSTANCE

    override fun setState(state: FileEditorState) = Unit

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = file.isValid && !project.isDisposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {
        support.addPropertyChangeListener(listener)
    }

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {
        support.removePropertyChangeListener(listener)
    }

    override fun selectNotify() {
        host.showIn(this)
    }

    override fun dispose() {
        if (!project.isDisposed) host.detach(this)
    }

    fun attachPanel(panel: DshPanel) {
        panelSlot.removeAll()
        panelSlot.add(panel, BorderLayout.CENTER)
        cards.show(cardHost, CARD_PANEL)
        panelSlot.revalidate()
        panelSlot.repaint()
    }

    fun showPlaceholder() {
        panelSlot.removeAll()
        cards.show(cardHost, CARD_PLACEHOLDER)
        panelSlot.revalidate()
        panelSlot.repaint()
    }

    private fun buildPlaceholder(): JComponent {
        val label = JLabel(
            "<html><body style='text-align:center;'>" +
                escapeHtml(DshMessages.get("panel.split.placeholder")) +
                "</body></html>",
        )
        label.horizontalAlignment = JLabel.CENTER
        val wrapper = JPanel(GridBagLayout())
        wrapper.isOpaque = false
        wrapper.border = JBUI.Borders.empty(24)
        wrapper.add(
            label,
            GridBagConstraints().apply {
                gridx = 0
                gridy = 0
                weightx = 1.0
                weighty = 1.0
                fill = GridBagConstraints.BOTH
            },
        )
        return wrapper
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private companion object {
        const val CARD_PANEL = "panel"
        const val CARD_PLACEHOLDER = "placeholder"
    }
}
