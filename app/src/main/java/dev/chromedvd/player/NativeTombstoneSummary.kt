package dev.chromedvd.player

import java.nio.charset.StandardCharsets

/** Extracts the signal and crashing-thread backtrace from Android's tombstone protobuf. */
object NativeTombstoneSummary {
    private data class Frame(
        val pc: Long = 0,
        val function: String = "",
        val functionOffset: Long = 0,
        val file: String = "",
    )

    private data class ThreadTrace(val id: Int, val name: String, val frames: List<Frame>)

    fun format(bytes: ByteArray): String {
        return try {
            var pid = 0
            var crashTid = 0
            var signalNumber = 0
            var signalName = ""
            var signalCode = ""
            var faultAddress = 0L
            val causes = mutableListOf<String>()
            val threads = mutableListOf<ThreadTrace>()
            val input = ProtoReader(bytes)
            while (!input.exhausted()) {
                val tag = input.readTag()
                val field = tag ushr 3
                when (field) {
                    5 -> pid = input.readVarint().toInt()
                    6 -> crashTid = input.readVarint().toInt()
                    10 -> {
                        val signal = ProtoReader(input.readBytes())
                        while (!signal.exhausted()) {
                            val nestedTag = signal.readTag()
                            when (nestedTag ushr 3) {
                                1 -> signalNumber = signal.readVarint().toInt()
                                2 -> signalName = signal.readString()
                                4 -> signalCode = signal.readString()
                                9 -> faultAddress = signal.readVarint()
                                else -> signal.skip(nestedTag and 7)
                            }
                        }
                    }
                    15 -> {
                        val cause = ProtoReader(input.readBytes())
                        while (!cause.exhausted()) {
                            val nestedTag = cause.readTag()
                            if (nestedTag ushr 3 == 1) causes += cause.readString()
                            else cause.skip(nestedTag and 7)
                        }
                    }
                    16 -> threads += parseThreadMapEntry(input.readBytes())
                    else -> input.skip(tag and 7)
                }
            }

            val crashingThread = threads.firstOrNull { it.id == crashTid }
            buildString {
                append("Native tombstone: pid=$pid tid=$crashTid signal=$signalName($signalNumber)")
                if (signalCode.isNotBlank()) append(" code=$signalCode")
                if (faultAddress != 0L) append(" faultAddress=0x${faultAddress.toString(16)}")
                causes.forEach { append("\nCause: $it") }
                if (crashingThread != null) {
                    append("\nCrashing thread: ${crashingThread.name} (tid=${crashingThread.id})")
                    crashingThread.frames.take(24).forEachIndexed { index, frame ->
                        append("\n#${index.toString().padStart(2, '0')} ")
                        if (frame.pc != 0L) append("pc=0x${frame.pc.toString(16)} ")
                        if (frame.file.isNotBlank()) append(frame.file)
                        if (frame.function.isNotBlank()) {
                            if (frame.file.isNotBlank()) append("!")
                            append(frame.function)
                            if (frame.functionOffset != 0L) append("+0x${frame.functionOffset.toString(16)}")
                        }
                    }
                } else {
                    append("\nCrash thread trace not found; recorded threads=${threads.size}")
                }
            }
        } catch (error: Exception) {
            "Could not decode native tombstone protobuf (${bytes.size} bytes): ${error.message}"
        }
    }

    private fun parseThreadMapEntry(bytes: ByteArray): ThreadTrace {
        val input = ProtoReader(bytes)
        var mapId = 0
        var thread = ThreadTrace(0, "", emptyList())
        while (!input.exhausted()) {
            val tag = input.readTag()
            when (tag ushr 3) {
                1 -> mapId = input.readVarint().toInt()
                2 -> thread = parseThread(input.readBytes())
                else -> input.skip(tag and 7)
            }
        }
        return if (thread.id != 0) thread else thread.copy(id = mapId)
    }

    private fun parseThread(bytes: ByteArray): ThreadTrace {
        val input = ProtoReader(bytes)
        var id = 0
        var name = ""
        val frames = mutableListOf<Frame>()
        while (!input.exhausted()) {
            val tag = input.readTag()
            when (tag ushr 3) {
                1 -> id = input.readVarint().toInt()
                2 -> name = input.readString()
                4 -> frames += parseFrame(input.readBytes())
                else -> input.skip(tag and 7)
            }
        }
        return ThreadTrace(id, name, frames)
    }

    private fun parseFrame(bytes: ByteArray): Frame {
        val input = ProtoReader(bytes)
        var pc = 0L
        var function = ""
        var functionOffset = 0L
        var file = ""
        while (!input.exhausted()) {
            val tag = input.readTag()
            when (tag ushr 3) {
                2 -> pc = input.readVarint()
                4 -> function = input.readString()
                5 -> functionOffset = input.readVarint()
                6 -> file = input.readString()
                else -> input.skip(tag and 7)
            }
        }
        return Frame(pc, function, functionOffset, file)
    }

    private class ProtoReader(private val bytes: ByteArray) {
        private var position = 0
        fun exhausted(): Boolean = position >= bytes.size

        fun readTag(): Int {
            if (exhausted()) return 0
            val tag = readVarint().toInt()
            if (tag == 0) throw IllegalArgumentException("invalid protobuf tag")
            return tag
        }

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (position >= bytes.size) throw IllegalArgumentException("truncated protobuf varint")
                val value = bytes[position++].toInt() and 0xff
                result = result or ((value and 0x7f).toLong() shl shift)
                if ((value and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("protobuf varint is too long")
        }

        fun readBytes(): ByteArray {
            val length = readVarint()
            if (length < 0 || length > bytes.size - position) throw IllegalArgumentException("invalid protobuf field length $length")
            val end = position + length.toInt()
            val result = bytes.copyOfRange(position, end)
            position = end
            return result
        }

        fun readString(): String = String(readBytes(), StandardCharsets.UTF_8)

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> advance(8)
                2 -> {
                    val length = readVarint()
                    if (length < 0 || length > Int.MAX_VALUE) throw IllegalArgumentException("invalid protobuf field length $length")
                    advance(length.toInt())
                }
                5 -> advance(4)
                else -> throw IllegalArgumentException("unsupported protobuf wire type $wireType")
            }
        }

        private fun advance(count: Int) {
            if (count < 0 || count > bytes.size - position) throw IllegalArgumentException("truncated protobuf field")
            position += count
        }
    }
}
