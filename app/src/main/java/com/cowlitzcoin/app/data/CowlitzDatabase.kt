package com.cowlitzcoin.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface CowlitzDao {
    @Query("SELECT * FROM inventory ORDER BY name COLLATE NOCASE")
    fun observeInventory(): Flow<List<InventoryItem>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addInventoryItem(item: InventoryItem)

    @Query("SELECT * FROM sales ORDER BY soldAt DESC")
    fun observeSales(): Flow<List<Sale>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addSale(sale: Sale)

    @Query("SELECT * FROM pending_sales ORDER BY capturedAt DESC")
    fun observePendingSales(): Flow<List<PendingSale>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addPendingSale(sale: PendingSale)

    @Query("DELETE FROM pending_sales WHERE id = :id")
    suspend fun deletePendingSale(id: Long)

    @Query("UPDATE pending_sales SET soldPriceCents = :priceCents WHERE id = :id")
    suspend fun updatePendingSalePrice(id: Long, priceCents: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun registerDetection(record: DetectionRecord): Long

    @Query("SELECT COALESCE(SUM(soldPriceCents), 0) FROM sales")
    fun observeRevenueCents(): Flow<Long>

    @Query("SELECT COALESCE(SUM(soldPriceCents - costCents), 0) FROM sales")
    fun observeProfitCents(): Flow<Long>
}

@Database(
    entities = [InventoryItem::class, Sale::class, PendingSale::class, DetectionRecord::class],
    version = 4,
    exportSchema = false
)
abstract class CowlitzDatabase : RoomDatabase() {
    abstract fun dao(): CowlitzDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE pending_sales ADD COLUMN screenshotPath TEXT")
                database.execSQL("ALTER TABLE pending_sales ADD COLUMN detectionKey TEXT NOT NULL DEFAULT ''")
                database.execSQL("CREATE TABLE IF NOT EXISTS detected_events (detectionKey TEXT NOT NULL PRIMARY KEY, detectedAt INTEGER NOT NULL)")
            }
        }
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sales ADD COLUMN saleType TEXT NOT NULL DEFAULT 'MANUAL'")
                database.execSQL("ALTER TABLE pending_sales ADD COLUMN saleType TEXT NOT NULL DEFAULT 'MANUAL'")
            }
        }
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sales ADD COLUMN screenshotPath TEXT")
            }
        }
        @Volatile private var INSTANCE: CowlitzDatabase? = null

        fun get(context: Context): CowlitzDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CowlitzDatabase::class.java,
                    "cowlitz_coin.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build().also { INSTANCE = it }
            }
    }
}
