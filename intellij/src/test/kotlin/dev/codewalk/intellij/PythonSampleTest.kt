package dev.codewalk.intellij

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Test

class PythonSampleTest {
    private fun assertSample(expected: String, source: String, function: String) {
        val lines = source.trimIndent().lines()
        val line = PythonFunctions.list(lines).first { it.qualname == function }.line
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(PythonSample(lines).forFunction(line)))
    }

    @Test
    fun readsTheKeysThatTheFileUses() {
        val shop = """
            def line_total(item: dict) -> int:
                return item["price_cents"] * item["qty"]

            def checkout(cart: dict, user: dict) -> dict:
                if not cart.get("items"):
                    return {"status": "empty"}
                for item in cart["items"]:
                    line_total(item)
                return apply(user.get("tier"), cart.get("coupon"), user["id"])
        """
        assertSample(
            """{"cart": {"items": [{"price_cents": 1, "qty": 1}], "coupon": "coupon"}, "user": {"tier": "tier", "id": "id"}}""",
            shop,
            "checkout",
        )
        assertSample("""{"item": {"price_cents": 1, "qty": 1}}""", shop, "line_total")
    }

    @Test
    fun usesTypeHintsAndDefaults() {
        assertSample(
            """{"name": "name", "count": 1, "tags": ["tag"], "scores": {"key": 1.0}, "pair": [1, true],
                "email": "user@example.com", "note": "note", "when": null, "mode": "fast", "limit": 10, "sep": ", "}""",
            """
            async def run(
                name: str,  # who (and why)
                count: int,
                tags: list[str],
                scores: Dict[str, float],
                pair: tuple[int, bool],
                email: Optional[str],
                note: "str | None",
                when: datetime,
                mode: Literal["fast", "slow"],
                limit: int = 10,
                sep=", ",
                clock=time.time,
                *args,
                **kwargs,
            ):
                pass
            """,
            "run",
        )
    }

    @Test
    fun guessesUntypedValuesAndSkipsSelf() {
        assertSample(
            """{"qty": 1, "is_vip": true, "code": "code", "rows": ["row"]}""",
            """
            class Cart:
                def add(self, qty, is_vip, code, rows):
                    for row in rows:
                        print(row)
            """,
            "Cart.add",
        )
        assertSample("{}", "def ping(): return 1", "ping")
    }

    @Test
    fun endsForDataThatContainsItself() {
        val lines = listOf("def walk(node):", "    for node in node['children']:", "        walk(node)")
        JsonParser.parseString(PythonSample(lines).forFunction(0))
    }
}
