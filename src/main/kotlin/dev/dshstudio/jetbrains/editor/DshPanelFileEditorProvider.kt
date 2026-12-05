package dev.dshstudio.jetbrains.editor

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import dev.dshstudio.jetbrains.DshConstants

/** Creates editors only for DshPanelVirtualFile; the default editor stays hidden. */
class DshPanelFileEditorProvider : FileEditorProvider, DumbAware {

    override fun accept(project: Project, file: VirtualFile): Boolean = file is DshPanelVirtualFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        DshPanelFileEditor(project, file as DshPanelVirtualFile)

    override fun getEditorTypeId(): String = DshConstants.PANEL_EDITOR_TYPE_ID

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}
