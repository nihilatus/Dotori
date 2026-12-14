package com.example.kotp.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DecodedDocumentDao {
    @Query("SELECT * FROM decoded_documents ORDER BY createdAtMillis DESC")
    fun observeAll(): Flow<List<DecodedDocumentEntity>>

    @Query("SELECT * FROM decoded_documents WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): DecodedDocumentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(doc: DecodedDocumentEntity): Long

    @Query("DELETE FROM decoded_documents WHERE id = :id")
    suspend fun deleteById(id: Long)
}
