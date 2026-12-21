/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipSettings
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.PlaybackSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class ThemeMode(val stored: String) {
    DARK("dark"),
    LIGHT("light"),
    SYSTEM("system"),
    ;

    companion object {
        /** SPEC §12: dark on first launch. */
        val DEFAULT = DARK

        fun fromStored(value: String?): ThemeMode = entries.firstOrNull { it.stored == value } ?: DEFAULT
    }
}

/** How Library shows the subscriptions (SPEC §12: a grid with a list toggle). Stored by name. */
enum class LibraryLayout {
    Grid,
    List,
    ;

    companion object {
        fun fromStored(value: String?): LibraryLayout = entries.firstOrNull { it.name == value } ?: Grid
    }
}

/** Library's order. Stored by name. */
enum class LibrarySort {
    /** A to Z. */
    Title,

    /** The show with the newest episode first. */
    NewestEpisode,

    /** Most recently subscribed first. */
    Subscribed,
    ;

    companion object {
        fun fromStored(value: String?): LibrarySort = entries.firstOrNull { it.name == value } ?: Title
    }
}

/**
 * SPEC §9 clean-up of downloaded files. A day count of 0 means never. Starred, queued and loaded episodes are
 * never deleted whatever these say; [keepStarredDownloaded] also downloads starred episodes that aren't.
 */
data class CleanUpSettings(
    /** Played episodes are deleted this many days after they were finished. */
    val playedDays: Int = 3,
    /** Unplayed downloads are deleted this many days after they finished downloading. */
    val unplayedDays: Int = 14,
    val keepStarredDownloaded: Boolean = false,
) {
    /** A restored backup can hold anything: negative is never, and a year is the most. */
    fun normalized() = copy(playedDays = playedDays.coerceIn(0, MAX_DAYS), unplayedDays = unplayedDays.coerceIn(0, MAX_DAYS))

    companion object {
        const val NEVER = 0
        const val MAX_DAYS = 365
    }
}

/**
 * How often feeds are refreshed in the background (SPEC §8; owner, 2026-11-18: "setting, default to 15 min on wifi
 * and 1h on cellular"). [mobileMinutes] null: never on mobile data, only on Wi-Fi.
 */
data class RefreshSchedule(val wifiMinutes: Int = 15, val mobileMinutes: Int? = 60) {
    /** A restored backup can hold anything: the choices offered, else the default. */
    fun normalized() = RefreshSchedule(
        wifiMinutes = wifiMinutes.takeIf { it in WIFI_CHOICES } ?: DEFAULT.wifiMinutes,
        mobileMinutes = if (mobileMinutes == null) null else mobileMinutes.takeIf { it in MOBILE_CHOICES } ?: DEFAULT.mobileMinutes,
    )

    companion object {
        val DEFAULT = RefreshSchedule()

        /** WorkManager's shortest periodic interval is 15 minutes. */
        val WIFI_CHOICES = listOf(15, 30, 60, 240)
        val MOBILE_CHOICES = listOf(60, 240, 720)

        /** Stored for "never on mobile data". */
        internal const val NEVER = 0
    }
}

/**
 * The owner's settings, in Preferences DataStore. Everything in this store goes into backups and comes back
 * on restore; settings that belong to this phone only live in [DeviceSettings]. A corrupt or unreadable file
 * falls back to the defaults.
 */
