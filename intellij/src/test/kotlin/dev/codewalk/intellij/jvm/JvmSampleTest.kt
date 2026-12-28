package dev.codewalk.intellij.jvm

import com.google.gson.JsonParser
import com.intellij.psi.PsiJavaFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** The test project has no JDK, so the few JDK types that the samples need are declared here. */
class JvmSampleTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject("java/lang/Object.java", "package java.lang; public class Object {}")
        myFixture.addFileToProject("java/lang/String.java", "package java.lang; public class String {}")
        myFixture.addFileToProject("java/lang/Integer.java", "package java.lang; public class Integer {}")
        myFixture.addFileToProject("java/lang/Iterable.java", "package java.lang; public interface Iterable<T> {}")
        myFixture.addFileToProject("java/util/Collection.java", "package java.util; public interface Collection<E> extends Iterable<E> {}")
        myFixture.addFileToProject("java/util/List.java", "package java.util; public interface List<E> extends Collection<E> {}")
        myFixture.addFileToProject("java/util/Map.java", "package java.util; public interface Map<K, V> {}")
        myFixture.addFileToProject("java/time/LocalDate.java", "package java.time; public class LocalDate {}")
    }

    private fun assertSample(expected: String, source: String) {
        val file = myFixture.addFileToProject("shop/Shop.java", "package shop; import java.util.*; public class Shop { $source }") as PsiJavaFile
        val method = file.classes.single().findMethodsByName("run", false).single()
        assertEquals(JsonParser.parseString(expected), JvmSample.forMethod(method))
    }

    fun testRecordsAndLists() = assertSample(
        """[{"items": [{"sku": "sku", "priceCents": 1, "qty": 1}], "coupon": "coupon"}, {"id": "id", "tier": "FREE"}]""",
        """
        enum Tier { FREE, VIP }
        record Item(String sku, long priceCents, int qty) {}
        record Cart(List<Item> items, String coupon) {}
        record User(String id, Tier tier) {}
        public void run(Cart cart, User user) {}
        """,
    )

    fun testBeansInheritanceAndGenerics() = assertSample(
        """[{"body": {"name": "name"}, "id": 1}]""",
        """
        static class Base<T> { static int count; T body; }
        static class Person { String name; }
        static class Request extends Base<Person> { int id; }
        public void run(Request request) {}
        """,
    )

    fun testConstructorParametersWithoutADefaultConstructor() = assertSample(
        """[{"x": 1, "label": "label"}]""",
        """
        static class Point { final int a; Point(int x, String label) { a = x; } }
        public void run(Point point) {}
        """,
    )

    fun testMapsArraysDatesAndScalars() = assertSample(
        """[{"key": 1}, ["name"], "2025-01-15", true, 1.5]""",
        "public void run(Map<String, Integer> stock, String[] names, java.time.LocalDate day, boolean vip, double rate) {}",
    )

    fun testTypesThatContainThemselvesEnd() = assertSample(
        """[{"value": 1, "parent": null, "children": []}]""",
        """
        static class Node { int value; Node parent; List<Node> children; }
        public void run(Node node) {}
        """,
    )

    fun testInterfacesAreLeftForTheDeveloper() = assertSample("[null]", "interface Clock {} public void run(Clock clock) {}")

    fun testNoParameters() = assertSample("[]", "public void run() {}")
}
