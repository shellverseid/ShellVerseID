package com.jarves.mh.runtime.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One user-imported `.gguf` model living in the app's private storage. */
data class LocalModel(
    /** File name, e.g. `qwen2.5-1.5b-instruct-q4_k_m.gguf`. */
    val name: String,
    /** Absolute path inside the app's `files/models` directory. */
    val path: String,
    val sizeBytes: Long,
    /** Parsed header metadata; only filled when requested (see [LocalModelStore.listModels]). */
    val metadata: GgufMetadata? = null,
) {
    /** Display name: the metadata model name when present, else the file name without `.gguf`. */
    val displayName: String
        get() = metadata?.modelName?.takeIf { it.isNotBlank() }
            ?: name.removeSuffix(".gguf").removeSuffix(".GGUF")
}

/** Import failure with a message safe to show to the user. */
class LocalModelImportException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Manages the GGUF models the user imported themselves, stored under
 * `files/models` in app-private storage. There is deliberately no built-in
 * catalog and no download source: this store only imports (via the system
 * file picker / SAF), lists, selects, and deletes the user's own files.
 *
 * The active-model choice lives in [LocalGgufPreferences]; pass the same
 * instance the bridge uses, or rely on the default (both wrap the same
 * `local_gguf` SharedPreferences file, so they stay consistent either way).
 */
class LocalModelStore(
    context: Context,
    private val preferences: LocalGgufPreferences = LocalGgufPreferences(context),
) {
    private val appContext: Context = context.applicationContext

    /** Serializes imports so unique-name selection cannot race a concurrent import. */
    private val importMutex = Mutex()

    /** Directory holding imported models; created on first use. */
    val modelsDir: File
        get() = File(appContext.filesDir, MODELS_DIR_NAME).apply { mkdirs() }

    /**
     * All imported `.gguf` models, sorted by file name. With
     * [includeMetadata] each file's GGUF header is parsed too (reads the
     * metadata section, which can be a few MB with the tokenizer vocabulary —
     * call off the main thread).
     */
    fun listModels(includeMetadata: Boolean = false): List<LocalModel> {
        val files = modelsDir.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .map { file ->
                LocalModel(
                    name = file.name,
                    path = file.absolutePath,
                    sizeBytes = file.length(),
                    metadata = if (includeMetadata) GgufFile.parseMetadata(file) else null,
                )
            }
    }

    /**
     * The currently selected model, or null when none is selected or the file
     * is gone (a stale selection is cleared so the UI does not keep offering
     * a model that no longer exists).
     */
    fun activeModel(includeMetadata: Boolean = false): LocalModel? {
        val path = preferences.activeModelPath ?: return null
        val file = File(path)
        if (!isInsideModelsDir(file) || !file.isFile) {
            preferences.activeModelPath = null
            return null
        }
        return LocalModel(
            name = file.name,
            path = file.absolutePath,
            sizeBytes = file.length(),
            metadata = if (includeMetadata) GgufFile.parseMetadata(file) else null,
        )
    }

    /** Selects the model at [path] (must be an imported model), or clears with null. */
    fun setActiveModel(path: String?): Boolean {
        if (path == null) {
            preferences.activeModelPath = null
            return true
        }
        val file = File(path)
        if (!isInsideModelsDir(file) || !file.isFile) return false
        preferences.activeModelPath = file.absolutePath
        return true
    }

    /**
     * Deletes an imported model. Only files inside [modelsDir] can be
     * deleted through here; deleting the active model clears the selection.
     */
    fun deleteModel(path: String): Boolean {
        val file = File(path)
        if (!isInsideModelsDir(file) || !file.isFile) return false
        val deleted = runCatching { file.delete() }.getOrDefault(false)
        if (deleted && preferences.activeModelPath == file.absolutePath) {
            preferences.activeModelPath = null
        }
        return deleted
    }

    /**
     * Copies the model behind a SAF [uri] into [modelsDir].
     *
     * The GGUF magic/version is validated from the first bytes before the
     * bulk copy and again on the finished file; the copy lands in a
     * temporary `.part` file first and is only renamed into place when
     * complete, so a failed or cancelled import never leaves a half model
     * behind (the partial file is deleted). The file name is sanitized and
     * made unique (`model.gguf`, `model-1.gguf`, …) — importing the same
     * model twice keeps both copies. The imported model is *not* made
     * active automatically; the caller decides.
     *
     * [onProgress] is invoked on the IO dispatcher with bytes copied so far
     * and the total size when the provider reports one (null otherwise).
     * Cancelling the calling coroutine aborts the copy and cleans up.
     */
    suspend fun importModel(
        uri: Uri,
        onProgress: ((copiedBytes: Long, totalBytes: Long?) -> Unit)? = null,
    ): Result<LocalModel> = importMutex.withLock { withContext(Dispatchers.IO) {
        val resolver = appContext.contentResolver
        val (displayName, totalBytes) = queryDisplayNameAndSize(uri)
        if (totalBytes != null && totalBytes > modelsDir.usableSpace) {
            return@withContext Result.failure(
                LocalModelImportException(
                    "Not enough free space for this model " +
                        "(${GgufFile.formatFileSize(totalBytes)} needed, " +
                        "${GgufFile.formatFileSize(modelsDir.usableSpace)} available).",
                ),
            )
        }
        val input = try {
            resolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        } ?: return@withContext Result.failure(
            LocalModelImportException("Could not open the selected file."),
        )

        val finalName = uniqueModelFileName(
            sanitizeModelFileName(displayName),
            listModels().mapTo(mutableSetOf()) { it.name },
        )
        val partialFile = File(modelsDir, "$finalName.part-${UUID.randomUUID()}")
        try {
            input.use { stream ->
                copyValidatingGguf(stream, partialFile, totalBytes, onProgress)
            }
            if (!GgufFile.validate(partialFile)) {
                throw LocalModelImportException("The selected file is not a valid GGUF model.")
            }
            val finalFile = File(modelsDir, finalName)
            if (!partialFile.renameTo(finalFile)) {
                // Same-directory rename should not fail; fall back to copy+delete.
                partialFile.copyTo(finalFile, overwrite = false)
                partialFile.delete()
            }
            Result.success(
                LocalModel(
                    name = finalFile.name,
                    path = finalFile.absolutePath,
                    sizeBytes = finalFile.length(),
                    metadata = GgufFile.parseMetadata(finalFile),
                ),
            )
        } catch (e: CancellationException) {
            partialFile.delete()
            throw e
        } catch (e: LocalModelImportException) {
            partialFile.delete()
            Result.failure(e)
        } catch (e: Exception) {
            partialFile.delete()
            Result.failure(
                LocalModelImportException(
                    "Import failed: ${e.message ?: "could not copy the file"}",
                    e,
                ),
            )
        }
    } }

    /**
     * Streams [input] into [destination], rejecting non-GGUF content from
     * the first bytes instead of after copying gigabytes.
     */
    private suspend fun copyValidatingGguf(
        input: InputStream,
        destination: File,
        totalBytes: Long?,
        onProgress: ((copiedBytes: Long, totalBytes: Long?) -> Unit)?,
    ) {
        val head = ByteArray(8)
        var headRead = 0
        while (headRead < head.size) {
            val n = input.read(head, headRead, head.size - headRead)
            if (n < 0) break
            headRead += n
        }
        if (headRead < head.size || !GgufFile.isGgufHeader(head)) {
            throw LocalModelImportException("The selected file is not a GGUF model.")
        }
        var copied = 0L
        FileOutputStream(destination).use { output ->
            output.write(head)
            copied += head.size
            onProgress?.invoke(copied, totalBytes)
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                copied += n
                onProgress?.invoke(copied, totalBytes)
            }
            output.flush()
        }
        if (copied <= head.size) {
            throw LocalModelImportException("The selected file is empty or truncated.")
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            appContext.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            size = cursor.getLong(sizeIndex).takeIf { it > 0 }
                        }
                    }
                }
        }
        return name to size
    }

    /** Canonical-path containment check, so `..` or symlinks cannot escape [modelsDir]. */
    private fun isInsideModelsDir(file: File): Boolean = runCatching {
        val dir = modelsDir.canonicalFile
        val target = file.canonicalFile
        target.parentFile == dir
    }.getOrDefault(false)

    companion object {
        const val MODELS_DIR_NAME = "models"
        private const val COPY_BUFFER_BYTES = 256 * 1024
    }
}

