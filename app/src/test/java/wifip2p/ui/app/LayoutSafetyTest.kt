package wifip2p.ui.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Display bugs that no compiler sees: text that is cut off, or blocks that overlap on a phone with a large font
 * or a long (Hindi / Hinglish) translation. They all come from the same few habits, which are forbidden here:
 *
 *  - a button / text with a FIXED height (a second line of text is cut off) - use wrap_content + minHeight;
 *  - a container with a fixed height that holds text;
 *  - single-line text without an ellipsis;
 *  - a screen that stacks fixed blocks above its list (the list is squeezed to nothing): everything above a
 *    list must be the header of that list, see StaticViewAdapter.
 */
class LayoutSafetyTest {

    private val android = "http://schemas.android.com/apk/res/android"

    private val moduleDir: File = listOf(File("."), File("app"), File("../app"))
        .first { File(it, "src/main/res/values/strings.xml").isFile }

    private val layouts: List<File> =
        File(moduleDir, "src/main/res/layout").listFiles { f -> f.extension == "xml" }!!.sortedBy { it.name }

    private fun parse(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    private fun Element.attr(name: String): String = getAttributeNS(android, name)

    private fun Element.children(): List<Element> {
        val list = ArrayList<Element>()
        var node: Node? = firstChild
        while (node != null) {
            if (node is Element) {
                list.add(node)
            }
            node = node.nextSibling
        }
        return list
    }

    private fun Element.descendants(): List<Element> = children().flatMap { listOf(it) + it.descendants() }

    private val textViews = setOf(
        "TextView", "Button", "MaterialButton", "EditText", "Chip", "CheckBox", "MaterialCheckBox",
        "MaterialSwitch", "RadioButton", "MaterialRadioButton"
    )

    private fun Element.isText(): Boolean = tagName.substringAfterLast('.') in textViews

    private fun Element.hasFixedHeight(): Boolean = Regex("""[1-9]\d*dp""").matches(attr("layout_height"))

    private fun Element.isSingleLine(): Boolean =
        attr("singleLine") == "true" || attr("maxLines") == "1" || attr("lines") == "1"

    private fun Element.label(file: File): String = "${file.name}: <${tagName.substringAfterLast('.')}> ${attr("id")}"

    private fun problems(check: (File, Element) -> String?): List<String> {
        val found = ArrayList<String>()
        for (file in layouts) {
            val root = parse(file)
            for (element in listOf(root) + root.descendants()) {
                check(file, element)?.let { found.add(it) }
            }
        }
        return found
    }

    @Test
    fun textHasNoFixedHeight() {
        val bad = problems { file, e ->
            // a single line with an ellipsis (a search field) may be a fixed height: nothing can be cut off
            if (e.isText() && e.hasFixedHeight() && !(e.isSingleLine() && e.attr("ellipsize").isNotEmpty())) {
                e.label(file) + " has height " + e.attr("layout_height") + " (use wrap_content + minHeight)"
            } else {
                null
            }
        }
        assertTrue("Text that can be cut off:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun containersWithTextHaveNoFixedHeight() {
        val bad = problems { file, e ->
            val container = !e.isText() && e.children().isNotEmpty()
            if (container && e.hasFixedHeight() && e.descendants().any { it.isText() }) {
                e.label(file) + " has height " + e.attr("layout_height") + " but holds text"
            } else {
                null
            }
        }
        assertTrue("Fixed-height containers with text:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun singleLineTextHasAnEllipsis() {
        val bad = problems { file, e ->
            if (e.isText() && e.isSingleLine() && e.attr("ellipsize").isEmpty()) e.label(file) else null
        }
        assertTrue("Single-line text without ellipsize:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun listsHaveNoFadingEdge() {
        // A fading edge washes out the rows at both ends of a list: it looks like a dark or light band over the text.
        val bad = problems { file, e ->
            if (e.attr("requiresFadingEdge").isNotEmpty() || e.attr("fadingEdgeLength").isNotEmpty()) e.label(file) else null
        }
        assertTrue("Fading edges:\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun sessionScreenKeepsEverythingAboveTheListInsideTheList() {
        val root = parse(File(moduleDir, "src/main/res/layout/activity_session.xml"))
        val direct = root.children()
        // toolbar, the list area, the two progress cards, the "just received" card (gone unless something just arrived),
        // the bottom bar - nothing else may be stacked there
        assertEquals(
            listOf("MaterialToolbar", "FrameLayout", "include", "include", "include", "LinearLayout"),
            direct.map { it.tagName.substringAfterLast('.') }
        )
        val listArea = direct[1]
        val ids = listArea.descendants().map { it.attr("id").substringAfterLast('/') }
        assertTrue("the header must be declared next to the list", "llHeader" in ids && "rvTransfers" in ids)
        val header = listArea.descendants().first { it.attr("id").endsWith("/llHeader") }
        val inHeader = header.descendants().map { it.attr("id").substringAfterLast('/') }.toSet()
        for (needed in listOf("cardQr", "tabGroup", "cardUnfinished", "cardOffline", "rowSummary", "svConnect")) {
            assertTrue("$needed must scroll with the list", needed in inHeader)
        }
    }
}
