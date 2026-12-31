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

    /** Each name with its placeholders, because a missing one hides an amount or a name. */
    private fun names(folder: String): Map<String, List<String>> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$folder/strings.xml"))
            .documentElement.getElementsByTagName("*")
        return (0 until nodes.length)
            .map(nodes::item)
            .associate { node ->
                assertTrue(node.textContent.isNotBlank())
                val placeholders = Regex("%(?:[0-9]\\$)?s").findAll(node.textContent).map { it.value }
                node.attributes.getNamedItem("name").nodeValue to placeholders.sorted().toList()
            }
    }
}
