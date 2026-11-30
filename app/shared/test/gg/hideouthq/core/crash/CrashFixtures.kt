package gg.hideouthq.core.crash

import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.library.GameRoot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit
import kotlin.time.Instant

/**
 * One dump a real crash left, from `testResources/crash/<system>/<scenario>/dump<N>.*`: the scrubbed comment text, the
 * exception and faulting module the lab read from the `.mdmp`, its size, and when it was finished writing.
 */
internal class FixtureDump(val fileName: String, val comment: String, val fault: FaultRecord?, val sizeBytes: Long, val writtenAt: Instant) {
    /** Null for Steam's own dumps, which the fixtures also keep. */
    val name: DumpName? get() = DumpName.parse(fileName)

    val parts: MinidumpParts get() = MinidumpParts(comment, fault)

    /** As the game would write it at [at]: the handler names each dump by its time, so a dump written again is a new file. */
    fun file(at: Instant = writtenAt): DumpFile {
        val named = if (at == writtenAt) name!! else at.toString().let { iso ->
            DumpName.parse("deadlock_${iso.substring(0, 4)}_${iso.substring(5, 7)}${iso.substring(8, 10)}_${iso.substring(11, 13)}${iso.substring(14, 16)}${iso.substring(17, 19)}_0_${name!!.value.substringAfterLast('_')}")!!
        }
        return DumpFile(named, FileStamp(sizeBytes, at.toEpochMilliseconds()))
    }

    /** This dump as if the game had logged [lines], oldest first, [after] the uptime its handler wrote, and stopped [then] after the last. */
    fun thenLogged(vararg lines: String, after: Duration = Duration.ZERO, then: Duration = 10.milliseconds): FixtureDump {
        val uptime = Uptime.find(comment)!!
        val from = uptime.groupValues[1].toDouble() + after.toDouble(DurationUnit.SECONDS)
        val logged = lines.mapIndexed { i, line -> "${99_000 + i}(${"%.6f".format(Locale.ROOT, from + i * 0.001)}):  $line" }.asReversed()
        val stopped = from + (lines.size - 1) * 0.001 + then.toDouble(DurationUnit.SECONDS)
        val text = comment.replaceRange(uptime.range, "Uptime( ${"%.6f".format(Locale.ROOT, stopped)} )")
            .replace("$History\n\n", "$History\n\n" + logged.joinToString("") { "$it\n" })
        return FixtureDump(fileName, text, fault, sizeBytes, writtenAt)
    }

    /** The lines the game logs when its Exit, `quit` or a window manager's close asks it to quit. */
    fun askedToQuit(): FixtureDump = thenLogged("CHostStateMgr::QueueNewRequest( Quitting, 9 )", "CHostStateMgr::QueueNewRequest( Quitting, 10 )", "HostStateRequest::Start(HSR_QUIT)")

    private companion object {
        val Uptime = Regex("""Uptime\(\s*([0-9.]+)\s*\)""")
        const val History = "Console History (reversed)"
    }
}

internal object CrashFixtures {
    private val root: File = File(checkNotNull(CrashFixtures::class.java.getResource("/crash")) { "no crash fixtures" }.toURI())

    /** Every scenario directory, as `proton/vpk-directory-corrupt`. */
    val scenarios: List<String> = root.listFiles()!!.flatMap { system -> system.listFiles()!!.filter { it.isDirectory }.map { "${system.name}/${it.name}" } }.sorted()

    fun dumps(scenario: String): List<FixtureDump> {
        val folder = File(root, scenario)
        val run = Json.parseToJsonElement(File(folder, "run.json").readText()).jsonObject
        return folder.listFiles()!!.filter { Regex("""dump\d+\.json""").matches(it.name) }.sortedBy { it.name }.map { json ->
            val info = Json.parseToJsonElement(json.readText()).jsonObject
            val fileName = info.getValue("file").jsonPrimitive.content.substringAfterLast("_win64_").substringAfterLast("_dumps_")
            val exception = info["exception"] as? JsonObject
            val fault = exception?.let { e ->
                FaultRecord(e.getValue("code").jsonPrimitive.content.removePrefix("0x").toLong(16), e["module"]?.jsonPrimitive?.content?.substringBefore('+')?.lowercase())
            }
            FixtureDump(fileName, File(folder, json.name.replace(".json", ".comment.txt")).readText(), fault, info.getValue("bytes").jsonPrimitive.longOrNull!!, writtenAt(run, fileName))
        }
    }

    /** The one dump the game's own handler wrote in [scenario]. */
    fun gameDump(scenario: String): FixtureDump = dumps(scenario).single { it.name != null }

    private fun writtenAt(run: JsonObject, fileName: String): Instant {
        val signals = run.getValue("signals").jsonObject
        val t0 = signals["t0"]?.jsonPrimitive?.doubleOrNull
        val seen = (signals["files_seen"] as? JsonArray).orEmpty().map { it.jsonArray }.lastOrNull { it[1].jsonPrimitive.content.endsWith(fileName) }
        if (t0 != null && seen != null) return Instant.fromEpochMilliseconds(((t0 + seen[0].jsonPrimitive.doubleOrNull!!) * 1000).toLong())
        val stamp = Regex("""(\d{4})_(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})""").find(fileName)?.destructured
            ?: Regex("""(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})""").find(fileName)!!.destructured
        val (y, mo, d, h, mi, s) = stamp
        return Instant.parse("$y-$mo-${d}T$h:$mi:${s}Z")
    }
}

/** The real [CrashDumps] port over fixture dumps put in a game's folder, counting every listing and read. */
internal class FixtureDumps(vararg present: FixtureDump) : CrashDumps {
    private val folder = LinkedHashMap<DumpName, Pair<DumpFile, MinidumpParts>>()
    var lists = 0
        private set
    var reads = 0
        private set
    var listing: DumpListing? = null
    var reading: ((DumpName) -> DumpRead)? = null

    init {
        present.forEach { write(it) }
    }

    fun write(dump: FixtureDump, at: Instant = dump.writtenAt): DumpFile = dump.file(at).also { folder[it.name] = it to dump.parts }

    fun delete(name: DumpName) {
        folder.remove(name)
    }

    override suspend fun list(root: GameRoot): DumpListing {
        lists++
        return listing ?: DumpListing.Listed(folder.values.map { it.first })
    }

    override suspend fun read(root: GameRoot, name: DumpName): DumpRead {
        reads++
        reading?.let { return it(name) }
        return folder[name]?.let { DumpRead.Present(it.second) } ?: DumpRead.Unreadable("gone")
    }
}
