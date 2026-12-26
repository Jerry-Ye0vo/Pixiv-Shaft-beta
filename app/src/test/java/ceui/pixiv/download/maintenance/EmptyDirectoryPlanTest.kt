package ceui.pixiv.download.maintenance

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class EmptyDirectoryPlanTest {
    private fun node(id: String) = EmptyDirectoryPlan.Node(id, 1, 1)

    @Test fun deepestFirstKeepRootTargetUnreadableAndNonempty() {
        val plan = EmptyDirectoryPlan.scan("root", setOf("root/target"), {
            when (it) {
                "root" -> EmptyDirectoryPlan.Listing(listOf("a", "target", "bad", "full", ".hidden", "../outside"), true)
                "root/a" -> EmptyDirectoryPlan.Listing(listOf("b"), false)
                "root/bad" -> null
                else -> EmptyDirectoryPlan.Listing(emptyList(), it == "root/full")
            }
        }, ::node, {})
        assertEquals(listOf("root/a/b", "root/a"), plan.candidates.map { it.id })
        assertEquals(listOf("root/bad"), plan.unavailable)
    }

    @Test fun noAccessDoesNotPromoteParent() {
        val plan = EmptyDirectoryPlan.scan("root", emptySet(), {
            EmptyDirectoryPlan.Listing(if (it == "root") listOf("x") else emptyList(), false)
        }, { null }, {})
        assertEquals(listOf("root/x"), plan.unavailable)
        assertTrue(plan.candidates.isEmpty())
    }

    @Test fun manyFolders() {
        val plan = EmptyDirectoryPlan.scan("r", emptySet(), {
            EmptyDirectoryPlan.Listing(if (it == "r") List(64000) { n -> "A$n" } else emptyList(), false)
        }, ::node, {})
        assertEquals(64000, plan.candidates.size)
    }

    @Test(expected = CancellationException::class)
    fun cancelled() {
        EmptyDirectoryPlan.scan("r", emptySet(), { null }, ::node) { throw CancellationException() }
    }
}
