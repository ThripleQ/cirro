package com.thripleq.cirro.core.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** 集合缓存库（壳 + 曲目）。当前版本 5，见各 Migration。 */
@Database(
    entities = [CollectionEntity::class, CollectionTrackEntity::class],
    version = 5,
    // 导出每版表结构（app/schemas/*.json）：迁移测试与「代码与真实表是否一致」的
    // 校验都靠它。目录由 KSP 的 room.schemaLocation 指定，见 app/build.gradle.kts。
    exportSchema = true,
)
abstract class CirroDatabase : RoomDatabase() {
    abstract fun collectionDao(): CollectionDao

    companion object {
        const val NAME = "cirro.db"

        /**
         * v1 → v2：`collection` 表加两列。
         *
         * - `subscribed`：歌单/榜单的收藏态。Room 现在是**常态读路径**（不再只是离线兜底），
         *   它渲染的字段就必须齐 —— 缺这一列，首屏和离线都会读回 false，收藏按钮退回空心。
         * - `track_fingerprint`：曲目 id 序列的指纹，判「要不要重新拉」用（见
         *   [com.thripleq.cirro.core.repo.CollectionRefresher]）。旧行取空串 ⇒ 第一次进该
         *   集合会走一次全量把指纹补上，自愈。
         *
         * 必须用 `ALTER TABLE ADD COLUMN` 就地加：不能重建表，否则已有的曲目行会一起丢。
         * （`AppModule` 也没开 `fallbackToDestructiveMigration`，漏写本迁移会直接崩在启动。）
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE collection ADD COLUMN subscribed INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE collection ADD COLUMN track_fingerprint TEXT NOT NULL DEFAULT ''",
                )
            }
        }

        /**
         * v2 → v3：`collection_track` 加两列（`fee` / `albumId`），并把**所有壳的指纹清空**。
         *
         * 加列本身是常规操作（同 [MIGRATION_1_2]，必须 ALTER 就地加，不能重建表）。
         * 清指纹才是这条迁移的重点：老行两列的默认值 `0`/`''` 与「免费歌 / 无归属」
         * 完全同形，而 [com.thripleq.cirro.core.repo.CollectionRefresher] 一旦看到
         * 指纹相同就会**原样复用这些曲目行、连全量都不拉** —— 于是升级后那批缓存集合
         * 会永远画不出徽标。清空指纹 ⇒ 下次进页面必走一次全量，把两列补齐，自愈。
         *
         * 只清指纹、**不删曲目行**：留着的旧曲目仍可先渲染（只是暂时没有徽标），
         * 比让页面先空一下再长出来平滑。
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE collection_track ADD COLUMN fee INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE collection_track ADD COLUMN albumId TEXT NOT NULL DEFAULT ''",
                )
                db.execSQL("UPDATE collection SET track_fingerprint = ''")
            }
        }

        /**
         * v3 → v4：`collection_track` 加 `originalId` / `owned` 列，并清空所有壳的指纹。
         *
         * 同 [MIGRATION_2_3] 的理由：旧曲目行默认值 `''`/`0`，而指纹相同会让刷新器直接复用
         * 旧行，永远补不上 OpenAPI 的 `originalId`（播放缓存键对不上旧缓存）与 `payed`
         * （已购蓝 PAY 徽标）。清空指纹后下次进页面做一次全量，把两列补齐；曲目行仍保留先渲染。
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE collection_track ADD COLUMN originalId TEXT NOT NULL DEFAULT ''",
                )
                db.execSQL(
                    "ALTER TABLE collection_track ADD COLUMN owned INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL("UPDATE collection SET track_fingerprint = ''")
            }
        }

        /**
         * v4 → v5：表结构不变，只清空所有壳的指纹。
         *
         * v4 已按 OpenAPI 的 `songFee` 缓存过一批曲目；OpenAPI 对不可见/已购歌曲会丢
         * 档位（`songFee=0`），这些旧行的 `fee=0` 会一直留在 Room 里，指纹相同就不会
         * 重拉。清指纹后下次进集合做一次全量，用经典 `song/detail` 纠偏后的档位覆盖。
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE collection SET track_fingerprint = ''")
            }
        }
    }
}
