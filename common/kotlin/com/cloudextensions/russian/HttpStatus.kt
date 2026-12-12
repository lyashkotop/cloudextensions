package com.cloudextensions.russian

object HttpStatus {
    const val OK = 200
    const val PARTIAL_CONTENT = 206
    const val SUCCESS_END = 299
    const val FOUND = 302
    const val UNAUTHORIZED = 401
    const val FORBIDDEN = 403
    const val NOT_FOUND = 404
    const val REQUEST_TIMEOUT = 408
    const val GONE = 410
    const val UNSUPPORTED_MEDIA = 415
    const val RANGE_NOT_SATISFIABLE = 416
    const val TOO_MANY_REQUESTS = 429
    const val SERVER_ERROR = 500
    const val UNAVAILABLE = 503
    const val SERVER_ERROR_END = 599
}
