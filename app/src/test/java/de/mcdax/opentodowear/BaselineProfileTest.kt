package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The profile names packages as text: a renamed package or a library that is gone must not leave its rule behind. */
class BaselineProfileTest {
    private val rules =
        File("src/main/baselineProfiles/baseline-prof.txt").readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    @Test
    fun `baseline profile covers the whole app`() {
        val own = "L${MainActivity::class.java.name.substringBeforeLast('.').replace('.', '/')}/**"
        assertEquals(listOf("HP$own->**(**)**", "$own;"), rules.take(2))
    }

    @Test
    fun `baseline profile covers whole libraries that the app has`() {
        // One class of each library, so that a rule for a package that no longer exists is noticed.
        val classes = listOf(
            "androidx.collection.MutableScatterMap",
            "androidx.compose.runtime.Recomposer",
            "androidx.navigation.NavController",
            "androidx.navigationevent.NavigationEventDispatcher",
            "androidx.wear.compose.foundation.lazy.TransformingLazyColumnState",
            "kotlinx.coroutines.CoroutineScope",
            "kotlinx.serialization.json.Json",
        )
        val libraries = rules.drop(2)
        assertEquals(classes.size, libraries.size)
        for ((name, rule) in classes.zip(libraries)) {
            Class.forName(name, false, javaClass.classLoader)
            val pkg = Regex("""HPL([a-z/]+/)\*\*->\*\*\(\*\*\)\*\*""").matchEntire(rule)?.groupValues?.get(1)
            assertTrue("$rule covers $name", pkg != null && name.replace('.', '/').startsWith(pkg))
        }
    }
}
