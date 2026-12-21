/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.db

import android.util.Log
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        FeedEntity::class,
        EpisodeEntity::class,
        MediaFileEntity::class,
        QueueEntryEntity::class,
        PlaybackRecordEntity::class,
        FeedSettingsEntity::class,
        EpisodeActionEntity::class,
        DownloadLogEntity::class,
        RefreshLogEntity::class,
        PositionLogEntity::class,
        FeedPreviousUrlEntity::class,
        ChapterEntity::class,
        ChapterSourceEntity::class,
        LoudnessEntity::class,
        AdSkipEntity::class,
        SoundTemplateEntity::class,
        SoundScanEntity::class,
        SoundMatchEntity::class,
    ],
    version = PodDatabase.VERSION,
    exportSchema = true,
)
abstract class PodDatabase : RoomDatabase() {
    abstract fun feeds(): FeedDao

    abstract fun episodes(): EpisodeDao

    abstract fun mediaFiles(): MediaFileDao

    abstract fun queue(): QueueDao

    abstract fun playback(): PlaybackDao

    abstract fun feedSettings(): FeedSettingsDao

    abstract fun episodeActions(): EpisodeActionDao

    abstract fun logs(): LogDao

    abstract fun downloadRules(): DownloadRulesDao

    abstract fun chapters(): ChapterDao

    abstract fun loudness(): LoudnessDao

    abstract fun soundTemplates(): SoundTemplateDao

    /**
     * Where [RowLimits] reports the reads it repairs or retries (DATA-1): counts and exception types only, never row
     * contents or addresses. Logcat until DataLayer points it at the app log, which the owner reads.
     */
    @Volatile
    internal var rowLimitsLog: (String) -> Unit = { message -> Log.w("RowLimits", message) }

    companion object {
        /**
         * The schema version. Bumping it needs: the exported schema file (written by the build), a migration
         * from the previous version in [Migrations.ALL], and a seed-and-check in MigrationTest.
         */
        const val VERSION = 15

        const val FILE_NAME = "podplayer.db"
    }
}

/**
 * Every migration, oldest first. There is never a destructive fallback: a missing migration is a build
 * failure in SchemaHistoryTest, not data loss on the owner's phone. DatabaseOpener backs up first.
 */
