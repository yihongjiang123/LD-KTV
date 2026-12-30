package com.ld.ktv.net

/** 带 HTTP 状态码的网络异常，便于把失败原因分类成用户能看懂的提示。 */
class HttpError(val code: Int) : Exception("HTTP $code")
