package dev.codewalk.intellij

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PythonFunctionsTest {
    private val source = """
        import os

        def top(x):
            return x

        class Cart:
            def total(self):
                def helper():
                    return 1
                return helper()

        async def fetch():
            pass
    """.trimIndent().lines()

    @Test
    fun listsCallableFunctions() {
        assertEquals(listOf("top", "Cart.total", "fetch"), PythonFunctions.list(source).map { it.qualname })
    }

    @Test
    fun findsTheFunctionAroundALine() {
        assertEquals("top", PythonFunctions.at(source, 3)?.qualname)
        assertEquals("Cart.total", PythonFunctions.at(source, 8)?.qualname)
        assertEquals("fetch", PythonFunctions.at(source, 12)?.qualname)
        assertNull(PythonFunctions.at(source, 0))
    }
}
