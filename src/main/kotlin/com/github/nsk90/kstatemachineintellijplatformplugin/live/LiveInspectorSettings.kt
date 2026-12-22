package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import com.intellij.openapi.components.*
import ru.nsk.kstatemachine.trace.format.LiveProtocol

/** Settings of the live inspector server, for the whole IDE */
@Service(Service.Level.APP)
@State(name = "KStateMachineLiveInspector", storages = [Storage("kstatemachine.xml")])
class LiveInspectorSettings : SimplePersistentStateComponent<LiveInspectorSettings.SettingsState>(SettingsState()) {
    class SettingsState : BaseState() {
        /** Start the server when the IDE opens a project */
        var enabled by property(true)
        var port by property(LiveProtocol.DEFAULT_PORT)

        /** Log entries kept per machine */
        var maxActions by property(SessionRegistry.DEFAULT_MAX_ACTIONS)
    }

    companion object {
        fun getInstance(): LiveInspectorSettings = service()
    }
}
