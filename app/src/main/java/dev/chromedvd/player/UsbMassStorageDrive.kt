package dev.chromedvd.player

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** USB mass-storage SCSI/Bulk-Only-Transport reader used by the native DVD input. */
class UsbMassStorageDrive(context: Context, val device: UsbDevice) : Closeable {
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val usbInterface: UsbInterface = findMassStorageInterface(device)
        ?: throw IOException("USB device has no mass-storage bulk interface")
    private val bulkIn: UsbEndpoint = findEndpoint(UsbConstants.USB_DIR_IN)
    private val bulkOut: UsbEndpoint = findEndpoint(UsbConstants.USB_DIR_OUT)
    private val connection: UsbDeviceConnection = manager.openDevice(device)
        ?: throw IOException("ChromeOS could not open the shared USB drive")
    private val tagSequence = AtomicInteger(1)
    @Volatile private var closed = false
    private var cssAgid = -1
    private var cssBusKey: ByteArray? = null
    private var cssDiscKey: ByteArray? = null
    private var cssAuthenticatedAtMs = 0L
    @Volatile private var cssTitleKeyDiagnostic = "No title-key request has been made"
    @Volatile private var transportRecoveryDiagnostic: String? = null

    init {
        if (!connection.claimInterface(usbInterface, true)) {
            connection.close()
            throw IOException("Could not claim USB mass-storage interface ${usbInterface.id}")
        }
    }

