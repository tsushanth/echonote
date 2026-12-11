package com.kreativekoala.echonote.service

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The app manifest must keep removing the library activities that crash when started without their
 * extras: nothing in the app starts them, and a bare launch (a test crawler, a root tool) crashed 1.15.3.
 */
class UnusedLibraryActivitiesTest {
    private val removed = setOf(
        "com.android.billingclient.api.ProxyBillingActivity",
        "com.android.billingclient.api.ProxyBillingActivityV2",
        "androidx.glance.appwidget.action.ActionTrampolineActivity",
        "androidx.glance.appwidget.action.InvisibleActionTrampolineActivity"
    )

    private fun manifest(): Element {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File).first { it.exists() }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    private fun activities(): List<Element> {
        val nodes = manifest().getElementsByTagName("activity")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.name() = getAttributeNS(ANDROID, "name")
    private fun Element.nodeMarker() = getAttributeNS(TOOLS, "node")

    @Test
    fun libraryActivitiesThatNeedExtrasAreRemovedFromTheMergedManifest() {
        val marked = activities().filter { it.nodeMarker() == "remove" }.map { it.name() }.toSet()
        assertEquals(removed, marked)
    }

    @Test
    fun theAppDoesNotStartAnyOfThem() {
        // If one of these is ever started on purpose, the removal above has to go with it.
        val roots = listOf("src/main", "app/src/main").map(::File).filter { it.exists() }
        val sources = roots.flatMap { it.walkTopDown().filter { f -> f.extension == "kt" || f.extension == "java" }.toList() }
        assertTrue("no sources found", sources.isNotEmpty())
        val offenders = sources.filter { f ->
            val text = f.readText()
            text.contains("launchBillingFlow") ||
                text.contains("showInAppMessages") ||
                text.contains("androidx.glance.appwidget.lazy")
        }
        assertTrue("these start a removed activity: $offenders", offenders.isEmpty())
    }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
        const val TOOLS = "http://schemas.android.com/tools"
    }
}
