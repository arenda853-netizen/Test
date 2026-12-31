package com.smartclicker.app.data.repository

import android.content.Context
import com.smartclicker.app.data.db.ScriptDao
import com.smartclicker.app.data.db.ScriptEntity
import com.smartclicker.app.domain.model.RecordedScript
import com.smartclicker.app.domain.model.ScaleMode
import com.smartclicker.app.domain.model.Script
import com.smartclicker.app.utils.Logger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Репозиторий сценариев: Room + файлы JSON.
 * Потеря данных при process death невозможна: всё сразу пишется в БД/диск.
 */
@Singleton
class ScriptRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ScriptDao,
    private val json: Json
) {
    private val scriptsDir: File
        get() = File(context.filesDir, "scripts").apply { mkdirs() }

    fun observeScripts(): Flow<List<Script>> =
        dao.observeAll().map { list -> list.map { it.toDomain() } }

    fun observeScript(id: Long): Flow<Script?> =
        dao.observeById(id).map { it?.toDomain() }

    suspend fun getScript(id: Long): Script? = withContext(Dispatchers.IO) {
        dao.getById(id)?.toDomain()
    }

    suspend fun getRecordedScript(id: Long): RecordedScript? = withContext(Dispatchers.IO) {
        val entity = dao.getById(id) ?: return@withContext null
        entity.jsonPath?.let { path -> readJsonFile(File(path)) }
    }

    suspend fun saveScript(
        name: String,
        description: String?,
        recorded: RecordedScript,
        tags: List<String>,
        loopDelayMs: Int,
        jitterPx: Int,
        scaleMode: ScaleMode
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val file = File(scriptsDir, "script_$now.json")
        writeJsonFile(file, recorded)
        val entity = ScriptEntity(
            name = name,
            description = description,
            createdAt = now,
            updatedAt = now,
            durationMs = recorded.durationMs,
            gestureCount = recorded.gestureCount,
            tags = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(String.serializer()), tags).takeIf { tags.isNotEmpty() },
            jsonPath = file.absolutePath,
            loopDelayMs = loopDelayMs,
            jitterPx = jitterPx,
            scaleMode = scaleMode.key
        )
        dao.upsert(entity)
    }

    suspend fun updateName(id: Long, newName: String) = withContext(Dispatchers.IO) {
        dao.getById(id)?.let { dao.update(it.copy(name = newName, updatedAt = System.currentTimeMillis())) }
    }

    suspend fun updateFavorite(id: Long, favorite: Boolean) = withContext(Dispatchers.IO) {
        dao.getById(id)?.let { dao.update(it.copy(isFavorite = favorite, updatedAt = System.currentTimeMillis())) }
    }

    suspend fun updateReplaySettings(id: Long, loopDelayMs: Int, jitterPx: Int, scaleMode: ScaleMode) =
        withContext(Dispatchers.IO) {
            dao.getById(id)?.let {
                dao.update(it.copy(loopDelayMs = loopDelayMs, jitterPx = jitterPx, scaleMode = scaleMode.key))
            }
        }

    suspend fun deleteScript(id: Long) = withContext(Dispatchers.IO) {
        dao.getById(id)?.jsonPath?.let { File(it).delete() }
        dao.deleteById(id)
    }

    /** Экспорт JSON в файл (например, в Downloads через SAF — вызывающий код копирует) */
    suspend fun exportJson(id: Long): String? = withContext(Dispatchers.IO) {
        val entity = dao.getById(id) ?: return@withContext null
        entity.jsonPath?.let { File(it).readText() }
    }

    /** Импорт: парсинг JSON с защитой от коррупции */
    suspend fun importFromJson(content: String, name: String): Long? = withContext(Dispatchers.IO) {
        try {
            val recorded = json.decodeFromString(RecordedScript.serializer(), content)
            saveScript(
                name = name,
                description = null,
                recorded = recorded,
                tags = emptyList(),
                loopDelayMs = 0,
                jitterPx = 0,
                scaleMode = ScaleMode.EXACT
            )
        } catch (t: Throwable) {
            Logger.e(com.smartclicker.app.utils.Constants.TAG, "JSON import failed", t)
            null
        }
    }

    private fun writeJsonFile(file: File, recorded: RecordedScript) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(RecordedScript.serializer(), recorded))
        if (!tmp.renameTo(file)) { // атомарная замена
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun readJsonFile(file: File): RecordedScript? = try {
        json.decodeFromString(RecordedScript.serializer(), file.readText())
    } catch (t: Throwable) {
        Logger.e(com.smartclicker.app.utils.Constants.TAG, "Corrupted script JSON: ${file.path}", t)
        null
    }

    private fun ScriptEntity.toDomain(): Script = Script(
        id = id,
        name = name,
        description = description,
        createdAt = createdAt,
        updatedAt = updatedAt,
        durationMs = durationMs,
        gestureCount = gestureCount,
        tags = parseTags(tags),
        loopDelayMs = loopDelayMs,
        jitterPx = jitterPx,
        scaleMode = ScaleMode.fromKey(scaleMode),
        isFavorite = isFavorite,
        jsonPath = jsonPath
    )

    private fun parseTags(raw: String?): List<String> = try {
        if (raw.isNullOrBlank()) emptyList()
        else json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(String.serializer()), raw)
    } catch (t: Throwable) {
        emptyList()
    }
}
