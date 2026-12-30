package com.freehtmltoapk.shell

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A "Banner inside the page" spot tapped on a card of a COLUMN flex list (owner's phone 2026-12-08, a recipe app):
 * the slot's flex-basis 100% replaced its height, it measured 0 px and the banner never showed. Headless Chrome:
 * column flex old 0 px / new 110 px; grid, wrapping row and plain block 110 px both ways.
 */
class InlineSlotTest {
    private val slotFor = MonetizeRules.SHIM.substringAfter("function slotFor(").substringBefore("function dropSlot(")

    @Test fun slotKeepsItsHeightInAColumnFlexList() {
        val css = slotFor.lines().single { it.contains("s.style.cssText") }
        assertTrue(css, css.contains("height:' + h + 'px"))
        assertTrue("min-height keeps the slot open where flex-basis wins: $css", css.contains("min-height:' + h + 'px"))
        assertTrue("still a full row in grids and wrapping rows: $css", css.contains("grid-column:1/-1") && css.contains("flex:0 0 100%"))
    }

    // The audit of 2026-12-08 (same family: a placed ad that does not show, or shows where it was not placed).
    private val shim = MonetizeRules.SHIM

    @Test fun slotIsNotADivSoNthOfTypeSpotsKeepTheirCount() {
        assertTrue(slotFor.contains("createElement('fhta-ad')"))
        assertTrue("a custom tag is inline unless told otherwise", slotFor.contains("display:block"))
    }

    @Test fun aTappedImageGetsASlotUnderItNotAnAdOverIt() {
        val placeholder = slotFor.lines().first { it.contains("return el;") }
        assertTrue(placeholder, placeholder.contains("/^(DIV|INS|SECTION|ASIDE|SPAN)$/.test(el.tagName)"))
    }

    @Test fun twoSelectorsOfOnePlacementHaveTheirOwnSlots() {
        assertTrue(shim.contains("var id = (p.id + '_' + si + '_' + i)"))
    }

    @Test fun tapAndEventAdsRespectTheirPage() {
        val tap = shim.lines().single { it.contains("p.trigger !== 'tap' || !FULL[p.format]") }
        assertTrue(tap, tap.contains("!pageOk(p.pages)"))
        val event = shim.lines().single { it.contains("p.trigger !== 'event' || p.event !== name") }
        assertTrue(event, event.contains("!pageOk(p.pages)"))
    }

    @Test fun foldingBannerIsAskedForAgainOnceAdsStart() {
        val ads = shim.lines().single { it.contains("on('fhta:ads'") }
        assertTrue(ads, ads.contains("d.event === 'initialized') applyBanner.loaded = 0"))
    }

    @Test fun hashViewsArePagesAndOnePageChangeCountsOnce() {
        val pageOk = shim.substringAfter("function pageOk(").substringBefore("function adFree(")
        assertTrue(pageOk, pageOk.contains("hash === g.slice(k)"))
        val route = shim.lines().single { it.contains("function route(") }
        assertTrue(route, route.contains("if (location.href === lastUrl) return;"))
    }
}
