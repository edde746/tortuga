package com.edde746.tortuga.app

import com.edde746.tortuga.collections.Collection
import com.edde746.tortuga.collections.CollectionFolder
import com.edde746.tortuga.collections.CollectionSource
import com.edde746.tortuga.collections.CollectionSources
import com.edde746.tortuga.data.settings.HomeLayout
import com.edde746.tortuga.data.settings.ProfileSetting
import com.edde746.tortuga.model.transportUrl
import com.edde746.tortuga.presentation.addons.AddonsBody
import com.edde746.tortuga.presentation.addons.addonsStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * An addon that keeps its settings in its link has another link once reconfigured: Home's rows of it keep their places
 * and visibility, whichever of the two links is installed or removed first, and a collection's catalogs stay its own.
 * Another setup of the addon keeps its own rows.
 */
class HomeRowsNewLinkTest {
    private val manifest = """{"id":"org.example.lists","version":"1.0.0","name":"Lists","types":["movie"],"resources":["catalog"],""" +
        """"catalogs":[{"type":"movie","id":"top","name":"Top"},{"type":"movie","id":"new","name":"New"}]}"""

    private fun link(settings: String) = "https://lists.example/$settings/manifest.json"

    private fun layout(settings: String) =
        HomeLayout(order = listOf("addon|${link(settings)}|movie|new", "addon|${link(settings)}|movie|top"), hidden = listOf("addon|${link(settings)}|movie|top"))

    private class Setups(private val scope: TestScope, val w: AddonWorld, val p: String) {
        val store = w.graph.addonsStore(p, NoHosts)

        suspend fun rows() = w.data.settings.observe(p).first().homeRows

        fun install(link: String) {
            store.previewInstall(link.transportUrl())
            scope.runCurrent()
            store.confirmInstall()
            scope.runCurrent()
        }

        /** Removes the addon's link at [index] of its links. */
        fun remove(index: Int = 0) {
            val rows = store.state.value.body as AddonsBody.Rows
            store.remove(rows.addons.filter { "Lists" in it.name }[index].id)
            store.confirmRemove()
            scope.runCurrent()
        }

        fun installed() = w.graph.addonRegistry(p).installed.value.map { it.descriptor }.filter { it.manifest.id == "org.example.lists" }
    }

    private fun setups(test: suspend Setups.() -> Unit) = runTest {
        val w = AddonWorld(this)
        w.manifests["lists.example"] = manifest
        val setups = Setups(this, w, w.data.profiles.create("Ann", null).id)
        setups.test()
        setups.store.release()
    }

    @Test
    fun anAddonsRowsKeepTheirPlacesUnderItsNewLink() = setups {
        install(link("one"))
        w.data.settings.set(p, ProfileSetting.HomeRows, layout("one"))
        install(link("two"))
        assertEquals(layout("one"), rows(), "both installed: each its own rows")
        remove()
        assertEquals(layout("two"), rows(), "the new link first, then the old one removed")

        remove()
        install(link("three"))
        assertEquals(layout("three"), rows(), "the old link removed first")
        assertEquals(1, installed().size)
    }

    @Test
    fun removingASetupWhoseRowsAreHiddenLeavesTheOlderOnesShown() = setups {
        install(link("one"))
        install(link("two"))
        w.data.settings.set(p, ProfileSetting.HomeRows, layout("two"))
        remove(index = 1)
        assertEquals(emptyList(), rows().hidden.filter { link("one") in it })
    }

    @Test
    fun aCatalogPickedFromASetupStaysItsUnderItsNewLink() = setups {
        install(link("one"))
        install(link("two"))
        fun source(setup: Int) =
            CollectionSource.AddonCatalog("org.example.lists", "movie", "top", installation = CollectionSources.installationId(installed()[setup]))
        fun collection(vararg sources: CollectionSource) = Collection("c", "Mine", folders = listOf(CollectionFolder("f", "Folder", sources = sources.toList())))
        val first = source(0)
        w.data.collections.save(p, collection(first, source(1)))
        install(link("three"))
        remove(index = 1)
        assertEquals(listOf(link("one"), link("three")), installed().map { it.transportUrl })
        assertEquals(listOf(collection(first, source(1))), w.data.collections.collections(p))
    }
}
