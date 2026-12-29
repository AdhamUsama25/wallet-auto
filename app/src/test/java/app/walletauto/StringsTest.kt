package app.walletauto

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StringsTest {
    @Test
    fun `every string exists in English and Arabic`() {
        val english = names("values")
        assertTrue(english.isNotEmpty())
        assertEquals(english, names("values-ar"))
    }

    private fun names(folder: String): Set<String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$folder/strings.xml"))
            .documentElement.getElementsByTagName("*")
        return (0 until nodes.length)
            .mapNotNull { nodes.item(it).attributes.getNamedItem("name")?.nodeValue }
            .toSet()
    }
}
