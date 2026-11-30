package com.kruxsys.klex.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * "Link from phone" is TV only: `R.bool.link_from_phone` is false by default (phones, tablets) and true under the
 * `-television` qualifier, and the link screen hides the button and never starts [PhoneLinkServer] without it.
 * There is no Robolectric here, so this reads the resource files and the fragment source the way the build does.
 */
class LinkFromPhoneGateTest {

    private val res = File("src/main/res")

    private fun boolIn(folder: String): Boolean? {
        val f = File(res, "$folder/bools.xml")
        if (!f.exists()) return null
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val nodes = doc.getElementsByTagName("bool")
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as Element
            if (e.getAttribute("name") == "link_from_phone") return e.textContent.trim().toBooleanStrict()
        }
        return null
    }

    @Test fun phonesAndTabletsHaveNoLinkFromPhone() {
        assertEquals(false, boolIn("values"))
    }

    @Test fun televisionKeepsLinkFromPhone() {
        assertEquals(true, boolIn("values-television"))
    }

    @Test fun noOtherQualifierTurnsItOn() {
        val others = res.listFiles { f -> f.isDirectory && f.name.startsWith("values-") && f.name != "values-television" }
            .orEmpty().filter { boolIn(it.name) != null }.map { it.name }
        assertEquals(emptyList<String>(), others)
    }

    @Test fun linkScreenIsGatedByTheBool() {
        val src = File("src/main/java/com/kruxsys/klex/ui/link/LinkServiceFragment.kt").readText()
        assertTrue(src.contains("R.bool.link_from_phone"))
        // The button only gets its click when allowed, otherwise it is gone; togglePhone refuses as well.
        assertTrue(src.contains("if (phoneLinkAllowed) {"))
        assertTrue(src.contains("phoneButton.isGone = true"))
        assertTrue(src.contains("phonePanel.isGone = true"))
        assertTrue(src.contains("if (!phoneLinkAllowed) return"))
    }
}
