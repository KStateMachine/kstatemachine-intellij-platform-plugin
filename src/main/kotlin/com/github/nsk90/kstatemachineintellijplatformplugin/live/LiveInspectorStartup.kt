package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** Starts the live trace server when the first project opens, so a running app can connect at any time */
class LiveInspectorStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        LiveInspectorService.getInstance().startIfEnabled()
    }
}