object Migrations {
    /** M1-S7: the position log (SPEC §10). No foreign key on purpose; see [PositionLogEntity]. */
    val V1_TO_V2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `position_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`episodeId` INTEGER NOT NULL, `at` INTEGER NOT NULL, `fromMs` INTEGER NOT NULL, `toMs` INTEGER NOT NULL, " +
                    "`cause` TEXT NOT NULL, `streaming` INTEGER NOT NULL)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_position_log_at` ON `position_log` (`at`)")
        }
    }

    /** M1-S9a: starred episodes (SPEC §7). Existing episodes start unstarred. */
    val V2_TO_V3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `episodes` ADD COLUMN `starred` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `episodes` ADD COLUMN `starredAt` INTEGER")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_episodes_starred_starredAt` ON `episodes` (`starred`, `starredAt`)")
        }
    }

    /** M1-S9b: auto-download per show, and which episodes it already queued (SPEC §9). Everything starts off. */
    val V3_TO_V4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `feed_settings` ADD COLUMN `autoDownloadSince` INTEGER")
            db.execSQL("ALTER TABLE `episodes` ADD COLUMN `autoDownloadedAt` INTEGER")
        }
    }

    /** M1-S17: shows kept aside to play from a preview without subscribing. Every existing show is subscribed. */
    val V4_TO_V5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `feeds` ADD COLUMN `subscribed` INTEGER NOT NULL DEFAULT 1")
        }
    }

    /**
     * DATA-1: no schema change. Cuts down feed and episode rows an older version stored over [RowLimits.MAX_ROW_BYTES]
     * (a hostile feed could store rows too big for Android's CursorWindow, after which every read of them threw).
     */
    val V5_TO_V6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            RowLimits.repair(db)
        }
    }

    /** UI1-4: the addresses a feed had before a 301/308 moved it. Moves made before v7 weren't recorded. */
    val V6_TO_V7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `feed_previous_urls` (`url` TEXT NOT NULL, `feedId` INTEGER NOT NULL, " +
                    "`movedAt` INTEGER NOT NULL, PRIMARY KEY(`url`), FOREIGN KEY(`feedId`) REFERENCES `feeds`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_feed_previous_urls_feedId` ON `feed_previous_urls` (`feedId`)")
        }
    }

    /** M2-S1: chapters from the feed's chapters file and from downloaded files. No episode has any yet. */
    val V7_TO_V8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `chapters` (`episodeId` INTEGER NOT NULL, `source` TEXT NOT NULL, `idx` " +
                    "INTEGER NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER, `title` TEXT, `url` TEXT, `toc` " +
                    "INTEGER NOT NULL, PRIMARY KEY(`episodeId`, `source`, `idx`), FOREIGN KEY(`episodeId`) REFERENCES " +
                    "`episodes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `chapter_sources` (`episodeId` INTEGER NOT NULL, `source` TEXT NOT NULL, " +
                    "`url` TEXT, `etag` TEXT, `lastModified` TEXT, `fileCompletedAt` INTEGER, `attemptAt` INTEGER NOT " +
                    "NULL, `successAt` INTEGER, `problem` TEXT, `chosen` INTEGER NOT NULL, PRIMARY KEY(`episodeId`, " +
                    "`source`), FOREIGN KEY(`episodeId`) REFERENCES `episodes`(`id`) ON UPDATE NO ACTION ON DELETE " +
                    "CASCADE )",
            )
        }
    }

    /**
     * M2-S2: loudness measurements of finished downloads, and each show's loudness setting. Every show starts levelled
     * with no offset; downloads finished before v9 are measured by the catch-up pass.
     */
    val V8_TO_V9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `feed_settings` ADD COLUMN `loudnessOff` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `feed_settings` ADD COLUMN `loudnessOffsetDb` REAL NOT NULL DEFAULT 0")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `loudness` (`episodeId` INTEGER NOT NULL, `completedAt` INTEGER NOT NULL, " +
                    "`integratedLufs` REAL, `samplePeak` REAL, `channels` INTEGER NOT NULL, `sampleRate` INTEGER NOT NULL, " +
                    "`durationMs` INTEGER NOT NULL, `decodeMs` INTEGER NOT NULL, `peakHeapBytes` INTEGER NOT NULL, `decoder` TEXT, " +
                    "`problem` TEXT, `measuredAt` INTEGER NOT NULL, PRIMARY KEY(`episodeId`), FOREIGN KEY(`episodeId`) REFERENCES " +
                    "`media_files`(`episodeId`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
        }
    }

    /** M2-S3: each show's intro and outro skips. Every show starts skipping nothing. */
    val V9_TO_V10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `feed_settings` ADD COLUMN `skipIntroSeconds` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `feed_settings` ADD COLUMN `skipOutroSeconds` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** M2-S4: an episode dismissed from Home's New episodes. Nothing is dismissed yet. */
    val V10_TO_V11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `episodes` ADD COLUMN `dismissedAt` INTEGER")
        }
    }

    /** M2-S5: each show's ad-skip mode (none yet: the global default, Off) and the record of ad skips (none yet). */
    val V11_TO_V12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `feed_settings` ADD COLUMN `adSkipMode` TEXT")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `ad_skips` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `episodeId` INTEGER NOT NULL, " +
                    "`at` INTEGER NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `category` TEXT NOT NULL, " +
                    "`source` TEXT NOT NULL, `skippedBy` TEXT NOT NULL, `undoneAt` INTEGER)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_ad_skips_at` ON `ad_skips` (`at`)")
        }
    }

    /** M2-S6: sounds the owner teaches per show, and where each was found in finished downloads. None yet. */
    val V12_TO_V13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sound_templates` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `feedId` INTEGER NOT NULL, " +
                    "`category` TEXT NOT NULL, `name` TEXT, `pcm` BLOB NOT NULL, `lengthMs` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                    "`sourceEpisodeId` INTEGER, `sourceStartMs` INTEGER, FOREIGN KEY(`feedId`) REFERENCES `feeds`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sound_templates_feedId` ON `sound_templates` (`feedId`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sound_scans` (`episodeId` INTEGER NOT NULL, `templateId` INTEGER NOT NULL, " +
                    "`completedAt` INTEGER NOT NULL, `scannedAt` INTEGER NOT NULL, `audioMs` INTEGER NOT NULL, `cpuMs` INTEGER NOT NULL, " +
                    "`matches` INTEGER NOT NULL, `problem` TEXT, PRIMARY KEY(`episodeId`, `templateId`), FOREIGN KEY(`episodeId`) " +
                    "REFERENCES `media_files`(`episodeId`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`templateId`) " +
                    "REFERENCES `sound_templates`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sound_scans_templateId` ON `sound_scans` (`templateId`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sound_matches` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `episodeId` INTEGER NOT NULL, " +
                    "`templateId` INTEGER NOT NULL, `completedAt` INTEGER NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, " +
                    "`score` REAL NOT NULL, FOREIGN KEY(`episodeId`) REFERENCES `media_files`(`episodeId`) ON UPDATE NO ACTION " +
                    "ON DELETE CASCADE , FOREIGN KEY(`templateId`) REFERENCES `sound_templates`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sound_matches_episodeId_templateId` ON `sound_matches` (`episodeId`, `templateId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sound_matches_templateId` ON `sound_matches` (`templateId`)")
        }
    }

    /**
     * M2-S7: each sound's break rule (none yet), its match threshold (the first one) and corrections (none), and which
     * sound started an ad skip (none of the skips so far named one) and whether it counted as a correction.
     */
    val V13_TO_V14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `sound_templates` ADD COLUMN `rule` TEXT NOT NULL DEFAULT 'None'")
            db.execSQL("ALTER TABLE `sound_templates` ADD COLUMN `ruleEndTemplateId` INTEGER")
            db.execSQL("ALTER TABLE `sound_templates` ADD COLUMN `ruleMinutes` INTEGER")
            db.execSQL("ALTER TABLE `sound_templates` ADD COLUMN `threshold` REAL NOT NULL DEFAULT 0.6")
            db.execSQL("ALTER TABLE `sound_templates` ADD COLUMN `corrections` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `sound_templates` ADD COLUMN `buttonOnlySince` INTEGER")
            db.execSQL("ALTER TABLE `ad_skips` ADD COLUMN `templateId` INTEGER")
            db.execSQL("ALTER TABLE `ad_skips` ADD COLUMN `correctedAt` INTEGER")
        }
    }

    /**
     * PR #37 review: every sound a skip covered (a chapter break a sound made longer, or two sounds' breaks skipped as
     * one), so a correction counts against each. Skips recorded before name at most their first sound.
     */
    val V14_TO_V15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `ad_skips` ADD COLUMN `templateIds` TEXT")
        }
    }

    val ALL: List<Migration> =
        listOf(
            V1_TO_V2, V2_TO_V3, V3_TO_V4, V4_TO_V5, V5_TO_V6, V6_TO_V7, V7_TO_V8, V8_TO_V9, V9_TO_V10, V10_TO_V11, V11_TO_V12, V12_TO_V13,
            V13_TO_V14, V14_TO_V15,
        )
}
