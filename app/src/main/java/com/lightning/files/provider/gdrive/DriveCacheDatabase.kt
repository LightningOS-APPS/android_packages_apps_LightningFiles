/*
 * Copyright (c) 2026 LightningOS
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.lightning.files.provider.gdrive

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class DriveFileEntity(
    val accountUuid: String,
    val fileId: String,
    val parentId: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val modifiedTime: Long,
    val md5Checksum: String?
) {
    val isFolder: Boolean
        get() = mimeType == DriveRestClient.MIME_FOLDER

    val isWorkspaceDocument: Boolean
        get() = mimeType.startsWith(DriveRestClient.MIME_GOOGLE_APPS_PREFIX) && !isFolder
}

data class DriveAccountStateEntity(
    val accountUuid: String,
    val startPageToken: String
)

interface DriveFileDao {
    fun getById(accountUuid: String, fileId: String): DriveFileEntity?
    fun getByParentAndName(accountUuid: String, parentId: String, name: String): DriveFileEntity?
    fun listByParent(accountUuid: String, parentId: String): List<DriveFileEntity>
    fun upsertAll(entities: List<DriveFileEntity>)
    fun upsert(entity: DriveFileEntity)
    fun deleteByParent(accountUuid: String, parentId: String)
    fun deleteById(accountUuid: String, fileId: String)
    fun deleteAccountFiles(accountUuid: String)
    fun getAccountState(accountUuid: String): DriveAccountStateEntity?
    fun saveAccountState(state: DriveAccountStateEntity)
    fun deleteAccountState(accountUuid: String)
}

class DriveCacheDatabase private constructor(
    context: Context
) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION), DriveFileDao {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS drive_files (
                accountUuid TEXT NOT NULL,
                fileId TEXT NOT NULL,
                parentId TEXT NOT NULL,
                name TEXT NOT NULL,
                mimeType TEXT NOT NULL,
                size INTEGER NOT NULL,
                modifiedTime INTEGER NOT NULL,
                md5Checksum TEXT,
                PRIMARY KEY (accountUuid, fileId)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_drive_files_parent_name " +
                "ON drive_files(accountUuid, parentId, name)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_drive_files_parent " +
                "ON drive_files(accountUuid, parentId)"
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS drive_account_state (
                accountUuid TEXT PRIMARY KEY,
                startPageToken TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS drive_files")
        db.execSQL("DROP TABLE IF EXISTS drive_account_state")
        onCreate(db)
    }

    fun driveFileDao(): DriveFileDao = this

    override fun getById(accountUuid: String, fileId: String): DriveFileEntity? {
        readableDatabase.rawQuery(
            "SELECT * FROM drive_files WHERE accountUuid = ? AND fileId = ? LIMIT 1",
            arrayOf(accountUuid, fileId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toEntity() else null
        }
    }

    override fun getByParentAndName(
        accountUuid: String,
        parentId: String,
        name: String
    ): DriveFileEntity? {
        readableDatabase.rawQuery(
            "SELECT * FROM drive_files WHERE accountUuid = ? AND parentId = ? AND name = ? LIMIT 1",
            arrayOf(accountUuid, parentId, name)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toEntity() else null
        }
    }

    override fun listByParent(accountUuid: String, parentId: String): List<DriveFileEntity> {
        val list = mutableListOf<DriveFileEntity>()
        readableDatabase.rawQuery(
            "SELECT * FROM drive_files WHERE accountUuid = ? AND parentId = ?",
            arrayOf(accountUuid, parentId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list += cursor.toEntity()
            }
        }
        return list
    }

    override fun upsertAll(entities: List<DriveFileEntity>) {
        if (entities.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (entity in entities) {
                db.insertWithOnConflict(
                    "drive_files", null, entity.toValues(), SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun upsert(entity: DriveFileEntity) {
        writableDatabase.insertWithOnConflict(
            "drive_files", null, entity.toValues(), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    override fun deleteByParent(accountUuid: String, parentId: String) {
        writableDatabase.delete(
            "drive_files",
            "accountUuid = ? AND parentId = ?",
            arrayOf(accountUuid, parentId)
        )
    }

    override fun deleteById(accountUuid: String, fileId: String) {
        writableDatabase.delete(
            "drive_files",
            "accountUuid = ? AND fileId = ?",
            arrayOf(accountUuid, fileId)
        )
    }

    override fun deleteAccountFiles(accountUuid: String) {
        writableDatabase.delete("drive_files", "accountUuid = ?", arrayOf(accountUuid))
    }

    override fun getAccountState(accountUuid: String): DriveAccountStateEntity? {
        readableDatabase.rawQuery(
            "SELECT * FROM drive_account_state WHERE accountUuid = ? LIMIT 1",
            arrayOf(accountUuid)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return DriveAccountStateEntity(
                accountUuid = cursor.getString(cursor.getColumnIndexOrThrow("accountUuid")),
                startPageToken = cursor.getString(cursor.getColumnIndexOrThrow("startPageToken"))
            )
        }
    }

    override fun saveAccountState(state: DriveAccountStateEntity) {
        val cv = ContentValues().apply {
            put("accountUuid", state.accountUuid)
            put("startPageToken", state.startPageToken)
        }
        writableDatabase.insertWithOnConflict(
            "drive_account_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    override fun deleteAccountState(accountUuid: String) {
        writableDatabase.delete("drive_account_state", "accountUuid = ?", arrayOf(accountUuid))
    }

    private fun DriveFileEntity.toValues(): ContentValues = ContentValues().apply {
        put("accountUuid", accountUuid)
        put("fileId", fileId)
        put("parentId", parentId)
        put("name", name)
        put("mimeType", mimeType)
        put("size", size)
        put("modifiedTime", modifiedTime)
        put("md5Checksum", md5Checksum)
    }

    private fun Cursor.toEntity(): DriveFileEntity = DriveFileEntity(
        accountUuid = getString(getColumnIndexOrThrow("accountUuid")),
        fileId = getString(getColumnIndexOrThrow("fileId")),
        parentId = getString(getColumnIndexOrThrow("parentId")),
        name = getString(getColumnIndexOrThrow("name")),
        mimeType = getString(getColumnIndexOrThrow("mimeType")),
        size = getLong(getColumnIndexOrThrow("size")),
        modifiedTime = getLong(getColumnIndexOrThrow("modifiedTime")),
        md5Checksum = getString(getColumnIndexOrThrow("md5Checksum"))
    )

    companion object {
        private const val DB_NAME = "gdrive_cache.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: DriveCacheDatabase? = null

        fun getInstance(context: Context): DriveCacheDatabase {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: DriveCacheDatabase(context).also { instance = it }
            }
        }
    }
}
