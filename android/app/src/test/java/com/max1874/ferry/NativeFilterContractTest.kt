package com.max1874.ferry

import org.junit.Assert.*
import org.junit.Test

class NativeFilterContractTest {
    @Test fun kindsAndTagsUseRepeatedQueryParametersWithIndependentAll() {
        val a = "a".repeat(32); val b = "b".repeat(32)
        assertEquals("q=&kind=media&kind=link&before=0&limit=50", SearchQuery("", listOf(SearchKind.MEDIA, SearchKind.LINK), emptyList()).parameters(0))
        assertEquals("kind=all&before=17&limit=50&tag=$a&tag=$b", SearchQuery("", emptyList(), listOf(a,b)).parameters(17))
        assertEquals("q=cat%20dog&kind=gif&before=0&limit=50&tag=$a", SearchQuery(" cat dog ", listOf(SearchKind.GIF), listOf(a)).parameters(0))
        assertThrows(IllegalArgumentException::class.java) { SearchQuery("", listOf(SearchKind.ALL,SearchKind.MEDIA), emptyList()).parameters(0) }
        assertThrows(IllegalArgumentException::class.java) { SearchQuery("", emptyList(), listOf(a,a)).parameters(0) }
        assertThrows(FerryProtocolException::class.java) { SearchQuery("", emptyList(), listOf("label")).parameters(0) }
    }
    @Test fun togglesAndLabelsKeepTheSourcesMenuOrder() {
        val first = toggledFilter(listOf(SearchKind.LINK), SearchKind.MEDIA, SearchKind.filters)
        assertEquals(listOf(SearchKind.MEDIA, SearchKind.LINK), first)
        assertEquals(listOf(SearchKind.MEDIA), toggledFilter(first, SearchKind.LINK, SearchKind.filters))
        assertEquals("All", typeFilterLabel(emptyList()))
        assertEquals("Media +1", typeFilterLabel(first))
        assertEquals("Tags", tagFilterLabel(emptyList()))
        assertEquals("2 tags", tagFilterLabel(listOf("Work","Home")))
    }
}
