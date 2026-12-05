package dev.dshstudio.jetbrains.settings

import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextBrowseFolderListener
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import dev.dshstudio.jetbrains.session.DshSessionService
import dev.dshstudio.jetbrains.telemetry.DshTelemetryContract
import dev.dshstudio.jetbrains.telemetry.DshTelemetryService
import java.awt.Dimension
import javax.swing.DefaultComboBoxModel
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel

/** Settings UI with path fields and option rows; paths are saved unchecked and validated at engine start. */
class DshSettingsConfigurable : SearchableConfigurable {

    private var built: JPanel? = null

    private val nodeField = TextFieldWithBrowseButton()
    private val entryField = TextFieldWithBrowseButton()
    private val homeField = TextFieldWithBrowseButton()
    private val logLevel = ComboBox<String>()
    private val confirmExternalUrl = JCheckBox()
    private val locale = ComboBox<String>()
    private val telemetryEnabled = JCheckBox()

    override fun getId(): String = DshConstants.SETTINGS_ID

    override fun getDisplayName(): String = DshMessages.get("settings.title")

    override fun createComponent(): JComponent {
        built?.let { return it }

        configurePathField(nodeField, FileChooserDescriptorFactory.createSingleFileDescriptor())
        configurePathField(entryField, FileChooserDescriptorFactory.createSingleFileDescriptor())
        configurePathField(homeField, FileChooserDescriptorFactory.createSingleFolderDescriptor())

        confirmExternalUrl.text = DshMessages.get("settings.confirmExternalUrl")
        telemetryEnabled.text = DshMessages.get("settings.telemetry.enabled")
        logLevel.model = DefaultComboBoxModel(
            DshSettings.LOG_LEVELS.map { DshMessages.get("settings.logLevel.$it") }.toTypedArray(),
        )
        locale.model = DefaultComboBoxModel(
            DshSettings.LOCALES.map { DshMessages.get("settings.locale.$it") }.toTypedArray(),
        )

        val panel = FormBuilder.createFormBuilder()
            .addLabeledComponent(labelFor("settings.nodePath"), nodeField)
            .addComponentToRightColumn(hintFor("settings.nodePath.hint"))
            .addLabeledComponent(labelFor("settings.dshEntry"), entryField)
            .addComponentToRightColumn(hintFor("settings.dshEntry.hint"))
            .addLabeledComponent(labelFor("settings.harnessHome"), homeField)
            .addComponentToRightColumn(hintFor("settings.harnessHome.hint"))
            .addVerticalGap(8)
            .addComponent(confirmExternalUrl)
            .addVerticalGap(8)
            .addComponent(telemetryEnabled)
            .addComponent(hintFor("settings.telemetry.hint"))
            .addComponent(disclosureArea())
            .addLabeledComponent(labelFor("settings.logLevel"), logLevel)
            .addLabeledComponent(labelFor("settings.locale"), locale)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        built = panel
        reset()
        return panel
    }

    override fun isModified(): Boolean {
        val settings = DshSettings.getInstance()
        return nodeField.text.trim() != settings.nodePath ||
            entryField.text.trim() != settings.dshEntry ||
            homeField.text.trim() != settings.harnessHome ||
            logLevel.selectedIndex != DshSettings.LOG_LEVELS.indexOf(settings.logLevel) ||
            confirmExternalUrl.isSelected != settings.confirmExternalUrl ||
            locale.selectedIndex != DshSettings.LOCALES.indexOf(settings.locale) ||
            telemetryEnabled.isSelected != settings.telemetryEnabled
    }

    override fun apply() {
        val settings = DshSettings.getInstance()
        settings.nodePath = nodeField.text.trim()
        settings.dshEntry = entryField.text.trim()
        settings.harnessHome = homeField.text.trim()
        settings.logLevel = DshSettings.LOG_LEVELS.getOrElse(logLevel.selectedIndex) { DshSettings.LOG_INFO }
        settings.confirmExternalUrl = confirmExternalUrl.isSelected
        settings.locale = DshSettings.LOCALES.getOrElse(locale.selectedIndex) { DshSettings.LOCALE_AUTO }
        settings.telemetryEnabled = telemetryEnabled.isSelected
        settings.fireChanged()
        // Clear cached engine discovery so the next start re-probes with the new paths.
        dev.dshstudio.jetbrains.engine.DshEngine.clearCache()

        // Notify sessions so panels repaint; a running engine is not restarted here.
        ProjectManager.getInstance().openProjects.forEach { project ->
            if (!project.isDisposed) project.service<DshSessionService>().onSettingsChanged()
        }
        ProjectManager.getInstance().openProjects.forEach { project ->
            if (!project.isDisposed) runCatching { project.service<DshTelemetryService>().onSettingsChanged() }
        }
    }

    override fun reset() {
        val settings = DshSettings.getInstance()
        nodeField.text = settings.nodePath
        entryField.text = settings.dshEntry
        homeField.text = settings.harnessHome
        confirmExternalUrl.isSelected = settings.confirmExternalUrl
        telemetryEnabled.isSelected = settings.telemetryEnabled
        logLevel.selectedIndex = maxOf(0, DshSettings.LOG_LEVELS.indexOf(settings.logLevel))
        locale.selectedIndex = maxOf(0, DshSettings.LOCALES.indexOf(settings.locale))
    }

    override fun disposeUIResources() {
        built = null
    }

    /** Disclosure text is generated from contract.json. */
    private fun disclosureArea(): JBScrollPane {
        val contract = DshTelemetryContract.fromStream(
            DshSettingsConfigurable::class.java.classLoader.getResourceAsStream(DshTelemetryContract.RESOURCE),
        )
        val text = contract?.disclosureText() ?: DshMessages.get("settings.telemetry.unavailable")
        val area = JBTextArea(text).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            rows = 7
            foreground = UIUtil.getContextHelpForeground()
            background = UIUtil.getPanelBackground()
            border = JBUI.Borders.empty(4)
        }
        return JBScrollPane(area).apply {
            preferredSize = Dimension(0, 132)
            maximumSize = Dimension(Int.MAX_VALUE, 132)
        }
    }

    private fun configurePathField(field: TextFieldWithBrowseButton, descriptor: FileChooserDescriptor) {
        field.addBrowseFolderListener(TextBrowseFolderListener(descriptor))
    }

    private fun labelFor(key: String): JBLabel = JBLabel(DshMessages.get(key))

    private fun hintFor(key: String): JBLabel = JBLabel(DshMessages.get(key)).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = font.deriveFont(font.size2D - 1f)
        border = JBUI.Borders.empty(2, 0, 6, 0)
    }
}