class AppSettings(private val store: DataStore<Preferences>) {
    private val data: Flow<Preferences> = store.data.catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }

    val themeMode: Flow<ThemeMode> = data
        .map { ThemeMode.fromStored(it.read<String>(THEME_MODE)) }
        .distinctUntilChanged()

    suspend fun setThemeMode(mode: ThemeMode) {
        store.edit { it[THEME_MODE] = mode.stored }
    }

    val libraryLayout: Flow<LibraryLayout> = data.map { LibraryLayout.fromStored(it.read<String>(LIBRARY_LAYOUT)) }.distinctUntilChanged()

    suspend fun setLibraryLayout(layout: LibraryLayout) {
        store.edit { it[LIBRARY_LAYOUT] = layout.name }
    }

    val librarySort: Flow<LibrarySort> = data.map { LibrarySort.fromStored(it.read<String>(LIBRARY_SORT)) }.distinctUntilChanged()

    suspend fun setLibrarySort(sort: LibrarySort) {
        store.edit { it[LIBRARY_SORT] = sort.name }
    }

    /** SPEC §9: downloads wait for an unmetered network (Wi-Fi) unless the owner turns this off. */
    val downloadsWifiOnly: Flow<Boolean> = data.map { it.read<Boolean>(DOWNLOADS_WIFI_ONLY) ?: true }.distinctUntilChanged()

    suspend fun setDownloadsWifiOnly(wifiOnly: Boolean) {
        store.edit { it[DOWNLOADS_WIFI_ONLY] = wifiOnly }
    }

    /**
     * SPEC §9: the most space downloads may take (default 10 GiB). Read values are clamped too, since a
     * restored backup can hold anything.
     */
    val storageCapBytes: Flow<Long> = data
        .map { (it.read<Long>(STORAGE_CAP_BYTES) ?: DEFAULT_STORAGE_CAP_BYTES).coerceIn(MIN_STORAGE_CAP_BYTES, MAX_STORAGE_CAP_BYTES) }
        .distinctUntilChanged()

    suspend fun setStorageCapBytes(bytes: Long) {
        store.edit { it[STORAGE_CAP_BYTES] = bytes.coerceIn(MIN_STORAGE_CAP_BYTES, MAX_STORAGE_CAP_BYTES) }
    }

    /** SPEC §9: "Download new episodes" for shows subscribed from now on (default off). */
    val autoDownloadNewShows: Flow<Boolean> = data.map { it.read<Boolean>(AUTO_DOWNLOAD_NEW_SHOWS) ?: false }.distinctUntilChanged()

    suspend fun setAutoDownloadNewShows(on: Boolean) {
        store.edit { it[AUTO_DOWNLOAD_NEW_SHOWS] = on }
    }

    /** SPEC §9: auto-downloads' own network rule, separate from [downloadsWifiOnly]; default any connection. */
    val autoDownloadWifiOnly: Flow<Boolean> = data.map { it.read<Boolean>(AUTO_DOWNLOAD_WIFI_ONLY) ?: false }.distinctUntilChanged()

    suspend fun setAutoDownloadWifiOnly(wifiOnly: Boolean) {
        store.edit { it[AUTO_DOWNLOAD_WIFI_ONLY] = wifiOnly }
    }

    /**
     * M2-S2: loudness levelling of downloaded episodes (Settings › Playback). On by default; it applies to an episode
     * once its download is measured.
     */
    val levelLoudness: Flow<Boolean> = data.map { it.read<Boolean>(LEVEL_LOUDNESS) ?: true }.distinctUntilChanged()

    suspend fun setLevelLoudness(on: Boolean) {
        store.edit { it[LEVEL_LOUDNESS] = on }
    }

    /**
     * M2-S5: ad skipping's global settings (Settings › Playback): the mode of shows with none of their own (Off by
     * default) and one switch per category. A mode this version doesn't know reads as Off.
     */
    val adSkip: Flow<AdSkipSettings> = data
        .map { prefs ->
            AdSkipSettings(
                defaultMode = AdSkipMode.fromStored(prefs.read<String>(AD_SKIP_DEFAULT_MODE)) ?: AdSkipMode.Off,
                categories = BreakCategory.entries.filter { category ->
                    prefs.read<Boolean>(adSkipCategoryKey(category)) ?: (category in AdSkipSettings.DEFAULT_CATEGORIES)
                }.toSet(),
            )
        }
        .distinctUntilChanged()

    suspend fun setAdSkipDefaultMode(mode: AdSkipMode) {
        store.edit { it[AD_SKIP_DEFAULT_MODE] = mode.name }
    }

    suspend fun setAdSkipCategory(category: BreakCategory, on: Boolean) {
        store.edit { it[adSkipCategoryKey(category)] = on }
    }

    /** Background refresh intervals, normalized on read. */
    val refreshSchedule: Flow<RefreshSchedule> = data
        .map { prefs ->
            val mobile = prefs.read<Int>(REFRESH_MOBILE_MINUTES)
            RefreshSchedule(
                wifiMinutes = prefs.read<Int>(REFRESH_WIFI_MINUTES) ?: RefreshSchedule.DEFAULT.wifiMinutes,
                mobileMinutes = when (mobile) {
                    null -> RefreshSchedule.DEFAULT.mobileMinutes
                    RefreshSchedule.NEVER -> null
                    else -> mobile
                },
            ).normalized()
        }
        .distinctUntilChanged()

    suspend fun setRefreshSchedule(schedule: RefreshSchedule) {
        val normalized = schedule.normalized()
        store.edit {
            it[REFRESH_WIFI_MINUTES] = normalized.wifiMinutes
            it[REFRESH_MOBILE_MINUTES] = normalized.mobileMinutes ?: RefreshSchedule.NEVER
        }
    }

    /** SPEC §9 clean-up, clamped on read. */
    val cleanUp: Flow<CleanUpSettings> = data
        .map { prefs ->
            val default = CleanUpSettings()
            CleanUpSettings(
                playedDays = prefs.read<Int>(CLEAN_UP_PLAYED_DAYS) ?: default.playedDays,
                unplayedDays = prefs.read<Int>(CLEAN_UP_UNPLAYED_DAYS) ?: default.unplayedDays,
                keepStarredDownloaded = prefs.read<Boolean>(KEEP_STARRED_DOWNLOADED) ?: default.keepStarredDownloaded,
            ).normalized()
        }
        .distinctUntilChanged()

    suspend fun setCleanUp(settings: CleanUpSettings) {
        val clamped = settings.normalized()
        store.edit {
            it[CLEAN_UP_PLAYED_DAYS] = clamped.playedDays
            it[CLEAN_UP_UNPLAYED_DAYS] = clamped.unplayedDays
            it[KEEP_STARRED_DOWNLOADED] = clamped.keepStarredDownloaded
        }
    }

    /** SPEC §10: global speed, skip intervals and rewind-after-pause, clamped on read. */
    val playback: Flow<PlaybackSettings> = data
        .map { prefs ->
            val default = PlaybackSettings()
            PlaybackSettings(
                speed = prefs.read<Float>(PLAYBACK_SPEED) ?: default.speed,
                skipBackSeconds = prefs.read<Int>(SKIP_BACK_SECONDS) ?: default.skipBackSeconds,
                skipForwardSeconds = prefs.read<Int>(SKIP_FORWARD_SECONDS) ?: default.skipForwardSeconds,
                rewindAfterPause = prefs.read<Boolean>(REWIND_AFTER_PAUSE) ?: default.rewindAfterPause,
                rewindSeconds = prefs.read<Int>(REWIND_SECONDS) ?: default.rewindSeconds,
                rewindAfterPauseMinutes = prefs.read<Int>(REWIND_AFTER_PAUSE_MINUTES) ?: default.rewindAfterPauseMinutes,
            ).normalized()
        }
        .distinctUntilChanged()

    suspend fun setPlaybackSpeed(speed: Float) {
        store.edit { it[PLAYBACK_SPEED] = PlaybackSettings.clampSpeed(speed) }
    }

    suspend fun setSkipSeconds(back: Int, forward: Int) {
        val clamped = PlaybackSettings(skipBackSeconds = back, skipForwardSeconds = forward).normalized()
        store.edit {
            it[SKIP_BACK_SECONDS] = clamped.skipBackSeconds
            it[SKIP_FORWARD_SECONDS] = clamped.skipForwardSeconds
        }
    }

    suspend fun setRewindAfterPause(enabled: Boolean, rewindSeconds: Int, afterPauseMinutes: Int) {
        val clamped = PlaybackSettings(rewindSeconds = rewindSeconds, rewindAfterPauseMinutes = afterPauseMinutes).normalized()
        store.edit {
            it[REWIND_AFTER_PAUSE] = enabled
            it[REWIND_SECONDS] = clamped.rewindSeconds
            it[REWIND_AFTER_PAUSE_MINUTES] = clamped.rewindAfterPauseMinutes
        }
    }

    /**
     * Bluetooth audio devices whose automatic Play is ignored (owner, 2026-11-15: per device, off by default). A car
     * that sends Play when it connects is ticked here; nothing else is affected.
     */
    val ignoreAutoPlayDevices: Flow<Set<String>> = data
        .map { prefs -> decodeNames(prefs.read<String>(IGNORE_AUTOPLAY)).toSet() }
        .distinctUntilChanged()

    suspend fun setIgnoreAutoPlay(deviceName: String, ignore: Boolean) {
        val name = cleanDeviceName(deviceName) ?: return
        store.edit { prefs ->
            val current = decodeNames(prefs.read<String>(IGNORE_AUTOPLAY)).toMutableList()
            current.remove(name)
            if (ignore) current += name
            prefs[IGNORE_AUTOPLAY] = encodeNames(current.takeLast(MAX_DEVICES))
        }
    }

    /** Bluetooth audio devices this phone has connected, oldest first, so the owner can pick the car by name. */
    val bluetoothDevices: Flow<List<String>> = data
        .map { prefs -> decodeNames(prefs.read<String>(BLUETOOTH_DEVICES)) }
        .distinctUntilChanged()

    suspend fun rememberBluetoothDevice(deviceName: String) {
        val name = cleanDeviceName(deviceName) ?: return
        store.edit { prefs ->
            val current = decodeNames(prefs.read<String>(BLUETOOTH_DEVICES))
            if (name in current) return@edit
            prefs[BLUETOOTH_DEVICES] = encodeNames((current + name).takeLast(MAX_DEVICES))
        }
    }

    /**
     * Every setting, for a backup. Reads the store itself, not [data]: a read error must fail the backup, not
     * write the display fallback (no settings) into it, which a restore would then apply as "clear everything".
     */
    suspend fun snapshot(): String = PreferencesSnapshot.encode(store.data.first())

    /** Replaces every setting with a backup's. Returns false, changing nothing, if [json] isn't a snapshot. */
    suspend fun restore(json: String): Boolean {
        val entries = PreferencesSnapshot.decode(json) ?: return false
        val restored = PreferencesSnapshot.toPreferences(entries)
        store.edit { prefs ->
            prefs.clear()
            prefs += restored
        }
        return true
    }

    companion object {
        /**
         * A value of the expected type, or null. A restored backup may store any type under any key, and
         * `Preferences.get` would throw on the unchecked cast.
         */
        private inline fun <reified T> Preferences.read(key: Preferences.Key<T>): T? = asMap()[key] as? T

        const val FILE_NAME = "settings.preferences_pb"
        private val IGNORE_AUTOPLAY = stringPreferencesKey("ignore_autoplay_devices")
        private val BLUETOOTH_DEVICES = stringPreferencesKey("bluetooth_devices")
        const val MAX_DEVICES = 30
        const val MAX_DEVICE_NAME = 100

        /**
         * A device name is untrusted (it comes from nearby hardware): control characters and line breaks become
         * spaces, runs of spaces collapse, the length is capped. Null if nothing is left.
         */
        fun cleanDeviceName(raw: String): String? =
            raw.map { if (it.isISOControl()) ' ' else it }.joinToString("")
                .replace(Regex("\\s+"), " ").trim().take(MAX_DEVICE_NAME).ifEmpty { null }

        // One name per line: names can't contain line breaks after cleaning. Plain strings, so backups carry them.
        private fun encodeNames(names: List<String>) = names.joinToString("\n")

        private fun decodeNames(stored: String?): List<String> =
            stored.orEmpty().split('\n').mapNotNull(::cleanDeviceName).distinct().take(MAX_DEVICES)
        private val THEME_MODE = stringPreferencesKey("theme_mode")
        private val LIBRARY_LAYOUT = stringPreferencesKey("library_layout")
        private val LIBRARY_SORT = stringPreferencesKey("library_sort")
        private val DOWNLOADS_WIFI_ONLY = booleanPreferencesKey("downloads_wifi_only")
        private val STORAGE_CAP_BYTES = longPreferencesKey("storage_cap_bytes")
        private val PLAYBACK_SPEED = floatPreferencesKey("playback_speed")
        private val REFRESH_WIFI_MINUTES = intPreferencesKey("refresh_wifi_minutes")
        private val REFRESH_MOBILE_MINUTES = intPreferencesKey("refresh_mobile_minutes")
        private val SKIP_BACK_SECONDS = intPreferencesKey("skip_back_seconds")
        private val SKIP_FORWARD_SECONDS = intPreferencesKey("skip_forward_seconds")
        private val REWIND_AFTER_PAUSE = booleanPreferencesKey("rewind_after_pause")
        private val REWIND_SECONDS = intPreferencesKey("rewind_seconds")
        private val REWIND_AFTER_PAUSE_MINUTES = intPreferencesKey("rewind_after_pause_minutes")
        private val AUTO_DOWNLOAD_NEW_SHOWS = booleanPreferencesKey("auto_download_new_shows")
        private val AUTO_DOWNLOAD_WIFI_ONLY = booleanPreferencesKey("auto_download_wifi_only")
        private val CLEAN_UP_PLAYED_DAYS = intPreferencesKey("clean_up_played_days")
        private val CLEAN_UP_UNPLAYED_DAYS = intPreferencesKey("clean_up_unplayed_days")
        private val KEEP_STARRED_DOWNLOADED = booleanPreferencesKey("keep_starred_downloaded")
        private val LEVEL_LOUDNESS = booleanPreferencesKey("level_loudness")
        private val AD_SKIP_DEFAULT_MODE = stringPreferencesKey("ad_skip_default_mode")

        /** One key per category, by its name (renaming a category needs these keys moved). */
        private fun adSkipCategoryKey(category: BreakCategory) = booleanPreferencesKey("ad_skip_category_" + category.name)

        /**
         * Decimal gigabytes, the unit Android shows sizes in ("35 GB free"): a 10 GB limit reads "10 GB", not the
         * "11 GB" a binary 10 GiB showed on the owner's phone.
         */
        const val GB = 1_000_000_000L
        const val DEFAULT_STORAGE_CAP_BYTES = 10 * GB
        const val MIN_STORAGE_CAP_BYTES = GB / 4
        const val MAX_STORAGE_CAP_BYTES = 1000 * GB

        /** [produceFile] runs on the store's own dispatcher, never on the main thread. */
        fun create(scope: CoroutineScope, produceFile: () -> File): AppSettings = AppSettings(
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = produceFile,
            ),
        )
    }
}
