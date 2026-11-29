package gg.hideouthq.library

import gg.hideouthq.core.crash.CheckedSet
import gg.hideouthq.core.crash.Depth
import gg.hideouthq.core.crash.DumpListing
import gg.hideouthq.core.crash.DumpRead
import gg.hideouthq.core.crash.FaultRecord
import gg.hideouthq.core.crash.IntegrityReport
import gg.hideouthq.core.crash.Minidump
import gg.hideouthq.core.data.fake.FakeMinidump
import gg.hideouthq.core.data.fake.FakeVpk
import gg.hideouthq.core.library.GameRoot
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.measureTime

/** What one crash check costs on disk, through the real ports: no hash anywhere, and the dump read by its few ranges. */
class CrashCheckCostTest {
    private val fixture = Path.of("../shared/testResources/crash/proton/vpk-chunk-corrupt-access-violation")

    @Test
    fun aNormalQuitListsOneFolderAndReadsNothing() = inTempRoot { root ->
        val folder = root.resolve("game/bin/win64").createDirectories()
        val container = FakeMinidump.of(fixture.resolve("dump0.comment.txt").toFile().readText(), FaultRecord.AccessViolation, "resourcesystem.dll", padding = 400_000)
        repeat(5) { folder.resolve("deadlock_2026_1129_01204${it}_0_accessviolation.mdmp").writeBytes(container) }
        lateinit var listing: DumpListing
        var read: Long? = null
        val hashes = HashedFiles.during {
            runBlocking { NioCrashDumps.list(GameRoot(root.toString())) }
            read = ReadBytes.during { runBlocking { listing = NioCrashDumps.list(GameRoot(root.toString())) } }
        }
        assertEquals(0, hashes.hashes.size)
        assertEquals(5, assertIs<DumpListing.Listed>(listing).files.size)
        println("crash check, normal quit: 1 listing of 5 dumps, 0 hashes, $read bytes read by the process")
        read?.let { assertTrue(it < 64 * 1024, "a listing reads no file: $it") }
    }

    @Test
    fun aDumpIsReadByItsRangesNotWhole() {
        val lab = File(System.getenv("HIDEOUT_CRASHLAB_DUMPS") ?: "../../build/crashlab")
        val real = lab.walkTopDown().filter { it.name.endsWith(".mdmp") && it.parentFile.name == "artifacts" }.toList()
        val fallback = if (real.isNotEmpty()) null else Files.createTempFile("deadlock", ".mdmp")
        val costs = try {
            fallback?.writeBytes(FakeMinidump.of(fixture.resolve("dump0.comment.txt").toFile().readText(), FaultRecord.AccessViolation, "resourcesystem.dll", padding = 400_000))
            (fallback?.let(::listOf) ?: real.map { it.toPath() }).map { path ->
                var reads = 0
                var bytes = 0L
                val hashes = HashedFiles.during {
                    FileChannel.open(path, StandardOpenOption.READ).use { channel ->
                        assertIs<DumpRead.Present>(Minidump.read({ offset, length ->
                            reads++
                            bytes += length
                            ByteBuffer.allocate(length).also { channel.read(it, offset) }.array()
                        }, channel.size()), path.toString())
                    }
                }
                assertEquals(0, hashes.hashes.size)
                Triple(Files.size(path), reads, bytes)
            }
        } finally {
            fallback?.let(Files::delete)
        }
        println("crash check, dump read: ${costs.size} ${if (real.isEmpty()) "fixture-sized" else "real"} dumps, ${costs.minOf { it.second }}..${costs.maxOf { it.second }} reads, " +
            "${costs.minOf { it.third }}..${costs.maxOf { it.third }} bytes of ${costs.minOf { it.first }}..${costs.maxOf { it.first }}, 0 hashes")
        costs.forEach { (size, _, bytes) -> assertTrue(bytes * 2 < size, "read $bytes of $size") }
    }

    @Test
    fun thePayloadCheckReadsEachMountedSetOnceAndHashesNothing() = inTempRoot { root ->
        val addons = root.resolve("game/citadel/addons").createDirectories()
        val big = FakeVpk.of((0 until 37).associate { "materials/m$it.vtex_c" to ByteArray(2 shl 20) { b -> (b * 31 + it).toByte() } })
        val small = FakeVpk.of((0 until 40).associate { "particles/p$it.vpcf_c" to ByteArray(200_000) { b -> (b + it).toByte() } })
        addons.resolve("pak11_dir.vpk").writeBytes(big)
        addons.resolve("pak12_dir.vpk").writeBytes(small)
        val sets = listOf(CheckedSet("big", "game/citadel/addons/pak11_dir.vpk", emptyMap()), CheckedSet("small", "game/citadel/addons/pak12_dir.vpk", emptyMap()))
        val total = (big.size + small.size).toLong()
        val check = NioIntegrityCheck()
        for (depth in Depth.entries) {
            lateinit var report: IntegrityReport
            var took = Duration.ZERO
            var read: Long? = null
            val hashes = HashedFiles.during {
                runBlocking { check.verify(GameRoot(root.toString()), sets, depth) }
                read = ReadBytes.during { took = measureTime { report = runBlocking { check.verify(GameRoot(root.toString()), sets, depth) } } }
            }.hashes.size
            assertEquals(IntegrityReport.Done(emptyMap()), report)
            assertEquals(0, hashes)
            println("crash check, $depth depth over 2 sets of $total bytes: $read bytes read, 0 hashes, $took")
            read?.let { if (depth == Depth.Payload) assertTrue(it in total..total + total / 20, "read $it of $total") else assertTrue(it < 64 * 1024, "the tree check read $it") }
        }
    }

    private fun inTempRoot(block: suspend (Path) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("crash-cost").toRealPath()
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}

/**
 * Bytes this process read through system calls during [block], from Linux's own count; warm the code first, or class
 * loading counts too. Null where the system keeps no such count.
 */
private object ReadBytes {
    private val counter = Path.of("/proc/self/io")

    fun during(block: () -> Unit): Long? {
        if (!Files.isReadable(counter)) return null.also { block() }
        val before = readChars()
        block()
        return readChars() - before
    }

    private fun readChars(): Long = Files.readAllLines(counter).first { it.startsWith("rchar:") }.substringAfter(':').trim().toLong()
}
