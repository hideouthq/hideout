package gg.hideouthq.core.crash

import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.library.PakNumber
import gg.hideouthq.core.library.SetFolder
import gg.hideouthq.core.library.Slot
import gg.hideouthq.core.library.VpkPart
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** `deadlock_2026_1129_014612_0_error.mdmp`, the game's own crash handler's file. No other file parses as one. */
@JvmInline
value class DumpName private constructor(val value: String) {
    val reason: DumpReason
        get() = when (Pattern.matchEntire(value)!!.groupValues[1].lowercase()) {
            "error" -> DumpReason.Error
            "accessviolation" -> DumpReason.AccessViolation
            "crash" -> DumpReason.Crash
            else -> DumpReason.Other
        }

    companion object {
        private val Pattern = Regex("""deadlock_\d{4}_\d{4}_\d{6}_\d+_([a-z]+)\.mdmp""", RegexOption.IGNORE_CASE)

        fun parse(name: String): DumpName? = name.takeIf { Pattern.matches(it) }?.let(::DumpName)
    }
}

/** From the file name. Valve may add reasons, hence [Other]. */
enum class DumpReason { Error, AccessViolation, Crash, Other }

data class DumpFile(val name: DumpName, val stamp: FileStamp) {
    val writtenAt: Instant get() = Instant.fromEpochMilliseconds(stamp.modifiedAt)
}

/**
 * One crash as the game's handler recorded it, parsed once at the boundary. Any dump yields one, even an unreadable
 * one: a game dump written after a session started is a crash by itself.
 */
class Dump internal constructor(
    val file: DumpFile,
    val ending: Ending,
    val session: Session,
    /** The game marked its content corrupt, so Steam checks the files before the next launch, which drops Hideout's block. */
    val contentMarkedCorrupt: Boolean,
    /** The loading slots the game's search path listed, when the console history still holds that listing. */
    val mountedAtCrash: Set<Slot>?,
    val build: String?,
) {
    /** Two crashes with one signature are the same crash, as far as a search for its cause is concerned. */
    val signature: String
        get() = when (val e = ending) {
            is Ending.Fatal -> when (val about = e.about) {
                is FatalAbout.Packed -> "fatal:packed"
                is FatalAbout.Layout -> "fatal:layout:${about.resource.value}"
                FatalAbout.ReadFailed -> "fatal:read"
                FatalAbout.Other -> "fatal:other:${e.said.take(80)}"
            }
            is Ending.Fault -> "fault:${e.record?.code?.toString(16) ?: "?"}:${e.record?.module ?: "?"}"
            Ending.Unreadable -> "unreadable:${file.name.reason}"
        }

    /** What the game said, where and when, for a bug report: no path above the game folder, no account. */
    val summary: List<String>
        get() = listOfNotNull(
            when (val e = ending) {
                is Ending.Fatal -> "Deadlock said: ${e.said}"
                is Ending.Fault -> "Deadlock stopped on ${e.record?.let { "0x${it.code.toString(16).uppercase()} in ${it.module ?: "an unknown module"}" } ?: "an exception"}"
                Ending.Unreadable -> "Deadlock's crash report could not be read"
            },
            "After ${session.uptime?.inWholeSeconds ?: "?"} s" + (session.map?.let { " on $it" } ?: if (session.beforeFirstFrame) ", while starting" else ""),
            build?.let { "Build $it" },
            "It marked its files damaged, so Steam checks them before the next start".takeIf { contentMarkedCorrupt },
        )

    companion object {
        fun parse(file: DumpFile, parts: MinidumpParts?): Dump {
            val text = parts?.comment
            val header = text?.substringBefore(HistoryHeading)
            val history = text?.substringAfter(HistoryHeading, "")?.let(::entries).orEmpty()
            val abort = header?.let { AbortMessage.find(it)?.groupValues?.get(1)?.trim() }
            val ending = when {
                abort != null -> Ending.Fatal(FatalPatterns.firstNotNullOfOrNull { (pattern, about) -> pattern.find(abort)?.let(about) } ?: FatalAbout.Other, scrub(abort))
                file.name.reason == DumpReason.AccessViolation || file.name.reason == DumpReason.Crash -> Ending.Fault(parts?.fault)
                else -> Ending.Unreadable
            }
            val uptime = header?.let { Uptime.find(it)?.groupValues?.get(1)?.toDoubleOrNull()?.seconds }
            val session = Session(
                crashedAt = file.writtenAt,
                uptime = uptime,
                map = header?.let { CurrentMap.find(it)?.groupValues?.get(1) }?.takeIf { it.isNotBlank() && it != "(unknown)" },
                beforeFirstFrame = header?.let { TotalFrames.find(it)?.groupValues?.get(1) } == NoFrame,
            )
            return Dump(file, ending, session, history.any { MarkCorrupt in it }, mountedSlots(history), header?.let { Build.find(it)?.groupValues?.get(1)?.trim() })
        }
    }
}

data class Session(val crashedAt: Instant, val uptime: Duration?, val map: String?, val beforeFirstFrame: Boolean) {
    /** When the game started, by the dump's own clock: the file's time less the uptime the handler wrote. */
    val startedAt: Instant get() = crashedAt - (uptime ?: Duration.ZERO)
}

sealed interface Ending {
    /** A FATAL ERROR: the game said what stopped it. [said] has every path cut at `game\`, so no user name is in it. */
    data class Fatal(val about: FatalAbout, val said: String) : Ending

    /** An exception the game did not explain; null when the container had no exception record. */
    data class Fault(val record: FaultRecord?) : Ending

    data object Unreadable : Ending
}

