package com.udnahc.opentasks.data.model

import androidx.room.Entity

// Only the timestamp survives a pass. Restart inclusively so tied documents cannot be lost.
@Entity(tableName = "sync_checkpoints", primaryKeys = ["owner", "collection"])
data class SyncCheckpoint(val owner: SyncOwner, val collection: String, val changedAt: String)
