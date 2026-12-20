package net.ballmerlabs.uscatterbrain.db.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

class Migrate30: Migration(29, 30) {
    override fun migrate(db:  SupportSQLiteDatabase) {
        db.execSQL("UPDATE messages SET bundle = NULL")
        db.execSQL("DROP TABLE IF EXISTS bundles")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `bundles` (`id` INTEGER PRIMARY KEY AUTOINCREMENT, `hash` BLOB, " +
                    "`childOne` INTEGER, `childTwo` INTEGER, `key` BLOB NOT NULL, `depth` INTEGER NOT NULL, " +
                    "`text` INTEGER NOT NULL DEFAULT 0, `application` TEXT, `dirty` INTEGER NOT NULL DEFAULT 1, " +
                    "`children` INTEGER NOT NULL DEFAULT -1, " +
                    "FOREIGN KEY(`childOne`) REFERENCES `bundles`(`id`) ON UPDATE CASCADE ON DELETE CASCADE , " +
                    "FOREIGN KEY(`childTwo`) REFERENCES `bundles`(`id`) ON UPDATE CASCADE ON DELETE CASCADE )"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_bundles_hash` ON `bundles` (`hash`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_bundles_childOne_childTwo` ON `bundles` (`childOne`, `childTwo`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bundles_childOne` ON `bundles` (`childOne`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bundles_childTwo` ON `bundles` (`childTwo`)")
        db.execSQL("UPDATE messages SET bundle = NULL")
        db.execSQL("DROP TABLE IF EXISTS bundles")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `bundles` (`id` INTEGER PRIMARY KEY AUTOINCREMENT, `hash` BLOB, " +
                    "`childOne` INTEGER, `childTwo` INTEGER, `key` BLOB NOT NULL, `depth` INTEGER NOT NULL, " +
                    "`text` INTEGER NOT NULL DEFAULT 0, `application` TEXT, `dirty` INTEGER NOT NULL DEFAULT 1, " +
                    "`children` INTEGER NOT NULL DEFAULT -1, " +
                    "FOREIGN KEY(`childOne`) REFERENCES `bundles`(`id`) ON UPDATE CASCADE ON DELETE CASCADE , " +
                    "FOREIGN KEY(`childTwo`) REFERENCES `bundles`(`id`) ON UPDATE CASCADE ON DELETE CASCADE )"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_bundles_hash` ON `bundles` (`hash`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_bundles_childOne_childTwo` ON `bundles` (`childOne`, `childTwo`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bundles_childOne` ON `bundles` (`childOne`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_bundles_childTwo` ON `bundles` (`childTwo`)")
        pending = true
    }

    companion object {
        var pending = false
    }
}