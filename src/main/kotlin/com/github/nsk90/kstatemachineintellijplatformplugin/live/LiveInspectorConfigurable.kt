package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.MyBundle
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel

/** Settings | Tools | KStateMachine Live Inspector */
class LiveInspectorConfigurable : BoundConfigurable(MyBundle.message("live.settings.title")) {
    private val state get() = LiveInspectorSettings.getInstance().state

    override fun createPanel(): DialogPanel = panel {
        row {
            checkBox(MyBundle.message("live.settings.enabled"))
                .bindSelected(state::enabled)
                .comment(MyBundle.message("live.settings.enabled.comment"))
        }
        row(MyBundle.message("live.settings.port")) {
            intTextField(1..65535)
                .bindIntText(state::port)
                .comment(MyBundle.message("live.settings.port.comment"))
        }
        row(MyBundle.message("live.settings.maxActions")) {
            intTextField(100..1_000_000).bindIntText(state::maxActions)
        }
        row(MyBundle.message("live.settings.maxEndedMachines")) {
            intTextField(0..10_000)
                .bindIntText(state::maxEndedMachines)
                .comment(MyBundle.message("live.settings.maxEndedMachines.comment"))
        }
    }

    override fun apply() {
        val before = Triple(state.enabled, state.port, state.maxActions)
        super.apply()
        if (before.first != state.enabled || before.second != state.port) LiveInspectorService.getInstance().restart()
    }
}
