package com.example.kotp.data

import kotlinx.coroutines.flow.Flow

class DocumentRepository(private val dao: DecodedDocumentDao) {
    val allDocuments: Flow<List<DecodedDocumentEntity>> = dao.observeAll()

    suspend fun getById(id: Long): DecodedDocumentEntity? = dao.getById(id)

    suspend fun save(doc: DecodedDocumentEntity): Long = dao.insert(doc)

    suspend fun deleteById(id: Long) = dao.deleteById(id)
}
