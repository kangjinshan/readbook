package com.readbook.tv.ui.reader

import android.content.Context
import com.readbook.tv.data.api.ApiClient
import com.readbook.tv.data.api.BookNarrationData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ReaderNarrationAssets(context: Context) {
    private val directory = File(context.cacheDir, "book-narration").apply { mkdirs() }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    suspend fun load(bookId: Long, data: BookNarrationData): File {
        val url = ReaderNarrationTimeline.audioUrl(ApiClient.getBaseUrl(), bookId, data) ?: throw IOException("Invalid narration resource")
        val digest = data.audioSha256!!
        val target = File(directory, "$digest.mp3")
        val cached = withContext(Dispatchers.IO) { target.isFile && sha256(target) == digest }
        if (cached) { target.setLastModified(System.currentTimeMillis()); return target }
        return suspendCancellableCoroutine { continuation ->
            val temp = File(directory, UUID.randomUUID().toString() + ".part")
            val request = Request.Builder().url(url).header("Authorization", "Bearer ${ApiClient.getDeviceToken().orEmpty()}").build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel(); temp.delete() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    temp.delete(); if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful || it.body == null) throw IOException("Narration download failed")
                            var size = 0L
                            it.body!!.byteStream().use { input -> temp.outputStream().use { output ->
                                val bytes = ByteArray(65536)
                                while (true) {
                                    if (!continuation.isActive) throw IOException("Cancelled")
                                    val n = input.read(bytes); if (n < 0) break
                                    size += n; if (size > 64L * 1024 * 1024) throw IOException("Narration too large")
                                    output.write(bytes, 0, n)
                                }
                            } }
                            if (size < 12 || sha256(temp) != digest) throw IOException("Narration checksum mismatch")
                        }
                        if (!continuation.isActive) { temp.delete(); return }
                        if (!temp.renameTo(target)) throw IOException("Unable to cache narration")
                        trim(target)
                        if (continuation.isActive) continuation.resume(target)
                    } catch (e: Exception) {
                        temp.delete(); if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val bytes=ByteArray(65536); while(true) {
            val n=input.read(bytes); if(n<0)break;digest.update(bytes,0,n)
        } }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun trim(keep: File) {
        val files = directory.listFiles()?.filter { it.extension == "mp3" }?.sortedBy { it.lastModified() }.orEmpty()
        var total = files.sumOf { it.length() }
        for (file in files) if (file != keep && total > 96L * 1024 * 1024) { total -= file.length(); file.delete() }
    }
}