    fun readCapacityBlocks(): Long {
        val response = execute(byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), 8, "READ CAPACITY(10)")
        if (response.size < 8) throw IOException("READ CAPACITY returned ${response.size} bytes")
        val lastBlock = readBe32(response, 0)
        val blockSize = readBe32(response, 4)
        if (blockSize != DVD_SECTOR_SIZE.toLong()) {
            throw IOException("Unsupported DVD block size $blockSize (expected $DVD_SECTOR_SIZE)")
        }
        return lastBlock + 1
    }

    /** Ask an optical drive to stop and eject its current medium (SCSI START STOP UNIT). */
    @Synchronized
    fun ejectMedium(): String {
        if (closed) throw IOException("USB drive is closed")
        execute(byteArrayOf(0x1b, 0, 0, 0, 0x02, 0), 0, "START STOP UNIT eject")
        return "START STOP UNIT with LOEJ=1 and START=0 completed"
    }

    fun inquiry(): ByteArray = execute(byteArrayOf(0x12, 0, 0, 0, 96, 0), 96, "INQUIRY")

    fun testUnitReady(): String {
        var lastError: IOException? = null
        var lastRetryReason = "unknown"
        for (attempt in 1..MEDIA_CHANGE_RETRIES) {
            try {
                execute(byteArrayOf(0, 0, 0, 0, 0, 0), 0, "TEST UNIT READY")
                return if (attempt == 1) "DVD drive ready on first TEST UNIT READY" else
                    "DVD drive ready after transient readiness retry attempt=$attempt reason=$lastRetryReason"
            } catch (error: IOException) {
                lastError = error
                val detail = error.message.orEmpty()
                val mediaChanged = detail.contains("senseKey=0x6", ignoreCase = true) &&
                    detail.contains("ASC=0x28", ignoreCase = true)
                val becomingReady = detail.contains("senseKey=0x2", ignoreCase = true) &&
                    detail.contains("ASC=0x04", ignoreCase = true) &&
                    detail.contains("ASCQ=0x01", ignoreCase = true)
                val retryReason = when {
                    mediaChanged -> "disc change"
                    becomingReady -> "drive becoming ready"
                    else -> null
                }
                if (retryReason == null || attempt == MEDIA_CHANGE_RETRIES) {
                    if (retryReason != null) {
                        throw IOException("DVD drive did not become ready after $retryReason ($attempt attempts): $detail", error)
                    }
                    throw error
                }
                lastRetryReason = retryReason
                try {
                    Thread.sleep(MEDIA_CHANGE_RETRY_DELAY_MS)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Interrupted while waiting for the DVD drive ($retryReason)", interrupted)
                }
            }
        }
        throw lastError ?: IOException("DVD drive did not become ready")
    }

    /** Perform the DVD CSS host/drive authentication exchange over MMC key commands. */
    @Synchronized
    fun authenticateCss(): String = authenticateCss(includeDiscKey = true)

    /** A title-key request needs a fresh bus key without another disc-key read. */
    @Synchronized
    private fun authenticateCss(includeDiscKey: Boolean): String {
        val invalidatedAgids = invalidateStaleCssAgids()
        if (!includeDiscKey && cssDiscKey == null) {
            throw IOException("Cannot establish a title-key session before recovering the CSS disc key")
        }
        val agidData = reportKey(0, 8, 0)
        if (agidData.size < 8) throw IOException("REPORT KEY AGID returned ${agidData.size} bytes")
        val agid = (agidData[7].toInt() ushr 6) and 0x03
        val hostChallenge = ByteArray(10) { it.toByte() }
        val challengePayload = ByteArray(16)
        challengePayload[1] = 14
        for (index in hostChallenge.indices) challengePayload[4 + 9 - index] = hostChallenge[index]
        sendKey(1, agid, challengePayload)

        val key1Data = reportKey(2, 12, agid)
        if (key1Data.size < 9) throw IOException("REPORT KEY1 returned ${key1Data.size} bytes")
        val driveKey1 = ByteArray(5) { index -> key1Data[8 - index] }
        var variant = -1
        for (candidate in 0 until 32) {
            val calculated = DvdNavigation.nativeCssCrypt(0, candidate, hostChallenge)
                ?: throw IOException("CSS key calculation failed")
            if (calculated.contentEquals(driveKey1)) { variant = candidate; break }
        }
        if (variant < 0) throw IOException("DVD drive CSS authentication failed: no matching key variant")

        val driveChallengeData = reportKey(1, 16, agid)
        if (driveChallengeData.size < 14) throw IOException("REPORT KEY challenge returned ${driveChallengeData.size} bytes")
        val driveChallenge = ByteArray(10) { index -> driveChallengeData[13 - index] }
        val key2 = DvdNavigation.nativeCssCrypt(1, variant, driveChallenge)
            ?: throw IOException("CSS key calculation failed")
        val busChallenge = driveKey1 + key2
        val busKey = DvdNavigation.nativeCssCrypt(2, variant, busChallenge)
            ?: throw IOException("CSS bus-key calculation failed")
        val key2Payload = ByteArray(12)
        key2Payload[1] = 10
        for (index in key2.indices) key2Payload[4 + 4 - index] = key2[index]
        sendKey(3, agid, key2Payload)
        val discKey = if (includeDiscKey) {
            val discKeyStructure = readDiscKeyStructure(agid)
            if (discKeyStructure.size < DVD_DISC_KEY_STRUCTURE_SIZE) {
                throw IOException("READ DVD STRUCTURE returned ${discKeyStructure.size} bytes for the disc key")
            }
            val structurePayload = discKeyStructure.copyOfRange(4, minOf(discKeyStructure.size, 2052))
            DvdNavigation.nativeCssDecryptDiscKeyStructure(structurePayload, busKey)
        } else {
            cssDiscKey
        }
        // ASF is a drive-wide REPORT KEY format-5 query; the AGID field is reserved.
        val authenticationStatus = reportKey(5, 8, 0)
        if (authenticationStatus.size < 8) {
            throw IOException("REPORT KEY authentication status returned ${authenticationStatus.size} bytes")
        }
        val authenticated = (authenticationStatus[7].toInt() and 0x01) != 0
        if (!authenticated) {
            throw IOException("DVD drive did not set CSS Authentication Success Flag after disc-key exchange (AGID=$agid, variant=$variant)")
        }
        // Reading the disc-key structure can invalidate its AGID. Retain the
        // recovered disc key but require a new bus-key session for title keys.
        cssAgid = if (includeDiscKey) -1 else agid
        cssBusKey = busKey
        if (includeDiscKey) cssDiscKey = discKey
        cssAuthenticatedAtMs = if (includeDiscKey) 0L else System.nanoTime() / 1_000_000L
        return "CSS authentication verified by drive ASF=1 (AGID=$agid, variant=$variant); " +
            if (discKey != null && includeDiscKey) "disc key recovered; title-key requests will establish a fresh bus-key session; staleAgidsInvalidated=$invalidatedAgids"
            else if (discKey != null) "fresh bus-key session established for title-key request; staleAgidsInvalidated=$invalidatedAgids"
            else "disc key unavailable; libdvdcss title recovery fallback remains enabled; staleAgidsInvalidated=$invalidatedAgids"
    }

    /** Fetch a title key directly from the drive using MMC REPORT KEY format 4. */
    @Synchronized
    fun readCssTitleKey(lba: Long): ByteArray? {
        if (closed || lba < 0 || lba > 0xffff_ffffL) {
            cssTitleKeyDiagnostic = "REPORT KEY format=4 skipped: drive closed or LBA out of range ($lba)"
            return null
        }
        val ageMs = System.nanoTime() / 1_000_000L - cssAuthenticatedAtMs
        if (cssAgid !in 0..3 || cssBusKey == null || cssDiscKey == null || ageMs > CSS_SESSION_REFRESH_AGE_MS) {
            val refresh = try { authenticateCss(includeDiscKey = false) }
            catch (error: IOException) {
                cssTitleKeyDiagnostic = "CSS authentication refresh before REPORT KEY format=4 failed: ${error.message}"
                return null
            }
            cssTitleKeyDiagnostic = "CSS authentication refreshed before REPORT KEY format=4; $refresh"
        }

        fun requestTitleKey(): ByteArray {
            val cdb = ByteArray(12)
            cdb[0] = 0xa4.toByte() // REPORT KEY
            putBe32(cdb, 2, lba)
            putBe16(cdb, 8, 12)
            cdb[10] = (4 or (cssAgid shl 6)).toByte() // title key format
            return execute(cdb, 12, "REPORT KEY title LBA=$lba")
        }

        var response: ByteArray
        try {
            response = requestTitleKey()
        } catch (firstError: IOException) {
            val detail = firstError.message.orEmpty()
            val keyNotEstablished = detail.contains("ASC=0x6f", ignoreCase = true) &&
                detail.contains("ASCQ=0x02", ignoreCase = true)
            if (!keyNotEstablished) {
                cssTitleKeyDiagnostic = "REPORT KEY format=4 LBA=$lba failed: $detail"
                return null
            }
            try {
                authenticateCss(includeDiscKey = false)
                response = requestTitleKey()
                cssTitleKeyDiagnostic = "REPORT KEY format=4 LBA=$lba succeeded after refreshing CSS authentication"
            } catch (retryError: IOException) {
                cssTitleKeyDiagnostic = "REPORT KEY format=4 LBA=$lba failed after fresh CSS authentication: " +
                    (retryError.message ?: retryError.javaClass.simpleName)
                return null
            }
        }
        if (response.size < 10) {
            cssTitleKeyDiagnostic = "REPORT KEY format=4 LBA=$lba returned only ${response.size} bytes"
            return null
        }
        val encrypted = response.copyOfRange(5, 10)
        if (encrypted.all { it == 0.toByte() }) {
            cssTitleKeyDiagnostic = "REPORT KEY format=4 LBA=$lba succeeded but returned an empty title key"
            return null
        }
        val bus = cssBusKey ?: run { cssTitleKeyDiagnostic = "CSS bus key unavailable after REPORT KEY"; return null }
        val disc = cssDiscKey ?: run { cssTitleKeyDiagnostic = "CSS disc key unavailable after REPORT KEY"; return null }
        val clear = DvdNavigation.nativeCssDecryptTitleKey(encrypted, bus, disc)
        cssTitleKeyDiagnostic = if (clear != null) "REPORT KEY format=4 recovered a title key at scrambled-sector LBA=$lba"
            else "REPORT KEY format=4 LBA=$lba returned data that did not decrypt with the recovered disc key"
        return clear
    }

    fun lastCssTitleKeyDiagnostic(): String = cssTitleKeyDiagnostic

    fun lastTransportRecoveryDiagnostic(): String? = transportRecoveryDiagnostic

    /** Complete the CSS bus-key exchange by requesting the protected disc-key structure. */
    private fun readDiscKeyStructure(agid: Int): ByteArray {
        val cdb = ByteArray(12)
        cdb[0] = 0xad.toByte() // READ DVD STRUCTURE
        cdb[7] = 0x02 // Disc key structure
        putBe16(cdb, 8, DVD_DISC_KEY_STRUCTURE_SIZE)
        cdb[10] = (agid shl 6).toByte()
        return execute(cdb, DVD_DISC_KEY_STRUCTURE_SIZE, "READ DVD STRUCTURE disc key AGID=$agid")
    }

    /** Release AGIDs left allocated by an earlier app process or failed handshake. */
    private fun invalidateStaleCssAgids(): Int {
        var invalidated = 0
        for (agid in 0..3) {
            val cdb = ByteArray(12)
            cdb[0] = 0xa4.toByte() // REPORT KEY, invalidate AGID format
            cdb[10] = (0x3f or (agid shl 6)).toByte()
            try {
                execute(cdb, 0, "INVALIDATE AGID $agid")
                invalidated++
            } catch (_: IOException) {
                // Drives reject invalidation for AGIDs that are not currently allocated.
            }
        }
        return invalidated
    }

    private fun reportKey(format: Int, allocationLength: Int, agid: Int): ByteArray {
        val cdb = ByteArray(12)
        cdb[0] = 0xa4.toByte() // REPORT KEY
        putBe16(cdb, 8, allocationLength)
        cdb[10] = (format or (agid shl 6)).toByte()
        return execute(cdb, allocationLength, "REPORT KEY format=$format")
    }

    private fun sendKey(format: Int, agid: Int, payload: ByteArray) {
        val cdb = ByteArray(12)
        cdb[0] = 0xa3.toByte() // SEND KEY
        putBe16(cdb, 8, payload.size)
        cdb[10] = (format or (agid shl 6)).toByte()
        execute(cdb, payload.size, "SEND KEY format=$format", payload)
    }

    /** Return [blockCount] consecutive raw 2048-byte DVD sectors starting at [lba]. */
    @Synchronized
    fun readSectors(lba: Long, blockCount: Int): ByteArray {
        if (closed) throw IOException("USB drive is closed")
        if (lba < 0 || lba > 0xffff_ffffL) throw IOException("DVD sector address is out of range: $lba")
        if (blockCount <= 0) return ByteArray(0)
        val cdb = ByteArray(12)
        cdb[0] = 0xa8.toByte() // READ(12)
        putBe32(cdb, 2, lba)
        putBe32(cdb, 6, blockCount.toLong())
        return execute(cdb, Math.multiplyExact(blockCount, DVD_SECTOR_SIZE), "READ(12) LBA=$lba blocks=$blockCount")
    }

    private fun execute(cdb: ByteArray, transferLength: Int, label: String, dataOut: ByteArray? = null): ByteArray {
        var attempt = 1
        while (true) {
            try {
                return executeOnce(cdb, transferLength, label, dataOut)
            } catch (error: IOException) {
                val detail = error.message.orEmpty()
                if (!detail.contains("bulkTransfer=", ignoreCase = true)) throw error

                val recovery = try {
                    resetBulkOnlyTransport()
                    "USB Bulk-Only Transport reset and endpoint-halt recovery succeeded after $label"
                } catch (recoveryError: IOException) {
                    "USB Bulk-Only Transport recovery after $label failed: ${recoveryError.message}"
                }
                transportRecoveryDiagnostic = recovery

                // SEND KEY mutates CSS authentication state, so never replay it
                // behind the caller's back. Read-only SCSI commands are safe to
                // repeat once after resetting a wedged BOT endpoint.
                val mayRetry = !label.startsWith("SEND KEY", ignoreCase = true) && attempt == 1
                if (!recovery.endsWith("succeeded after $label")) {
                    throw IOException("$detail; $recovery", error)
                }
                if (!mayRetry) {
                    throw IOException(
                        "$detail; $recovery${if (label.startsWith("SEND KEY", ignoreCase = true)) "; CSS command was not replayed" else "; retry exhausted"}",
                        error,
                    )
                }
                attempt++
            }
        }
    }

    private fun executeOnce(cdb: ByteArray, transferLength: Int, label: String, dataOut: ByteArray? = null): ByteArray {
        val tag = tagSequence.getAndIncrement()
        val cbw = ByteArray(31)
        cbw[0] = 'U'.code.toByte(); cbw[1] = 'S'.code.toByte()
        cbw[2] = 'B'.code.toByte(); cbw[3] = 'C'.code.toByte()
        putLe32(cbw, 4, tag.toLong())
        putLe32(cbw, 8, transferLength.toLong())
        cbw[12] = if (transferLength > 0 && dataOut == null) 0x80.toByte() else 0
        cbw[13] = 0 // LUN zero
        cbw[14] = cdb.size.toByte()
        cdb.copyInto(cbw, 15)
        transferFully(bulkOut, cbw, 5_000, label, "CBW")

        if (dataOut != null) {
            if (dataOut.size != transferLength) throw IOException("$label payload length mismatch")
            transferFully(bulkOut, dataOut, 5_000, label, "data")
        }
        val data = ByteArray(if (dataOut == null) transferLength else 0)
        var offset = 0
        var shortDataTransfer = false
        while (offset < data.size) {
            val requested = minOf(MAX_BULK_TRANSFER, data.size - offset)
            val received = connection.bulkTransfer(bulkIn, data, offset, requested, DATA_TIMEOUT_MS)
            if (received <= 0) throw IOException("$label data read failed at $offset/${data.size} (bulkTransfer=$received)")
            offset += received
            if (received < requested) {
                // A short USB packet terminates a BOT data-in phase. Read the
                // CSW next so SCSI can report CHECK CONDITION and its residue.
                shortDataTransfer = true
                break
            }
        }

        val csw = ByteArray(13)
        transferFully(bulkIn, csw, 5_000, label, "CSW")
        if (csw[0] != 'U'.code.toByte() || csw[1] != 'S'.code.toByte() ||
            csw[2] != 'B'.code.toByte() || csw[3] != 'S'.code.toByte()
        ) throw IOException("$label returned an invalid BOT status signature")
        if (readLe32(csw, 4) != tag) throw IOException("$label BOT status tag mismatch")
        val residue = readLe32(csw, 8).toLong() and 0xffff_ffffL
        val status = csw[12].toInt() and 0xff
        if (status != 0) {
            val sense = if (label != "REQUEST SENSE") requestSenseDescription() else null
            val senseText = sense?.let { "; $it" } ?: ""
            throw IOException("$label SCSI status=$status residue=$residue$senseText")
        }
        if (shortDataTransfer || residue != 0L) {
            throw IOException("$label ended with a short data phase: received=$offset/$transferLength residue=$residue")
        }
        if (residue > data.size) throw IOException("$label returned invalid residue $residue")
        return data
    }

    private fun requestSenseDescription(): String? = try {
        val sense = execute(byteArrayOf(0x03, 0, 0, 0, 18, 0), 18, "REQUEST SENSE")
        if (sense.size < 14) "REQUEST SENSE returned only ${sense.size} bytes"
        else {
            val key = sense[2].toInt() and 0x0f
            val asc = sense[12].toInt() and 0xff
            val ascq = sense[13].toInt() and 0xff
            "senseKey=0x${key.toString(16)} ASC=0x${asc.toString(16).padStart(2, '0')} ASCQ=0x${ascq.toString(16).padStart(2, '0')}"
        }
    } catch (error: Exception) {
        "REQUEST SENSE failed: ${error.message ?: error.javaClass.simpleName}"
    }

    private fun transferFully(endpoint: UsbEndpoint, bytes: ByteArray, timeout: Int, label: String, phase: String) {
        var offset = 0
        while (offset < bytes.size) {
            val sent = connection.bulkTransfer(endpoint, bytes, offset, bytes.size - offset, timeout)
            if (sent <= 0) throw IOException("$label $phase failed at $offset/${bytes.size} (bulkTransfer=$sent)")
            offset += sent
        }
    }

    /** Recover BOT after the device stalls or times out while returning a CSW. */
    private fun resetBulkOnlyTransport() {
        val resetResult = connection.controlTransfer(
            0x21, // USB class, interface recipient, host to device
            0xff, // Mass Storage Reset
            0,
            usbInterface.id,
            null,
            0,
            5_000,
        )
        if (resetResult < 0) throw IOException("Mass Storage Reset request failed (controlTransfer=$resetResult)")
        clearEndpointHalt(bulkIn)
        clearEndpointHalt(bulkOut)
    }

    private fun clearEndpointHalt(endpoint: UsbEndpoint) {
        val result = connection.controlTransfer(
            0x02, // USB standard, endpoint recipient, host to device
            0x01, // CLEAR_FEATURE
            0, // ENDPOINT_HALT
            endpoint.address,
            null,
            0,
            5_000,
        )
        if (result < 0) throw IOException("Could not clear halt on USB endpoint 0x${endpoint.address.toString(16)} (controlTransfer=$result)")
    }

    private fun findEndpoint(direction: Int): UsbEndpoint {
        for (index in 0 until usbInterface.endpointCount) {
            val endpoint = usbInterface.getEndpoint(index)
            if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK && endpoint.direction == direction) return endpoint
        }
        throw IOException("USB mass-storage interface is missing a bulk endpoint")
    }

    override fun close() {
        if (closed) return
        closed = true
        try { connection.releaseInterface(usbInterface) } catch (_: Exception) { }
        connection.close()
    }

    companion object {
        const val DVD_SECTOR_SIZE = 2048
        private const val DVD_DISC_KEY_STRUCTURE_SIZE = 2052
        private const val MAX_BULK_TRANSFER = 16 * 1024
        private const val DATA_TIMEOUT_MS = 10_000
        private const val MEDIA_CHANGE_RETRIES = 8
        private const val MEDIA_CHANGE_RETRY_DELAY_MS = 500L
        private const val CSS_SESSION_REFRESH_AGE_MS = 5_000L

        fun findMassStorageInterface(device: UsbDevice): UsbInterface? {
            for (index in 0 until device.interfaceCount) {
                val intf = device.getInterface(index)
                if (intf.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE) continue
                val hasBulkIn = (0 until intf.endpointCount).any {
                    val ep = intf.getEndpoint(it)
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN
                }
                val hasBulkOut = (0 until intf.endpointCount).any {
                    val ep = intf.getEndpoint(it)
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT
                }
                if (hasBulkIn && hasBulkOut) return intf
            }
            return null
        }

        private fun putLe32(destination: ByteArray, offset: Int, value: Long) {
            destination[offset] = value.toByte()
            destination[offset + 1] = (value ushr 8).toByte()
            destination[offset + 2] = (value ushr 16).toByte()
            destination[offset + 3] = (value ushr 24).toByte()
        }

        private fun putBe32(destination: ByteArray, offset: Int, value: Long) {
            destination[offset] = (value ushr 24).toByte()
            destination[offset + 1] = (value ushr 16).toByte()
            destination[offset + 2] = (value ushr 8).toByte()
            destination[offset + 3] = value.toByte()
        }

        private fun putBe16(destination: ByteArray, offset: Int, value: Int) {
            destination[offset] = (value ushr 8).toByte()
            destination[offset + 1] = value.toByte()
        }

        private fun readLe32(source: ByteArray, offset: Int): Int =
            (source[offset].toInt() and 0xff) or
                ((source[offset + 1].toInt() and 0xff) shl 8) or
                ((source[offset + 2].toInt() and 0xff) shl 16) or
                ((source[offset + 3].toInt() and 0xff) shl 24)

        private fun readBe32(source: ByteArray, offset: Int): Long =
            ((source[offset].toLong() and 0xff) shl 24) or
                ((source[offset + 1].toLong() and 0xff) shl 16) or
                ((source[offset + 2].toLong() and 0xff) shl 8) or
                (source[offset + 3].toLong() and 0xff)
    }
}
