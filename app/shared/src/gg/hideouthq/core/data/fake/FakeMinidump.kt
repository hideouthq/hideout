package gg.hideouthq.core.data.fake

/**
 * A minidump container around a real dump's comment and fault: the header, a stream directory, a module list holding
 * [module] at a base that covers the fault address, the exception and the comment. Real dumps hold process memory and
 * Steam ids, so tests wrap the scrubbed fixture text in this instead.
 */
object FakeMinidump {
    fun of(comment: String?, code: Long?, module: String?, wide: Boolean = false, padding: Int = 64): ByteArray {
        val out = Bytes()
        val streams = mutableListOf<Triple<Int, Long, Long>>()
        out.zeros(32)
        val directoryAt = out.size
        val count = listOfNotNull(comment, code).size + if (code != null && module != null) 1 else 0
        out.zeros(12 * count)
        out.zeros(padding)
        if (code != null && module != null) {
            val modules = listOf(Triple(0x10000000L, 0x1000L, "C:\\windows\\system32\\ntdll.dll"), Triple(ModuleBase, 0x100000L, "C:\\deadlock\\game\\bin\\win64\\$module"))
            val names = modules.map { (_, _, name) ->
                val at = out.size
                out.u32(name.length * 2L)
                name.forEach { out.u16(it.code) }
                at
            }
            val listAt = out.size
            out.u32(modules.size.toLong())
            modules.forEachIndexed { index, (base, size, _) ->
                out.u64(base); out.u32(size); out.u32(0); out.u32(0); out.u32(names[index].toLong())
                out.zeros(108 - 24)
            }
            streams += Triple(4, listAt.toLong(), (out.size - listAt).toLong())
        }
        if (code != null) {
            val at = out.size
            out.u32(316); out.u32(0); out.u32(code); out.u32(0); out.u64(0); out.u64(ModuleBase + 0x3855C); out.u32(0)
            out.zeros(168 - 36)
            streams += Triple(6, at.toLong(), 168L)
        }
        if (comment != null) {
            val at = out.size
            if (wide) (comment + '\u0000').forEach { out.u16(it.code) } else (comment.encodeToByteArray() + 0).forEach { out.byte(it.toInt()) }
            streams += Triple(if (wide) 11 else 10, at.toLong(), (out.size - at).toLong())
        }
        val bytes = out.toByteArray()
        fun put(at: Int, value: Long) = repeat(4) { bytes[at + it] = (value shr (8 * it)).toByte() }
        put(0, 0x504D444D); put(4, 0xA793); put(8, streams.size.toLong()); put(12, directoryAt.toLong())
        streams.forEachIndexed { index, (kind, at, length) ->
            put(directoryAt + 12 * index, kind.toLong()); put(directoryAt + 12 * index + 4, length); put(directoryAt + 12 * index + 8, at)
        }
        return bytes
    }

    private const val ModuleBase = 0x6FFFF0000000L

    private class Bytes {
        private val bytes = mutableListOf<Byte>()
        val size: Int get() = bytes.size
        fun byte(value: Int) { bytes += value.toByte() }
        fun zeros(count: Int) = repeat(count) { byte(0) }
        fun u16(value: Int) = repeat(2) { byte((value shr (8 * it)) and 0xFF) }
        fun u32(value: Long) = repeat(4) { byte(((value shr (8 * it)) and 0xFF).toInt()) }
        fun u64(value: Long) = repeat(8) { byte(((value shr (8 * it)) and 0xFF).toInt()) }
        fun toByteArray(): ByteArray = bytes.toByteArray()
    }
}
