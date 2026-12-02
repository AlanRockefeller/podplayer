/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.shell

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.reflect.KClass
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.ui.HostActivity

/** The Home tab always lands on Home itself, never on a page opened from it earlier. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class HomeTabTest {
    private val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(HostActivity()).around(compose)

    private lateinit var nav: NavHostController

    private fun shell() = compose.setContent {
        val controller = rememberNavController()
        nav = controller
        NavHost(controller, startDestination = HomeRoute) {
            composable<HomeRoute> { Text("home") }
            composable<DiscoverRoute> { Text("discover") }
            composable<LibraryRoute> { Text("library") }
            composable<QueueRoute> { Text("queue") }
            composable<ShowRoute> { Text("show") }
            composable<EpisodeRoute> { Text("episode") }
            composable<StarredRoute> { Text("starred") }
        }
    }

    private fun act(block: NavHostController.() -> Unit) {
        compose.runOnIdle { nav.block() }
        compose.waitForIdle()
    }

    private fun assertOn(route: KClass<*>) {
        val destination = compose.runOnIdle { nav.currentDestination }
        assertTrue("on ${destination?.route}, expected ${route.simpleName}", destination?.hasRoute(route) == true)
    }

    /** Home alone on the stack: Back from there leaves the app. */
    private fun assertAtHomeRoot() {
        assertOn(HomeRoute::class)
        val below = compose.runOnIdle { nav.previousBackStackEntry?.destination?.route }
        assertNull("only Home on the back stack, found $below below it", below)
    }

    @Test
    fun fromAnEpisodeOpenedOnHome() {
        shell()
        act { navigate(EpisodeRoute(1)) }
        act { navigateHome() }
        assertAtHomeRoot()
    }

    @Test
    fun fromAShowAndEpisodeOpenedOnHome() {
        shell()
        act { navigate(ShowRoute(1)) }
        act { navigate(EpisodeRoute(2)) }
        act { navigateHome() }
        assertAtHomeRoot()
    }

    @Test
    fun fromAnEpisodeOnAnotherTab() {
        shell()
        act { navigateToTab(LibraryRoute) }
        act { navigate(ShowRoute(1)) }
        act { navigate(EpisodeRoute(2)) }
        act { navigateHome() }
        assertAtHomeRoot()
    }

    @Test
    fun afterLeavingHomeFromAnEpisode() {
        shell()
        act { navigate(StarredRoute) }
        act { navigate(EpisodeRoute(1)) }
        act { navigateToTab(QueueRoute) }
        act { navigateHome() }
        assertAtHomeRoot()
        // Going away and back again still lands on Home.
        act { navigateToTab(DiscoverRoute) }
        act { navigateHome() }
        assertAtHomeRoot()
    }

    @Test
    fun otherTabsKeepTheirPagesAfterHome() {
        shell()
        act { navigateToTab(LibraryRoute) }
        act { navigate(ShowRoute(1)) }
        act { navigateHome() }
        assertAtHomeRoot()
        act { navigateToTab(LibraryRoute) }
        assertOn(ShowRoute::class)
    }
}