/**
 * Turns a provider-supplied display name into a safe `.gguf` file name:
 * path separators and control characters are stripped, a missing or foreign
 * extension is replaced with `.gguf`, and an empty result falls back to
 * `model.gguf`. Pure function, unit-tested.
 */
internal fun sanitizeModelFileName(rawName: String?): String {
    val base = rawName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.filter { it.code >= 0x20 && it.code != 0x7F }
        ?.trim()
        ?.trim('.')
        .orEmpty()
    val stem = (if (base.endsWith(".gguf", ignoreCase = true)) {
        base.dropLast(".gguf".length)
    } else {
        base.substringBeforeLast('.', base)
    }).trim()
        .trim('.')
        .take(MAX_MODEL_NAME_STEM)
        .trim()
    return "${stem.ifBlank { "model" }}.gguf"
}

/** `model.gguf` → `model-1.gguf` → `model-2.gguf` … until [existingNames] has no clash. */
internal fun uniqueModelFileName(desiredName: String, existingNames: Set<String>): String {
    if (desiredName !in existingNames) return desiredName
    val stem = desiredName.removeSuffix(".gguf")
    var suffix = 1
    while (true) {
        val candidate = "$stem-$suffix.gguf"
        if (candidate !in existingNames) return candidate
        suffix++
    }
}

private const val MAX_MODEL_NAME_STEM = 120