sealed interface FatalAbout {
    /** A VPK the game could not read: its directory, or one of its chunks. */
    data class Packed(val at: PackedAt) : FatalAbout

    /** A panorama layout the game could not load, as the compiled resource a VPK holds. */
    data class Layout(val resource: ResourcePath) : FatalAbout

    /** `Failed to read 44 bytes`: the game names no file. */
    data object ReadFailed : FatalAbout

    data object Other : FatalAbout
}

sealed interface PackedAt {
    /** A file in one of the folders Hideout's block loads, at [slot]. The game writes `pak11.vpk` for `pak11_dir.vpk`. */
    data class Loading(val slot: Slot, val part: VpkPart) : PackedAt

    /** Any other file, from `game/` on: the game's own `pak01`, say. */
    data class Elsewhere(val relative: String) : PackedAt
}

/** Lowercase, `/`-separated and compiled (`_c`): the key space of a VPK's tree. */
@JvmInline
value class ResourcePath(val value: String)

/**
 * Where a path the game wrote sits, by its tail alone. Proton writes `S:\steamapps\...` and Windows `C:\Program Files
 * (x86)\Steam\...`, so the prefix is never compared with the game root.
 */
fun packedAt(path: String): PackedAt {
    val slashed = path.replace('\\', '/')
    val loading = LoadingFile.find(slashed)
    if (loading != null) {
        val (folder, pak, part) = loading.destructured
        val on = SetFolder.Loading.firstOrNull { it.segments.last().equals(folder, ignoreCase = true) }
        val number = pak.toInt()
        if (on != null && number in 1..PakNumber.PerFolder) {
            return PackedAt.Loading(Slot.of(on, PakNumber(number)), if (part.isEmpty() || part.equals("dir", ignoreCase = true)) VpkPart.Directory else VpkPart.Chunk(part.toInt()))
        }
    }
    return PackedAt.Elsewhere(relativeToGame(slashed))
}

private fun relativeToGame(slashed: String): String {
    val segments = slashed.split('/')
    val game = segments.indexOfLast { it.equals("game", ignoreCase = true) }
    return if (game >= 0) segments.drop(game).joinToString("/") else segments.last()
}

private fun scrub(text: String): String = AbsolutePath.replace(text) { relativeToGame(it.value.replace('\\', '/')).replace('/', '\\') }

private fun entries(history: String): List<String> {
    val out = mutableListOf<StringBuilder>()
    for (line in history.lineSequence()) {
        val entry = HistoryEntry.matchEntire(line)
        if (entry != null) out += StringBuilder(entry.groupValues[1]) else out.lastOrNull()?.append('\n')?.append(line)
    }
    return out.map { it.toString() }
}

/** The newest listing of the game's search path: the loading slots it mounted, or null when the history no longer holds one. */
private fun mountedSlots(history: List<String>): Set<Slot>? {
    val first = history.indexOfFirst { SearchPathVpk.containsMatchIn(it) }
    if (first < 0) return null
    val listing = history.drop(first).takeWhile { SearchPathLine.containsMatchIn(it) }
    return listing.mapNotNull { line -> SearchPathVpk.find(line)?.groupValues?.get(1)?.let { (packedAt(it) as? PackedAt.Loading)?.slot } }.toSet()
}

private val FatalPatterns: List<Pair<Regex, (MatchResult) -> FatalAbout>> = listOf(
    Regex("""VPK directory for '(.+?)' corrupt""", RegexOption.IGNORE_CASE) to { m -> FatalAbout.Packed(packedAt(m.groupValues[1])) },
    Regex("""Content file (.+?) is corrupt \(Chunk: \w+\)""", RegexOption.IGNORE_CASE) to { m -> FatalAbout.Packed(packedAt(m.groupValues[1])) },
    Regex("""Error reading from loaded packed store "(.+?)"""", RegexOption.IGNORE_CASE) to { m -> FatalAbout.Packed(packedAt(m.groupValues[1])) },
    Regex("""Unable to load layout file 'file://\{resources\}/(.+?)\.xml'""", RegexOption.IGNORE_CASE) to { m ->
        FatalAbout.Layout(ResourcePath("panorama/${m.groupValues[1].lowercase()}.vxml_c"))
    },
    Regex("""Failed to read \d+ bytes""", RegexOption.IGNORE_CASE) to { _ -> FatalAbout.ReadFailed },
)

private const val HistoryHeading = "Console History (reversed)"
private const val MarkCorrupt = "MarkContentCorrupt"
private const val NoFrame = "18446744073709551615"
private val AbortMessage = Regex("""AbortMessage\(\{(?:FATAL ERROR: )?(.*?)\n?\}\)""", RegexOption.DOT_MATCHES_ALL)
private val Uptime = Regex("""Uptime\(\s*([0-9.]+)\s*\)""")
private val TotalFrames = Regex("""Total frames\(\s*([0-9]+)\s*\)""")
private val CurrentMap = Regex("""Current Map: '([^']*)'""")
private val Build = Regex("""(?m)^Build: (.+)$""")
private val HistoryEntry = Regex("""\d+\(\d+\.\d+\):\s{1,2}(.*)""")
private val SearchPathLine = Regex("""^GAME\s+"""")
private val SearchPathVpk = Regex("""^GAME\s+"([^"]+\.vpk)" \(vpk\)""", RegexOption.IGNORE_CASE)
private val LoadingFile = Regex("""(?:^|/)citadel/(addons|hideout_addons(?:[2-9]|10))/pak(\d{2})(?:_(dir|\d{3}))?\.vpk$""", RegexOption.IGNORE_CASE)
private val AbsolutePath = Regex("""(?<![A-Za-z])[A-Za-z]:[\\/][^'"\r\n]*""")
