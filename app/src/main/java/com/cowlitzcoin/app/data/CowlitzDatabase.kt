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
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface CowlitzDao {
    @Query("SELECT * FROM inventory ORDER BY name COLLATE NOCASE")
    fun observeInventory(): Flow<List<InventoryItem>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addInventoryItem(item: InventoryItem)

    @Query("SELECT * FROM sessions WHERE isActive = 1 LIMIT 1")
    fun observeActiveSession(): Flow<Session?>

    @Query("SELECT * FROM sessions ORDER BY startedAt DESC")
    fun observeSessions(): Flow<List<Session>>

    @Query("SELECT * FROM sessions WHERE isActive = 1 LIMIT 1")
    suspend fun getActiveSession(): Session?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: Session)

    @Query("UPDATE sessions SET savedAt = :savedAt WHERE isActive = 1")
    suspend fun saveActiveSession(savedAt: Long = System.currentTimeMillis())

    @Query("UPDATE sessions SET isActive = 0, savedAt = COALESCE(savedAt, :savedAt) WHERE isActive = 1")
    suspend fun closeActiveSession(savedAt: Long)

    @Transaction
    suspend fun startNewSession(session: Session) {
        closeActiveSession(session.startedAt)
        insertSession(session)
    }

    @Query("SELECT * FROM sales ORDER BY soldAt DESC")
    fun observeSales(): Flow<List<Sale>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addSale(sale: Sale): Long

    @Query("UPDATE sales SET itemScreenshotPath = :path WHERE id = :id")
    suspend fun updateSaleItemScreenshotPath(id: Long, path: String)

    @Query("SELECT * FROM pending_sales ORDER BY capturedAt DESC")
    fun observePendingSales(): Flow<List<PendingSale>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addPendingSale(sale: PendingSale): Long

    @Query("UPDATE pending_sales SET itemScreenshotPath = :path WHERE id = :id")
    suspend fun updatePendingSaleItemScreenshotPath(id: Long, path: String)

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
    entities = [InventoryItem::class, Sale::class, PendingSale::class, DetectionRecord::class, Session::class],
    version = 6,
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
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS sessions (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, startedAt INTEGER NOT NULL, savedAt INTEGER, isActive INTEGER NOT NULL)")
                database.execSQL("ALTER TABLE sales ADD COLUMN sessionId TEXT NOT NULL DEFAULT 'session_initial'")
                database.execSQL("ALTER TABLE pending_sales ADD COLUMN sessionId TEXT NOT NULL DEFAULT 'session_initial'")
                database.execSQL("INSERT INTO sessions (id, name, startedAt, savedAt, isActive) VALUES ('session_initial', 'First Session', " + System.currentTimeMillis() + ", NULL, 1)")
            }
        }
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sales ADD COLUMN itemScreenshotPath TEXT")
                database.execSQL("ALTER TABLE pending_sales ADD COLUMN itemScreenshotPath TEXT")
            }
        }
        @Volatile private var INSTANCE: CowlitzDatabase? = null

        fun get(context: Context): CowlitzDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CowlitzDatabase::class.java,
                    "cowlitz_coin.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6).build().also { INSTANCE = it }
            }
    }
}
