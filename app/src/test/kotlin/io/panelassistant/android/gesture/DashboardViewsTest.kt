package io.panelassistant.android.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DashboardViewsTest {
    private fun read(path: String, views: String, sub: String = "[]") = """{"path":"$path","views":$views,"sub":$sub}"""

    @Test fun stepsWrapRoundAndSkipSubviews() {
        val views = """["home","1","lights","detail"]"""
        val sub = "[false,false,false,true]"
        assertEquals("/lovelace/1", DashboardViews.step(read("/lovelace/home", views, sub), 1))
        assertEquals("/lovelace/home", DashboardViews.step(read("/lovelace/lights", views, sub), 1))
        assertEquals("/lovelace/lights", DashboardViews.step(read("/lovelace/home", views, sub), -1))
        // On a subview, or a dashboard root with no view in the path, it steps from the first view.
        assertEquals("/lovelace/1", DashboardViews.step(read("/lovelace/detail", views, sub), 1))
        assertEquals("/energy-x/b", DashboardViews.step(read("/energy-x", """["a","b"]"""), 1))
    }

    @Test fun nothingToStepToIsNull() {
        assertNull(DashboardViews.step(null, 1))
        assertNull(DashboardViews.step("not json", 1))
        assertNull(DashboardViews.step(read("/lovelace/0", """["0"]"""), 1))
        assertNull(DashboardViews.step(read("/", """["a","b"]"""), 1))
    }
}
