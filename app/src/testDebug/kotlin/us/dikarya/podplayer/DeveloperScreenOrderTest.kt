/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import android.content.ComponentName
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.repo.SubscribeResult
import us.dikarya.podplayer.dev.DeveloperScreen
import us.dikarya.podplayer.playback.PlaybackService
import us.dikarya.podplayer.ui.HostActivity
import us.dikarya.podplayer.ui.waitInRealTime

/**
 * Phone check, 2026-12-23: with 235 shows, the loudness and sound sections under the list of shows couldn't be reached
 * by scrolling (60 swipes missed them). What is measured on the phone comes before the shows.
 */
@RunWith(AndroidJUnit4::class)
// The real Application: the screen reads the app graph. Tall enough that every section is on it at once.
@Config(application = PodplayerApp::class, qualifiers = "w360dp-h4000dp")
class DeveloperScreenOrderTest {
    private val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(HostActivity()).around(compose)

    private fun top(heading: String): Float = compose.onNodeWithText(heading).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun loudnessAndSoundsComeBeforeTheShows() {
        val app = ApplicationProvider.getApplicationContext<PodplayerApp>()
        // No player here: Robolectric would answer the connection with no service at all, which Media3 doesn't expect.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackService::class.java))
        runBlocking {
            val repos = app.graph.data.awaitRepositories()!!
            for (n in 1..3) {
                val result = repos.feeds.subscribe("https://show$n.example.com/feed.xml", ownerTyped = true)
                assertTrue("$result", result is SubscribeResult.Subscribed)
            }
        }
        compose.setContent { DeveloperScreen() }
        compose.waitInRealTime { compose.onAllNodesWithText("Unsubscribe").fetchSemanticsNodes().size == 3 }
        val headings = listOf("Loudness measurements", "Sound searches", "Sound matches", "Feeds", "Refresh log")
        assertEquals(headings, headings.sortedBy(::top))
    }
}
