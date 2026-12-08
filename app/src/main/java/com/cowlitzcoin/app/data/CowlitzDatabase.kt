package com.cowlitzcoin.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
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

    @Query("SELECT COALESCE(SUM(soldPriceCents), 0) FROM sales")
    fun observeRevenueCents(): Flow<Long>

    @Query("SELECT COALESCE(SUM(soldPriceCents - costCents), 0) FROM sales")
    fun observeProfitCents(): Flow<Long>
}

@Database(
    entities = [InventoryItem::class, Sale::class, PendingSale::class],
    version = 1,
    exportSchema = false
)
abstract class CowlitzDatabase : RoomDatabase() {
    abstract fun dao(): CowlitzDao

    companion object {
        @Volatile private var INSTANCE: CowlitzDatabase? = null

        fun get(context: Context): CowlitzDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CowlitzDatabase::class.java,
                    "cowlitz_coin.db"
                ).build().also { INSTANCE = it }
            }
    }
}
