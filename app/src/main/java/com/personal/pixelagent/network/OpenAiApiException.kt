package com.personal.pixelagent.network

import java.io.IOException

class OpenAiApiException(
    val statusCode: Int,
    val endpoint: String,
    val responseBody: String,
    message: String = "OpenAI API returned HTTP $statusCode at $endpoint."
) : IOException(message)
