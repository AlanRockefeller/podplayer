/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * SBX-1: in the merged manifest of either build, only MainActivity may be started by other apps without a
 * permission. Compose's ui-tooling added an exported PreviewActivity to the debug build the owner uses daily, which
 * any app could use to run any composable in Podplayer's window, the Developer screen included.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class) // so Robolectric doesn't start the real app around the test
class ExportedActivitiesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun onlyMainActivityIsOpenToOtherApps() {
        val activities = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_ACTIVITIES).activities.orEmpty()
        val open = activities.filter { it.exported && it.permission == null }.map { it.name }
        assertEquals(listOf(MainActivity::class.java.name), open)
    }
}
