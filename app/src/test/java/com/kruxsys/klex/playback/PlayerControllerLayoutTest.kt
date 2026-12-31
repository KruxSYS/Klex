package com.kruxsys.klex.playback

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The touch controls overlap when a room is full, so which part lies on top decides who gets the tap. */
class PlayerControllerLayoutTest {
    @Test
    fun theTransportLiesOverTheHeaderAndTheBottomPanel() {
        val file = listOf("src/main/res/layout/player_controller.xml", "app/src/main/res/layout/player_controller.xml").map(::File).first { it.exists() }
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val parts = (0 until root.childNodes.length).mapNotNull { root.childNodes.item(it) as? Element }.map { it.getAttribute("android:id").substringAfter('/') }
        assertEquals(listOf("controller_header", "controller_panel", "controller_center"), parts)
    }
}
