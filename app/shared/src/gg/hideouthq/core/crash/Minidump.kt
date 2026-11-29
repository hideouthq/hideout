package gg.hideouthq.core.crash

/** Bytes of one file by position; null when they could not be read. */
fun interface Ranges {
    fun read(offset: Long, length: Int): ByteArray?
}

/** What a dump's container held that a verdict can use: the comment the game's handler wrote, and the fault. */
data class MinidumpParts(val comment: String?, val fault: FaultRecord?)

/** The exception the dump records, with the module whose code it hit, lowercase and without the offset. */
data class FaultRecord(val code: Long, val module: String?) {
    val accessViolation: Boolean get() = code == AccessViolation

    companion object {
        const val AccessViolation: Long = 0xC0000005L
    }
}

sealed interface DumpRead {
    data class Present(val parts: MinidumpParts) : DumpRead

    /** The handler is still writing it: a stream runs past the end of the file. */
    data object StillWriting : DumpRead

    data class Unreadable(val reason: String) : DumpRead
}

/**
 * Walks a Windows minidump by ranges: the header, the stream directory, then only the comment and the exception, and of
 * the module list only what resolves the fault. Nothing else of a dump, which holds process memory, is ever read.
 */
object Minidump {
    fun read(ranges: Ranges, size: Long): DumpRead {
        val reader = Reader(ranges, size)
        return try {
            val header = reader.bytes(0, HeaderBytes)
            if (header.u32(0) != Signature) return DumpRead.Unreadable("not a minidump")
            val count = header.u32(8)
            if (count > MaxStreams) return DumpRead.Unreadable("$count streams")
            val directory = reader.bytes(header.u32(12), (count * EntryBytes).toInt())
            val streams = (0 until count.toInt()).associate { index ->
                val at = index * EntryBytes.toInt()
                directory.u32(at).toInt() to Stream(directory.u32(at + 8), directory.u32(at + 4).coerceAtMost(MaxStreamBytes).toInt())
            }
            val comment = streams[CommentA]?.let { reader.bytes(it.at, it.length).decodeToString().substringBefore('\u0000') }
                ?: streams[CommentW]?.let { reader.bytes(it.at, it.length).utf16().substringBefore('\u0000') }
            DumpRead.Present(MinidumpParts(comment, streams[Exception]?.let { fault(reader, it, streams[ModuleList]) }))
        } catch (_: StillWriting) {
            DumpRead.StillWriting
        } catch (e: Unreadable) {
            DumpRead.Unreadable(e.message ?: "unreadable")
        }
    }

    private fun fault(reader: Reader, stream: Stream, modules: Stream?): FaultRecord {
        val exception = reader.bytes(stream.at, ExceptionBytes)
        val code = exception.u32(8)
        val address = exception.u64(24)
        return FaultRecord(code, modules?.let { moduleAt(reader, it, address) })
    }

    private fun moduleAt(reader: Reader, stream: Stream, address: Long): String? {
        val count = reader.bytes(stream.at, 4).u32(0)
        if (count > MaxModules) return null
        val list = reader.bytes(stream.at + 4, (count * ModuleBytes).toInt())
        val hit = (0 until count.toInt()).map { it * ModuleBytes.toInt() }.firstOrNull { at ->
            val base = list.u64(at)
            address - base in 0 until list.u32(at + 8)
        } ?: return null
        val nameAt = list.u32(hit + 20)
        val length = reader.bytes(nameAt, 4).u32(0)
        if (length > MaxNameBytes) return null
        val path = reader.bytes(nameAt + 4, length.toInt()).utf16()
        return path.substringAfterLast('\\').substringAfterLast('/').lowercase()
    }

    private class Stream(val at: Long, val length: Int)

    private class Reader(private val ranges: Ranges, private val size: Long) {
        fun bytes(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length < 0) throw Unreadable("a stream points outside the file")
            if (offset + length > size) throw StillWriting()
            if (length == 0) return ByteArray(0)
            return ranges.read(offset, length)?.takeIf { it.size == length } ?: throw Unreadable("could not read $length bytes at $offset")
        }
    }

    private class StillWriting : Exception()

    private class Unreadable(reason: String) : Exception(reason)

    private fun ByteArray.u32(at: Int): Long = (0 until 4).fold(0L) { value, i -> value or ((this[at + i].toLong() and 0xFF) shl (8 * i)) }

    private fun ByteArray.u64(at: Int): Long = u32(at) or (u32(at + 4) shl 32)

    private fun ByteArray.utf16(): String = String(CharArray(size / 2) { ((this[2 * it].toInt() and 0xFF) or ((this[2 * it + 1].toInt() and 0xFF) shl 8)).toChar() })

    private const val Signature = 0x504D444DL
    private const val HeaderBytes = 32
    private const val EntryBytes = 12L
    private const val MaxStreams = 256L
    private const val ModuleBytes = 108L
    private const val MaxModules = 4096L
    private const val MaxNameBytes = 2048L
    private const val MaxStreamBytes = 8L shl 20
    private const val ExceptionBytes = 40
    private const val ModuleList = 4
    private const val Exception = 6
    private const val CommentA = 10
    private const val CommentW = 11
}
