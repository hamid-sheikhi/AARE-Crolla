package net.prototux.aare.carlife

import android.util.Log
import net.prototux.aare.DiagLog

/** Bridges CarLife protocol diagnostics into AARE's [DiagLog] and Android Logcat. */
internal object CarLifeLog {
    fun d(tag: String, message: String) {
        Log.d("CarLife:$tag", message)
    }

    fun i(tag: String, message: String) {
        Log.i("CarLife:$tag", message)
        DiagLog.add("CarLife/$tag: $message")
    }

    fun w(tag: String, message: String) {
        Log.w("CarLife:$tag", message)
        DiagLog.add("CarLife/$tag WARN: $message")
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        Log.e("CarLife:$tag", message, throwable)
        val suffix = throwable?.let { " (${it.javaClass.simpleName}: ${it.message.orEmpty()})" }.orEmpty()
        DiagLog.add("CarLife/$tag ERROR: $message$suffix")
    }
}
