package gg.hideouthq.core.crash

import gg.hideouthq.core.data.fake.FakeMinidump
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MinidumpTest {
    private class Counted(private val bytes: ByteArray) : Ranges {
        val asked = mutableListOf<Pair<Long, Int>>()
        override fun read(offset: Long, length: Int): ByteArray? {
            asked += offset to length
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private fun gameDumps() = CrashFixtures.scenarios.flatMap { CrashFixtures.dumps(it) }.filter { it.name != null }

    @Test
    fun everyRealCommentAndFaultComeBackOutOfTheContainer() {
        for (dump in gameDumps()) for (wide in listOf(false, true)) {
            val bytes = FakeMinidump.of(dump.comment, dump.fault?.code, dump.fault?.module, wide = wide)
            val read = assertIs<DumpRead.Present>(Minidump.read(Counted(bytes), bytes.size.toLong()), dump.fileName)
            assertEquals(dump.parts, read.parts, dump.fileName)
        }
    }

    @Test
    fun onlyTheHeaderDirectoryCommentExceptionAndModuleListAreRead() {
        val dump = CrashFixtures.gameDump("proton/vpk-chunk-corrupt-access-violation")
        val bytes = FakeMinidump.of(dump.comment, dump.fault!!.code, dump.fault!!.module, padding = 100_000)
        val ranges = Counted(bytes)
        Minidump.read(ranges, bytes.size.toLong())
        assertTrue(ranges.asked.size <= 8, "${ranges.asked}")
        assertTrue(ranges.asked.none { (offset, length) -> offset < 32 + 100_000 && offset + length > 32 + 4 * 12 }, "the padding, standing for memory, is never read: ${ranges.asked}")
    }

    @Test
    fun aDumpCutShortIsStillBeingWritten() {
        val dump = CrashFixtures.gameDump("proton/vpk-directory-corrupt")
        val bytes = FakeMinidump.of(dump.comment, dump.fault!!.code, dump.fault!!.module)
        for (size in listOf(0, 16, 40, bytes.size / 2, bytes.size - 1)) {
            assertEquals(DumpRead.StillWriting, Minidump.read(Counted(bytes), size.toLong()), "cut at $size")
        }
    }

    @Test
    fun aFileThatIsNotAMinidumpIsUnreadable() {
        val text = "not a dump at all, only text that is long enough to hold a header".encodeToByteArray()
        assertIs<DumpRead.Unreadable>(Minidump.read(Counted(text), text.size.toLong()))
        val dump = CrashFixtures.gameDump("proton/vpk-directory-corrupt")
        val bytes = FakeMinidump.of(dump.comment, null, null)
        assertIs<DumpRead.Unreadable>(Minidump.read({ _, _ -> null }, bytes.size.toLong()), "a read that fails")
    }
}
