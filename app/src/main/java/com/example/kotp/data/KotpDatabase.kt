package com.example.kotp.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [DecodedDocumentEntity::class],
    version = 1,
    exportSchema = false
)
abstract class KotpDatabase : RoomDatabase() {
    abstract fun decodedDocumentDao(): DecodedDocumentDao

    companion object {
        @Volatile
        private var INSTANCE: KotpDatabase? = null

        fun getInstance(context: Context): KotpDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    KotpDatabase::class.java,
                    "kotp_local.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
