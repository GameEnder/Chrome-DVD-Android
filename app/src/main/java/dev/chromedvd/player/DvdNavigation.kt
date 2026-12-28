package dev.chromedvd.player


interface DvdCopyProgressListener {
    fun onDvdCopyPhase(phase: String)
    fun onDvdCopyProgress(fileName: String, copiedBytes: Long, totalBytes: Long)
}

/** Native DVD helpers used alongside LibVLC's DVD reader. */
object DvdNavigation {
    init {
        System.loadLibrary("dvdnav_jni")
    }

    external fun nativeLibraryVersion(): String

    /** Persistent libdvdnav session which reads DVD sectors from the USB drive. */
    external fun nativeOpenNavigationSession(source: UsbMassStorageDrive, capacityBlocks: Long): Long
    /** Raw, seekable USB sector source consumed by VLC's built-in dvdnav demuxer. */
    external fun nativeOpenRawDiscSession(source: UsbMassStorageDrive, capacityBlocks: Long): Long
    external fun nativeCreateRawDiscMedia(vlcInstance: Long, session: Long, hardwareDecode: Boolean): Long
    external fun nativeRawDiscDiagnostics(session: Long): String
    external fun nativeCancelRawDiscSession(session: Long)
    external fun nativeCloseRawDiscSession(session: Long)
    /** Create stock LibVLC media backed by the interactive libdvdnav stream. */
    external fun nativeCreateCallbackMedia(vlcInstance: Long, session: Long): Long
    /** Attach the callback-backed media with LibVLC's public native player API. */
    external fun nativeSetCallbackMediaOnPlayer(player: Long, callbackMedia: Long): Boolean
    external fun nativeReleaseCallbackMedia(callbackMedia: Long)
    /** action: up=0, down=1, left=2, right=3, select=4, menu=5, next=6, previous=7. */
    external fun nativeNavigationAction(session: Long, action: Int): String
    external fun nativeCurrentHighlightArea(session: Long): IntArray?
    external fun nativeNavigationDiagnostics(session: Long): String
    external fun nativeCancelNavigationSession(session: Long)
    external fun nativeCloseNavigationSession(session: Long)

    /** CSS key primitive used by the USB MMC authentication handshake. */
    external fun nativeCssCrypt(type: Int, variant: Int, challenge: ByteArray): ByteArray?
    external fun nativeCssDecryptDiscKeyStructure(structure: ByteArray, busKey: ByteArray): ByteArray?
    external fun nativeCssDecryptTitleKey(encryptedKey: ByteArray, busKey: ByteArray, discKey: ByteArray): ByteArray?

    /** Check the exact native open() path VLC/libdvdcss will use for a live VOB proxy. */
    external fun nativeProbeVobPath(path: String, proxyFd: Int): String

    /** Configure LibVLC's bundled libdvdcss before it opens a file-backed DVD. */
    external fun configureCss(cacheDirectory: String): Boolean

    external fun nativeSetVlcLogFile(instance: Long, path: String): Boolean
    external fun nativeCloseVlcLogFile(instance: Long)
    external fun nativeFlushVlcLogFile(instance: Long)
    /** Set crop geometry on the active LibVLC player; null restores its default crop. */
    external fun nativeSetCropGeometry(player: Long, geometry: String?): Boolean

    /** Read and stage DVD navigation files; VOB content is exposed through live seekable USB streams. */
    fun stageUsbDvd(source: UsbMassStorageDrive, targetDirectory: String, listener: DvdCopyProgressListener, capacityBlocks: Long): String =
        nativeStageUsbDvd(source, targetDirectory, listener, capacityBlocks)

    private external fun nativeStageUsbDvd(
        source: UsbMassStorageDrive,
        targetDirectory: String,
        listener: DvdCopyProgressListener,
        capacityBlocks: Long,
    ): String

    /** Keep the USB DVD reader and one VOB file open for VLC's seekable file reads. */
    external fun nativeOpenUsbVob(
        source: UsbMassStorageDrive,
        capacityBlocks: Long,
        title: Int,
        menuVob: Boolean,
        part: Int,
    ): Long

    external fun nativeUsbVobSize(handle: Long): Long
    external fun nativeReadUsbVob(handle: Long, offset: Long, size: Int): ByteArray?
    external fun nativeCloseUsbVob(handle: Long)
}
