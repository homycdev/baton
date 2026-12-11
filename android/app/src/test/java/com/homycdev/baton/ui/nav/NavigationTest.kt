package com.homycdev.baton.ui.nav

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTest {

    @Test
    fun theAppStartsAtOnboardingOnlyUntilItWasFinished() {
        assertEquals(Route.Onboarding, com.homycdev.baton.ui.firstRoute(com.homycdev.baton.data.settings.AppSettings()))
        assertEquals(Route.Home, com.homycdev.baton.ui.firstRoute(com.homycdev.baton.data.settings.AppSettings(onboardingDone = true)))
        assertEquals(Route.Home, com.homycdev.baton.ui.firstRoute(com.homycdev.baton.data.settings.AppSettings(demoMode = true)))
    }

    private val scope = object : SaverScope {
        override fun canBeSaved(value: Any): Boolean = true
    }

    @Test
    fun pushingOpensForwardAndPoppingGoesBack() {
        val stack = listOf(Route.Home, Route.Machine("m1"), Route.Session("m1", "s1"))
        assertEquals(NavDirection.Forward, navDirection(stack, Route.Machine("m1"), Route.Session("m1", "s1")))
        // After a pop the top screen left the stack.
        val popped = stack.dropLast(1)
        assertEquals(NavDirection.Back, navDirection(popped, Route.Session("m1", "s1"), Route.Machine("m1")))
    }

    @Test
    fun aBackGesturePreviewReadsAsBackOnTheUnchangedStack() {
        val stack = listOf(Route.Home, Route.FanOut("g1"), Route.Session("m1", "s1"))
        assertEquals(NavDirection.Back, navDirection(stack, Route.Session("m1", "s1"), Route.FanOut("g1")))
    }

    @Test
    fun tabsSwitch() {
        assertEquals(NavDirection.Switch, navDirection(listOf(Route.Inbox), Route.Home, Route.Inbox))
        assertEquals(NavDirection.Switch, navDirection(listOf(Route.Home), Route.Inbox, Route.Home))
    }

    @Test
    fun peekBackNamesTheScreenBelow() {
        val nav = Navigator(listOf(Route.Home, Route.FanOut("g1")))
        assertEquals(Route.Home, nav.peekBack())
        nav.push(Route.Session("m1", "s1"))
        assertEquals(Route.FanOut("g1"), nav.peekBack())
        assertTrue(nav.pop())
        assertEquals(Route.FanOut("g1"), nav.current)

        // A tab other than Home goes back to Home; Home itself leaves the app.
        val inbox = Navigator(listOf(Route.Inbox))
        assertEquals(Route.Home, inbox.peekBack())
        assertTrue(inbox.canPop)
        val home = Navigator(listOf(Route.Home))
        assertNull(home.peekBack())
        assertFalse(home.canPop)
    }

    @Test
    fun peekBackAgreesWithPop() {
        val stacks = listOf(
            listOf(Route.Home, Route.Machine("m"), Route.Session("m", "s")),
            listOf(Route.Machines, Route.MachineSettings("m")),
            listOf(Route.Inbox),
        )
        for (stack in stacks) {
            val nav = Navigator(stack)
            val expected = nav.peekBack()
            nav.pop()
            assertEquals(expected, nav.current)
        }
    }

    @Test
    fun fanOutRoutesSurviveSavingTheBackStack() {
        val nav = Navigator(listOf(Route.Home, Route.FanOut("2f0c9a1e-77aa-4a54-9a33-0b1d2c3e4f50"), Route.Session("m1", "claude:abc")))
        val saved = with(Navigator.Saver) { scope.save(nav) }!!
        val restored = Navigator.Saver.restore(saved)!!
        assertEquals(nav.backStack.toList(), restored.backStack.toList())
        assertEquals("fanout/2f0c9a1e-77aa-4a54-9a33-0b1d2c3e4f50", restored.backStack[1].key)
    }

    @Test
    fun reopeningAFanOutBringsItToTheTop() {
        val nav = Navigator(listOf(Route.Home, Route.FanOut("g"), Route.Session("m", "s")))
        nav.push(Route.FanOut("g"))
        assertEquals(listOf(Route.Home, Route.Session("m", "s"), Route.FanOut("g")), nav.backStack.toList())
    }
}
