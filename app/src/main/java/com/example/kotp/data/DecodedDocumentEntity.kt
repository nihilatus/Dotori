package com.example.kotp.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.kotp.protocol.CellMode

@Entity(tableName = "decoded_documents")
data class DecodedDocumentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val filename: String,
    val markdownContent: String,
    val rawSizeBytes: Int,
    val sha256PrefixHex: String,
    val cellModeCode: Int,
    val totalPages: Int,
    val rsCorrectedBytes: Int,
    val createdAtMillis: Long = System.currentTimeMillis()
) {
    val cellMode: CellMode
        get() = CellMode.fromCode(cellModeCode) ?: CellMode.GOLDEN
}
