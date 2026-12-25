package com.netvio.data.icons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconManagerTest {

    @Test
    fun catalogHasThreeFreeIcons() {
        assertEquals(3, AppIconManager.allIcons.size)
        assertEquals(
            listOf("default", "arctic_slate", "midnight_sapphire"),
            AppIconManager.allIcons.map { it.id },
        )
        assertEquals(3, AppIconManager.allIcons.map { it.aliasClassName }.toSet().size)
        assertEquals(3, AppIconManager.allIcons.map { it.assetPath }.toSet().size)
        assertTrue(AppIconManager.allIcons.all { it.aliasClassName.startsWith("com.netvio.MainActivityAlias") })
        assertTrue(AppIconManager.allIcons.all { it.assetPath.startsWith("app_icons/icon_") })
    }

    @Test
    fun findByIdResolvesKnownIconsAndFallsBackForBlank() {
        assertEquals("default", AppIconManager.findById(null)?.id)
        assertEquals("default", AppIconManager.findById("")?.id)
        assertEquals("arctic_slate", AppIconManager.findById("arctic_slate")?.id)
        assertEquals("midnight_sapphire", AppIconManager.findById(" Midnight_Sapphire ")?.id)
        assertNull(AppIconManager.findById("does_not_exist"))
        assertNotNull(AppIconManager.findById(AppIconManager.DEFAULT_ICON_ID))
    }
}
