package com.myapps.networkmonitor

import com.myapps.networkmonitor.ui.ALL_APP_ROUTES
import com.myapps.networkmonitor.ui.screens.GuideCategory
import com.myapps.networkmonitor.ui.screens.allUserGuideSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UserGuideTests {

    @Test
    fun `user guide exposes complete bilingual sections mapped to valid app routes`() {
        val sections = allUserGuideSections()
        assertTrue(sections.size >= 6)
        val ids = sections.map { it.id }
        assertEquals(ids.size, ids.distinct().size)

        val expectedCategories = GuideCategory.entries.filter { it != GuideCategory.ALL }
        assertTrue(sections.map { it.category }.containsAll(expectedCategories))

        sections.forEach { sec ->
            assertTrue("Missing English title in ${sec.id}", sec.titleEn.isNotBlank())
            assertTrue("Missing Arabic title in ${sec.id}", sec.titleAr.isNotBlank())
            assertTrue("Missing English summary in ${sec.id}", sec.summaryEn.isNotBlank())
            assertTrue("Missing Arabic summary in ${sec.id}", sec.summaryAr.isNotBlank())
            assertTrue("Need >=3 English steps in ${sec.id}", sec.stepsEn.size >= 3)
            assertTrue("Need >=3 Arabic steps in ${sec.id}", sec.stepsAr.size >= 3)
            assertTrue("Missing tipEn in ${sec.id}", sec.tipEn.isNotBlank())
            assertTrue("Missing tipAr in ${sec.id}", sec.tipAr.isNotBlank())
            assertTrue("Target route '${sec.targetRoute}' not registered", sec.targetRoute in ALL_APP_ROUTES)
        }
    }
}
