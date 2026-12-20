/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.cache

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room.databaseBuilder
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/**
 * Independent Room database holding only derived subtitle translation data:
 * `subtitle_cache_scope`, `subtitle_cache_entry` and `subtitle_timeline_cache`.
 *
 * It is deliberately separate from `AppDatabase` (`newpipe.db`): it never joins user data, is
 * not part of the user database backup, and can be cleared or recreated without touching
 * subscriptions, playlists or watch history. The cache is derived data, so schema changes may
 * use destructive migration; bump [DATABASE_VERSION] when the schema changes.
 */
@Database(
    entities = [
        SubtitleCacheScopeEntity::class,
        SubtitleCacheEntryEntity::class,
        SubtitleCacheTimelineEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class SubtitleCacheDatabase : RoomDatabase() {
    abstract fun subtitleTranslationDao(): SubtitleTranslationDao

    companion object {
        const val DATABASE_NAME: String = "subtitle_cache.db"
        const val DATABASE_VERSION: Int = 1

        @Volatile
        private var instance: SubtitleCacheDatabase? = null

        /**
         * Returns the process-wide cache database for [context]'s application context. The
         * database is opened lazily on first use and never on the main thread (all DAO
         * functions are suspending).
         */
        fun getInstance(context: Context): SubtitleCacheDatabase {
            return instance ?: synchronized(this) {
                instance ?: build(context.applicationContext).also { instance = it }
            }
        }

        private fun build(context: Context): SubtitleCacheDatabase {
            return databaseBuilder(
                context,
                SubtitleCacheDatabase::class.java,
                DATABASE_NAME
            )
                .setDriver(BundledSQLiteDriver())
                .fallbackToDestructiveMigration(true)
                .build()
        }
    }
}
