/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui

import android.app.Application
import android.content.ActivityNotFoundException
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.R
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.discover.DiscoverScreen
import us.dikarya.podplayer.ui.discover.DiscoverViewModel
import us.dikarya.podplayer.ui.discover.importlist.ListImportScreen
import us.dikarya.podplayer.ui.discover.importlist.ListImportViewModel
import us.dikarya.podplayer.ui.theme.DarkTokens
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * UI1-8: on a device with no documents UI (managed, kiosk or stripped-down phones), starting the file picker throws
 * ActivityNotFoundException. The screen says so instead of crashing.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class FilePickerMissingUiTest {
    private val compose = createComposeRule()
    private val tmp = TemporaryFolder()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(tmp).around(CloseAfter { env.close() }).around(HostActivity()).around(compose)

    private val env by lazy { BrowseTestEnv(tmp.root) }
    private val resources = ApplicationProvider.getApplicationContext<Application>().resources

    /** A registry whose every launch fails as it does when no app handles the intent. */
    private val noPicker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                throw ActivityNotFoundException("no documents UI")
            }
        }
    }

    @Test
    fun importAListSaysThereIsNoFilePicker() {
        val vm = ListImportViewModel(env.deps)
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides noPicker) {
                PodplayerTheme(DarkTokens) { ListImportScreen(vm, onOpenShow = {}, onDone = {}) }
            }
        }
        compose.onNodeWithText(resources.getString(R.string.import_list_file)).performClick()
        compose.onNodeWithText(resources.getString(R.string.no_file_picker)).assertExists()
    }

    @Test
    fun importOpmlSaysThereIsNoFilePicker() {
        val vm = DiscoverViewModel(env.deps)
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides noPicker) {
                PodplayerTheme(DarkTokens) { DiscoverScreen(vm, onOpenShow = {}) }
            }
        }
        compose.onNodeWithText(resources.getString(R.string.discover_import_opml)).performClick()
        compose.onNodeWithText(resources.getString(R.string.no_file_picker)).assertExists()
    }
}
