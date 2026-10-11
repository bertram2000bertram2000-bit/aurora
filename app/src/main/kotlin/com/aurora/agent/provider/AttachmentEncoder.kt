package com.aurora.agent.provider

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.aurora.agent.model.Attachment
import java.io.ByteArrayOutputStream

/** Turns picked files into request parts. Nothing is size-capped here. */
class AttachmentEncoder(private val context: Context) {

    data class PreparedImage(val mime: String, val source: BlobSource)

    fun raw(a: Attachment): BlobSource = BlobSource.FromUri(context.contentResolver, Uri.parse(a.uri))

    fun readText(a: Attachment): String = try {
        context.contentResolver.openInputStream(Uri.parse(a.uri))?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: throw ApiException(null, "Couldn't open ${a.name}")
    } catch (e: ApiException) {
        throw e
    } catch (e: Exception) {
        throw ApiException(null, "Couldn't read ${a.name}: ${e.message}")
    }

    fun fileAsText(a: Attachment): String = "File: ${a.name}\n```\n${readText(a)}\n```"

    /**
     * Common formats under ~4.5 MB go through untouched. Anything else (HEIC, huge camera shots)
     * is decoded and re-encoded as JPEG, because providers reject those formats or sizes outright.
     */
    fun image(a: Attachment): PreparedImage {
        val mime = a.mime.lowercase()
        if (mime in DIRECT_TYPES && a.sizeBytes in 1L..MAX_DIRECT_BYTES) return PreparedImage(mime, raw(a))
        // Re-encoding a big photo takes a few hundred ms and the same picture goes out with every request of the chat:
        // keep the result (by file and size) instead of decoding it again each time.
        val key = a.uri + "|" + a.sizeBytes
        reencoded.get(key)?.let { return PreparedImage("image/jpeg", BlobSource.FromBytes(it)) }
        val jpeg = reencode(a)
        reencoded.put(key, jpeg)
        return PreparedImage("image/jpeg", BlobSource.FromBytes(jpeg))
    }

    private fun reencode(a: Attachment): ByteArray {
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, Uri.parse(a.uri))) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height).coerceAtLeast(1)
                if (longest > MAX_EDGE) {
                    val scale = MAX_EDGE.toFloat() / longest
                    decoder.setTargetSize(
                        (info.size.width * scale).toInt().coerceAtLeast(1),
                        (info.size.height * scale).toInt().coerceAtLeast(1),
                    )
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: Exception) {
            throw ApiException(null, "Couldn't decode image ${a.name}")
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** "wav" or "mp3" for the OpenAI input_audio part, null for anything else. */
    fun audioFormat(a: Attachment): String? {
        val mime = a.mime.lowercase()
        val ext = a.name.substringAfterLast('.', "").lowercase()
        return when {
            mime in setOf("audio/wav", "audio/x-wav", "audio/wave") || ext == "wav" -> "wav"
            mime in setOf("audio/mpeg", "audio/mp3") || ext == "mp3" -> "mp3"
            else -> null
        }
    }

    private companion object {
        /** Re-encoded pictures, up to about 24 MB, shared by every chat. */
        val reencoded = object : android.util.LruCache<String, ByteArray>(24 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ByteArray): Int = value.size
        }
        val DIRECT_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
        const val MAX_DIRECT_BYTES = 4_500_000L
        const val MAX_EDGE = 2576
    }
}
