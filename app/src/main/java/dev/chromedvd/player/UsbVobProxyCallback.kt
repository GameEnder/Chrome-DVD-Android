package dev.chromedvd.player

import android.os.ProxyFileDescriptorCallback
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException

/** Seekable file-descriptor adapter that reads DVD VOB sectors from the USB drive on demand. */
class UsbVobProxyCallback(
    private val name: String,
    nativeHandle: Long,
    private val sizeBytes: Long,
    private val onDiagnostic: (String) -> Unit,
) : ProxyFileDescriptorCallback() {
    private var handle = nativeHandle
    private var readCalls = 0L
    private var bytesRead = 0L
    private var lastOffset = -1L
    private var lastFailure: String? = null

    @Synchronized
    override fun onGetSize(): Long = sizeBytes

    @Synchronized
    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        if (handle == 0L) throw ErrnoException("DVD VOB read", OsConstants.EBADF)
        readCalls++
        lastOffset = offset
        val firstRead = readCalls == 1L
        if (firstRead) onDiagnostic("Live VOB read started name=$name offset=$offset requested=$size")
        try {
            val bytes = DvdNavigation.nativeReadUsbVob(handle, offset, size)
                ?: throw IOException("Native USB VOB reader returned no data")
            bytes.copyInto(data, endIndex = bytes.size)
            bytesRead += bytes.size
            if (firstRead) onDiagnostic("Live VOB read completed name=$name offset=$offset returned=${bytes.size}")
            return bytes.size
        } catch (error: Exception) {
            lastFailure = "offset=$offset size=$size ${error.message ?: error.javaClass.simpleName}"
            onDiagnostic("Live VOB read failed name=$name $lastFailure")
            throw ErrnoException("DVD VOB read: ${error.message ?: error.javaClass.simpleName}", OsConstants.EIO)
        }
    }

    @Synchronized
    fun diagnosticSummary(): String =
        "$name size=$sizeBytes reads=$readCalls bytesRead=$bytesRead lastOffset=$lastOffset" +
            (lastFailure?.let { " lastFailure='$it'" } ?: "")

    @Synchronized
    override fun onRelease() {
        if (handle == 0L) return
        DvdNavigation.nativeCloseUsbVob(handle)
        handle = 0L
    }

    fun closeNow() = onRelease()
}
