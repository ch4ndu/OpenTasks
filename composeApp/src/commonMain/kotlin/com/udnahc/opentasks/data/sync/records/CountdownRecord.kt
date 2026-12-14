package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.data.model.CountingMode
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SmartListVisibility
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class CountdownRecord(
    override val id: String,
    val title: String,
    val targetDate: Long,
    val countdownType: CountdownType,
    val countingMode: CountingMode,
    val reminders: String,
    val recurrenceType: RecurrenceType,
    val recurrenceInterval: Int,
    val recurrenceDaysOfWeek: String,
    val smartListVisibility: SmartListVisibility,
    val isCompleted: Boolean,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord

internal fun CountdownRecord.toCountdown() = Countdown(
    id, title, targetDate, countdownType, countingMode, reminders, recurrenceType, recurrenceInterval,
    recurrenceDaysOfWeek, smartListVisibility, isCompleted,
    isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)

internal fun Countdown.toCountdownRecord() = CountdownRecord(
    id, title, targetDate, countdownType, countingMode, reminders, recurrenceType, recurrenceInterval,
    recurrenceDaysOfWeek, smartListVisibility, isCompleted, isDeleted, createdAt, updatedAt,
)
