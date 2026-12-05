package dev.dshstudio.jetbrains.editor

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.util.IconLoader
import com.intellij.testFramework.LightVirtualFile
import dev.dshstudio.jetbrains.DshConstants
import dev.dshstudio.jetbrains.DshMessages
import javax.swing.Icon

/** Pseudo-file that gives the editor tab a stable identity; the page itself lives in JCEF. */
class DshPanelVirtualFile : LightVirtualFile(
    DshConstants.PANEL_FILE_NAME,
    DshPanelFileType,
    "",
) {
    override fun getPath(): String = DshConstants.PANEL_FILE_URL
}

/** File type for the tab: name, icon and binary semantics only. */
object DshPanelFileType : FileType {
    override fun getName(): String = DshMessages.get("panel.fileType.name")

    override fun getDescription(): String = DshMessages.get("panel.fileType.description")

    override fun getDefaultExtension(): String = DshConstants.PANEL_FILE_EXTENSION

    // Tab icon asset: 16x16 brand icon, with an @2x variant for HiDPI.
    override fun getIcon(): Icon = IconLoader.getIcon("/icons/dshPanel.png", DshPanelFileType::class.java)

    override fun isBinary(): Boolean = true
}
