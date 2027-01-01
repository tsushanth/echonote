package com.kreativekoala.echonote.ui.navigation

import android.app.Application
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Predictive back over the tabs: a back stack that shrinks mid-gesture crashed NavHost 2.8.x with IndexOutOfBounds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TabsNavHostBackTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var nav: NavHostController
    private lateinit var back: OnBackPressedDispatcher

    @Before fun openSecondTab() {
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            nav = rememberNavController()
            TabsNavHost(navController = nav, startDestination = "recordings") {
                composable("recordings") { Text("recordings") }
                composable("folders") { Text("folders") }
            }
        }
        compose.runOnIdle { nav.navigate("folders") }
        compose.waitForIdle()
    }

    private fun event(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    private fun route(): String? = compose.runOnIdle { nav.currentDestination?.route }

    @Test fun stackShrinkingMidGestureDoesNotCrash() {
        compose.runOnIdle { back.dispatchOnBackStarted(event(0f)) }
        compose.runOnIdle { back.dispatchOnBackProgressed(event(0.3f)) }
        compose.runOnIdle {
            nav.popBackStack()
            back.dispatchOnBackProgressed(event(0.6f))
        }
        compose.runOnIdle { back.onBackPressed() }
        assertEquals("the first tab must stay", "recordings", route())
    }

    @Test fun backReturnsToTheFirstTabThenLeavesBackToTheSystem() {
        compose.runOnIdle { back.dispatchOnBackStarted(event(0f)) }
        compose.runOnIdle { back.onBackPressed() }
        assertEquals("recordings", route())
        compose.runOnIdle { assertFalse(back.hasEnabledCallbacks()) }
    }
}
