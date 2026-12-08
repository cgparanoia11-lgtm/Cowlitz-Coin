package com.cowlitzcoin.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "inventory")
data class InventoryItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val category: String = "",
    val purchaseCostCents: Long,
    val quantity: Int = 1,
    val notes: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "sales")
data class Sale(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val description: String,
    val buyer: String = "",
    val platform: String,
    val soldPriceCents: Long,
    val costCents: Long = 0,
    val inventoryItemId: Long? = null,
    val groupId: String? = null,
    val soldAt: Long = System.currentTimeMillis(),
    @androidx.room.ColumnInfo(defaultValue = "'MANUAL'") val saleType: String = "MANUAL",
    val screenshotPath: String? = null
)

@Entity(tableName = "pending_sales")
data class PendingSale(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val description: String,
    val buyer: String = "",
    val platform: String,
    val soldPriceCents: Long,
    val capturedAt: Long = System.currentTimeMillis(),
    val sourceNote: String = "",
    val screenshotPath: String? = null,
    @androidx.room.ColumnInfo(defaultValue = "''") val detectionKey: String = "",
    @androidx.room.ColumnInfo(defaultValue = "'MANUAL'") val saleType: String = "MANUAL"
)

@Entity(tableName = "detected_events")
data class DetectionRecord(
    @androidx.room.PrimaryKey val detectionKey: String,
    val detectedAt: Long = System.currentTimeMillis()
)
