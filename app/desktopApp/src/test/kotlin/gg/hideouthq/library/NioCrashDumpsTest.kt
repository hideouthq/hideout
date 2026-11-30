package gg.hideouthq.library

import gg.hideouthq.core.crash.DumpListing
import gg.hideouthq.core.crash.DumpName
import gg.hideouthq.core.crash.DumpRead
import gg.hideouthq.core.crash.FaultRecord
import gg.hideouthq.core.crash.MinidumpParts
import gg.hideouthq.core.data.fake.FakeMinidump
import gg.hideouthq.core.library.GameRoot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class NioCrashDumpsTest {
    private val fixture = Path.of("../shared/testResources/crash/proton/vpk-chunk-corrupt-access-violation")
    private val comment = fixture.resolve("dump0.comment.txt").toFile().readText()
    private val fault = FaultRecord(FaultRecord.AccessViolation, "resourcesystem.dll")
    private val container = FakeMinidump.of(comment, fault.code, fault.module)

    private fun game(): Pair<GameRoot, Path> {
        val root = Files.createTempDirectory("crash-dumps").toRealPath()
        return GameRoot(root.toString()) to root.resolve("game/bin/win64").createDirectories()
    }

    @Test
    fun onlyThePlainGameDumpsAreListedAndNoneIsRead() = runBlocking {
        val (root, win64) = game()
        val dump = win64.resolve("deadlock_2026_1129_020019_0_accessviolation.mdmp").apply { writeBytes(container) }
        Files.setLastModifiedTime(dump, FileTime.fromMillis(1_795_914_020_651))
        Files.createSymbolicLink(win64.resolve("deadlock_2026_1129_020020_0_error.mdmp"), dump)
        win64.resolve("deadlock_2026_1129_020021_0_crash.mdmp").createDirectories()
        win64.resolve("assert_20261129023304_5.dmp").writeText("steam")
        win64.resolve("tier0.dll").writeText("dll")
        val listed = assertIs<DumpListing.Listed>(NioCrashDumps.list(root))
        assertEquals(listOf("deadlock_2026_1129_020019_0_accessviolation.mdmp"), listed.files.map { it.name.value })
        assertEquals(container.size.toLong(), listed.files.single().stamp.sizeBytes)
        assertEquals(1_795_914_020_651, listed.files.single().stamp.modifiedAt)
        assertEquals(DumpRead.Present(MinidumpParts(comment, fault)), NioCrashDumps.read(root, listed.files.single().name))
    }

    @Test
    fun aGameWithNoDumpFolderHasNoDumps() = runBlocking {
        val root = Files.createTempDirectory("crash-dumps").toRealPath()
        assertEquals(DumpListing.Listed(emptyList()), NioCrashDumps.list(GameRoot(root.toString())))
    }

    @Test
    fun aDumpDeletedWhileTheFolderIsReadIsLeftOutAndTheRestStillList() {
        val (_, win64) = game()
        val gone = win64.resolve("deadlock_2026_1129_020019_0_accessviolation.mdmp").apply { writeBytes(container) }
        val kept = win64.resolve("deadlock_2026_1129_020020_0_accessviolation.mdmp").apply { writeBytes(container) }
        val walk = sequenceOf(gone, kept).onEach { if (it == gone) Files.delete(it) }.asIterable()
        assertEquals(listOf(kept.fileName.toString()), NioCrashDumps.dumpsAmong(walk).map { it.name.value })
    }

    @Test
    fun aDumpTheHandlerIsStillWritingSaysSo() = runBlocking {
        val (root, win64) = game()
        win64.resolve("deadlock_2026_1129_020019_0_accessviolation.mdmp").writeBytes(container.copyOf(container.size / 2))
        assertEquals(DumpRead.StillWriting, NioCrashDumps.read(root, DumpName.parse("deadlock_2026_1129_020019_0_accessviolation.mdmp")!!))
        win64.resolve("deadlock_2026_1129_020020_0_error.mdmp").writeBytes(ByteArray(0))
        assertEquals(DumpRead.StillWriting, NioCrashDumps.read(root, DumpName.parse("deadlock_2026_1129_020020_0_error.mdmp")!!))
    }

    /** The crash lab's own dumps, kept on the machine that made them: the reader agrees with the lab's parser on every one. */
    @Test
    fun everyRealDumpReadsAsTheLabsParserReadsIt() {
        val lab = File(System.getenv("HIDEOUT_CRASHLAB_DUMPS") ?: "../../build/crashlab")
        val dumps = lab.walkTopDown().filter { it.name.endsWith(".mdmp") && it.parentFile.name == "artifacts" }.toList()
        assumeTrue("no real dumps under $lab", dumps.isNotEmpty())
        val parser = File("../../tools/crashlab/minidump.py").canonicalPath
        for (file in dumps) {
            val read = assertIs<DumpRead.Present>(NioCrashDumps.read(file.toPath()), file.name)
            val lab = Json.parseToJsonElement(ProcessBuilder("python3", "-I", parser, file.path, "--json").start().inputStream.reader().readText()).jsonObject
            assertEquals(lab["comment"]?.jsonPrimitive?.content, read.parts.comment, file.name)
            val exception = lab.getValue("exception").jsonObject
            assertEquals(exception.getValue("code").jsonPrimitive.content.removePrefix("0x").toLong(16), read.parts.fault?.code, file.name)
            assertEquals(exception.getValue("module").jsonPrimitive.content.substringBefore('+').lowercase(), read.parts.fault?.module, file.name)
        }
        println("compared ${dumps.size} real dumps with the lab's parser")
    }
}
