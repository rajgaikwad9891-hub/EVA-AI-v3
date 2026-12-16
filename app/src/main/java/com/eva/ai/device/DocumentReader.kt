package com.eva.ai.device

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Result of reading a user-selected document (PDF or plain text/code/CSV/JSON).
 * - For PDFs: [inlineBase64] + [mimeType] ("application/pdf") is passed natively to Gemini.
 * - For text files: [extractedText] is injected into the prompt so Gemini, Groq, and Local LLM all read it.
 */
data class AttachedDoc(
    val fileName: String,
    val mimeType: String,
    val inlineBase64: String? = null,
    val extractedText: String? = null
)

object DocumentReader {
    private const val MAX_PDF_BYTES = 8 * 1024 * 1024 // 8 MB safety cap for mobile memory
    private const val MAX_TEXT_CHARS = 18_000

    suspend fun read(ctx: Context, uri: Uri): Result<AttachedDoc> = withContext(Dispatchers.IO) {
        try {
            val cr = ctx.contentResolver
            val name = queryName(ctx, uri) ?: "document"
            val rawMime = cr.getType(uri) ?: guessMime(name)

            if (rawMime == "application/pdf" || name.endsWith(".pdf", ignoreCase = true)) {
                val bytes = cr.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("Couldn't open PDF file."))
                if (bytes.isEmpty()) return@withContext Result.failure(IllegalStateException("PDF file is empty."))
                if (bytes.size > MAX_PDF_BYTES) {
                    return@withContext Result.failure(IllegalStateException("PDF is larger than 8 MB. Please pick a smaller file."))
                }
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                return@withContext Result.success(
                    AttachedDoc(fileName = name, mimeType = "application/pdf", inlineBase64 = b64)
                )
            }

            // Text / Markdown / CSV / JSON / Code files
            val text = cr.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val buf = CharArray(MAX_TEXT_CHARS)
                val n = reader.read(buf)
                if (n <= 0) "" else String(buf, 0, n)
            } ?: return@withContext Result.failure(IllegalStateException("Couldn't read that file."))

            if (text.isBlank()) return@withContext Result.failure(IllegalStateException("That file appears to be empty."))
            Result.success(AttachedDoc(fileName = name, mimeType = rawMime, extractedText = text))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to read file: ${e.message ?: "unknown error"}"))
        }
    }

    private fun queryName(ctx: Context, uri: Uri): String? {
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun guessMime(name: String): String = when {
        name.endsWith(".pdf", true) -> "application/pdf"
        name.endsWith(".json", true) -> "application/json"
        name.endsWith(".csv", true) -> "text/csv"
        name.endsWith(".md", true) -> "text/markdown"
        else -> "text/plain"
    }
}
