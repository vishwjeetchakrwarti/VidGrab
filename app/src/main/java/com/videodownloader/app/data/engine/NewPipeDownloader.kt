package com.videodownloader.app.data.engine

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.TimeUnit

/**
 * HTTP transport for NewPipe Extractor using OkHttp.
 * All extraction calls go through this downloader.
 */
class NewPipeDownloader private constructor() : Downloader() {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    override fun execute(request: Request): Response {
        val builder = okhttp3.Request.Builder()
            .url(request.url())

        // Add headers
        request.headers()?.forEach { (key, values) ->
            values.forEach { value ->
                builder.addHeader(key, value)
            }
        }

        // Set method and body
        val body = request.dataToSend()
        when (request.httpMethod()) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "POST" -> builder.post((body ?: ByteArray(0)).toRequestBody())
            else -> builder.method(request.httpMethod(), body?.toRequestBody())
        }

        val okResponse = client.newCall(builder.build()).execute()
        val responseBody = okResponse.body?.string() ?: ""
        val latestUrl = okResponse.request.url.toString()

        return Response(
            okResponse.code,
            okResponse.message,
            okResponse.headers.toMultimap(),
            responseBody,
            latestUrl,
        )
    }

    companion object {
        val INSTANCE: NewPipeDownloader by lazy { NewPipeDownloader() }
    }
}
