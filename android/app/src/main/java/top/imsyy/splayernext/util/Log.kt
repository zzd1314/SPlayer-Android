package top.imsyy.splayernext.util

import android.util.Log as AndroidLog

/** 统一日志前缀，便于 `adb logcat -s SPlayer` 过滤 */
object Log {
    private const val TAG = "SPlayer"

    fun d(tag: String, message: String) = AndroidLog.d(TAG, "[$tag] $message")

    fun i(tag: String, message: String) = AndroidLog.i(TAG, "[$tag] $message")

    fun w(tag: String, message: String) = AndroidLog.w(TAG, "[$tag] $message")

    fun e(tag: String, message: String, error: Throwable? = null) =
        AndroidLog.e(TAG, "[$tag] $message", error)
}
