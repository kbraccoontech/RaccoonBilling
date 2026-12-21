package io.github.kbraccoontech.raccoonbilling.core

import android.util.Log
import io.github.kbraccoontech.raccoonbilling.spi.BillingLogger
import io.github.kbraccoontech.raccoonbilling.spi.LogLevel

/**
 * `ClassName: functionName: State: details`. Callers must never pass a purchase token / order id.
 */
internal class BillingLog(private val sink: BillingLogger?, private val logcat: Boolean) {
    fun d(msg: String) = emit(LogLevel.DEBUG, msg)
    fun i(msg: String) = emit(LogLevel.INFO, msg)
    fun w(msg: String) = emit(LogLevel.WARN, msg)
    fun e(msg: String) = emit(LogLevel.ERROR, msg)

    private fun emit(level: LogLevel, msg: String) {
        sink?.let { runCatching { it.log(level, msg) } }
        if (logcat) {
            when (level) {
                LogLevel.DEBUG -> Log.d(TAG, msg)
                LogLevel.INFO -> Log.i(TAG, msg)
                LogLevel.WARN -> Log.w(TAG, msg)
                LogLevel.ERROR -> Log.e(TAG, msg)
            }
        }
    }

    companion object {
        const val TAG = "TAG_BILLING"
        val Silent = BillingLog(null, false)
    }
}
