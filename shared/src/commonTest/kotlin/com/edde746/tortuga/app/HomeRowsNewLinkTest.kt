package com.edde746.tortuga.app

import com.edde746.tortuga.data.settings.HomeLayout
import com.edde746.tortuga.data.settings.ProfileSetting
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.presentation.addons.AddonsBody
import com.edde746.tortuga.presentation.addons.addonsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An addon that keeps its settings in its link has another link once reconfigured: Home's rows of it keep their places
 * and visibility, whichever of the two links is installed or removed first.
 */
class HomeRowsNewLinkTest {
    private val manifest = """{"id":"org.example.lists","version":"1.0.0","name":"Lists","types":["movie"],"resources":["catalog"],""" +
        """"catalogs":[{"type":"movie","id":"top","name":"Top"},{"type":"movie","id":"new","name":"New"}]}"""

    private fun link(settings: String) = "https://lists.example/$settings/manifest.json"

    private fun layout(settings: String) =
        HomeLayout(order = listOf("addon|${link(settings)}|movie|new", "addon|${link(settings)}|movie|top"), hidden = listOf("addon|${link(settings)}|movie|top"))

    @Test
    fun anAddonsRowsKeepTheirPlacesUnderItsNewLink() = runTest {
        val w = AddonWorld(this)
        w.manifests["lists.example"] = manifest
        val p = w.data.profiles.create("Ann", null).id
        val registry = w.graph.addonRegistry(p)
        val store = w.graph.addonsStore(p, NoHosts)
        suspend fun rows() = w.data.settings.observe(p).first().homeRows

        fun install(settings: String) {
            store.previewInstall(link(settings).transportUrl())
            runCurrent()
            store.confirmInstall()
            runCurrent()
        }
        /** Removes the first of the addon's links. */
        fun remove() {
            val rows = store.state.value.body as AddonsBody.Rows
            store.remove(rows.addons.first { "Lists" in it.name }.id)
            store.confirmRemove()
            runCurrent()
        }

        install("one")
        w.data.settings.set(p, ProfileSetting.HomeRows, layout("one"))
        install("two")
        assertEquals(layout("one"), rows(), "both installed: each its own rows")
        remove()
        assertEquals(layout("two"), rows(), "the new link first, then the old one removed")

        remove()
        install("three")
        assertEquals(layout("three"), rows(), "the old link removed first")
        assertEquals(1, registry.installed.value.count { it.descriptor.manifest.id == "org.example.lists" })
        store.release()
    }
}
