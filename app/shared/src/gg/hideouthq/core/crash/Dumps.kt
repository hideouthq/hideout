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
    /**
     * The game's last console lines before it stopped, oldest first, as `[seconds since start] text`. A run of one line
     * shows once with its count. Each is cut to 200 characters and scrubbed like [Ending.Fatal.said], with Steam ids,
     * account ids, the player's names and network addresses replaced too.
     */
    val lastConsole: List<String>,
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

    /**
     * The game faulted on its way out and said nothing else was wrong: the player closed it, so it is no crash to tell
     * them about. A dump that says what broke, or that marked the files damaged, is a crash however it ended.
     */
    val closedByPlayer: Boolean get() = session.quitting && ending is Ending.Fault && !contentMarkedCorrupt

    /** What the game said, where and when, for a bug report: no path above the game folder, no account. */
    val summary: List<String>
        get() = listOfNotNull(
            when (val e = ending) {
                is Ending.Fatal -> "Deadlock said: ${e.said}"
                is Ending.Fault -> "Deadlock stopped on ${e.record?.let { "0x${it.code.toString(16).uppercase()} in ${it.module ?: "an unknown module"}" } ?: "an exception"}"
                Ending.Unreadable -> "Deadlock's crash report could not be read"
            },
            "After ${session.uptime?.inWholeSeconds ?: "?"} s" + (session.map?.let { " on $it" } ?: if (session.beforeFirstFrame) ", while starting" else "") +
                if (session.quitting) ", while quitting" else "",
            build?.let { "Build $it" },
            "It marked its files damaged, so Steam checks them before the next start".takeIf { contentMarkedCorrupt },
        )

    companion object {
        fun parse(file: DumpFile, parts: MinidumpParts?): Dump {
            val text = parts?.comment
            val header = text?.substringBefore(HistoryHeading)
            val logged = text?.substringAfter(HistoryHeading, "")?.let(::entries).orEmpty()
            val history = logged.map { it.text }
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
                quitting = logged.firstOrNull { HostState.containsMatchIn(it.text) }?.takeIf { QuitRequest.containsMatchIn(it.text) }
                    ?.at?.toDoubleOrNull()?.seconds?.let { asked -> uptime != null && uptime - asked in Duration.ZERO..QuitWindow } == true,
            )
            return Dump(
                file, ending, session, history.any { MarkCorrupt in it }, mountedSlots(history), header?.let { Build.find(it)?.groupValues?.get(1)?.trim() },
                lastConsole(logged, playerNames(header.orEmpty(), history)),
            )
        }
    }
}

/**
 * [quitting]: the game stopped on its way out. Its last change of state was a request to quit, by its own Exit, `quit` or a
 * window manager's close, made just before it stopped.
 */
data class Session(val crashedAt: Instant, val uptime: Duration?, val map: String?, val beforeFirstFrame: Boolean, val quitting: Boolean) {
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

    /** Any other file, from `game/` on, such as the game's own `pak01`. */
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

private class Logged(val at: String, val text: String)

private fun entries(history: String): List<Logged> {
    val out = mutableListOf<Pair<String, StringBuilder>>()
    for (line in history.lineSequence()) {
        val entry = HistoryEntry.matchEntire(line)
        if (entry != null) out += entry.groupValues[1] to StringBuilder(entry.groupValues[2]) else out.lastOrNull()?.second?.append('\n')?.append(line)
    }
    return out.map { (at, text) -> Logged(at, text.toString()) }
}

private class Run(val oldest: Logged, val text: String, val count: Int)

private fun lastConsole(newestFirst: List<Logged>, names: List<String>): List<String> {
    val runs = mutableListOf<Run>()
    for (entry in newestFirst) {
        val text = scrubConsole(entry.text.replace(LineBreak, " ").trim(), names)
        val last = runs.lastOrNull()
        when {
            last?.text == text -> runs[runs.lastIndex] = Run(entry, text, last.count + 1)
            runs.size == ConsoleLines -> break
            else -> runs += Run(entry, text, 1)
        }
    }
    return runs.asReversed().map { run ->
        val line = "[${run.oldest.at}] ${run.text}" + if (run.count > 1) " (${run.count} times)" else ""
        if (line.length > ConsoleLineChars) line.take(ConsoleLineChars - 3) + "..." else line
    }
}

/** The player's own names: Steam's in the convar table, and the one the game's local server greeted them by. */
private fun playerNames(header: String, history: List<String>): List<String> =
    (ConvarName.findAll(header) + history.asSequence().flatMap { line -> PlayerShapes.flatMap { it.findAll(line) } })
        .map { it.groupValues[1].trim() }.filter { it.isNotEmpty() && it != "unnamed" }.distinct().sortedByDescending { it.length }.toList()

/** A name of one or two characters is replaced only where it stands alone, so `Jo` does not take the start of `Joined`. */
private fun scrubConsole(text: String, names: List<String>): String {
    var out = scrub(text)
    ConsoleScrubs.forEach { (pattern, with) -> out = pattern.replace(out, with) }
    names.forEach { name ->
        out = if (name.length >= 3) out.replace(name, "(player)", ignoreCase = true)
        else Regex("""(?<![\p{L}\p{N}])${Regex.escape(name)}(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE).replace(out, "(player)")
    }
    return out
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
private val HostState = Regex("""^(?:CHostStateMgr::QueueNewRequest\(|HostStateRequest::Start\(|Host activate: |SwitchToLoop |Loading map )""")
private val QuitRequest = Regex("""^CHostStateMgr::QueueNewRequest\( Quitting,|^HostStateRequest::Start\(HSR_QUIT\)|^Host activate: Quitting""")

/** The dumps of games that crashed as they were closed stopped at most 78 ms after the request to quit. */
private val QuitWindow = 2.seconds
private val AbortMessage = Regex("""AbortMessage\(\{(?:FATAL ERROR: )?(.*?)\n?\}\)""", RegexOption.DOT_MATCHES_ALL)
private val Uptime = Regex("""Uptime\(\s*([0-9.]+)\s*\)""")
private val TotalFrames = Regex("""Total frames\(\s*([0-9]+)\s*\)""")
private val CurrentMap = Regex("""Current Map: '([^']*)'""")
private val Build = Regex("""(?m)^Build: (.+)$""")
private val HistoryEntry = Regex("""\d+\((\d+\.\d+)\):\s{1,2}(.*)""")
private val LineBreak = Regex("""\s*\n\s*""")
private const val ConsoleLines = 20
private const val ConsoleLineChars = 200
private val ConvarName = Regex("""(?m)^\s*(?:name|hostname)\s{2,}(\S.*?)\s{2,}""")
private const val Hex = "[0-9A-Fa-f]{1,4}"
private val PlayerShapes = listOf(Regex("""name='([^']+)'"""), Regex(""""([^"<]+)<\d+><\[U:1:"""))
private val ConsoleScrubs = listOf(
    Regex("""(?i)(steamid:)\d+""") to "$1(id)",
    Regex("""7656119\d{10}""") to "(steam id)",
    Regex("""\[U:1:\d+]""") to "[U:1:0]",
    Regex("""(?i)(account(?:\s*id)?[\s:=]+)\d{5,}""") to "$1(id)",
    Regex("""/home/[^/\s"']+""") to "/home/user",
    Regex("""\b(?!127\.)\d{1,3}(?:\.\d{1,3}){3}\b""") to "(address)",
    Regex("""(?<![\w:.])(?:(?:$Hex:){7}$Hex|$Hex(?::$Hex)*::(?:$Hex(?::$Hex)*)?|::$Hex(?::$Hex)*)(?![\w:])""") to "(address)",
)
private val SearchPathLine = Regex("""^GAME\s+"""")
private val SearchPathVpk = Regex("""^GAME\s+"([^"]+\.vpk)" \(vpk\)""", RegexOption.IGNORE_CASE)
private val LoadingFile = Regex("""(?:^|/)citadel/(addons|hideout_addons(?:[2-9]|10))/pak(\d{2})(?:_(dir|\d{3}))?\.vpk$""", RegexOption.IGNORE_CASE)
private val AbsolutePath = Regex("""(?<![A-Za-z])[A-Za-z]:[\\/][^'"\r\n]*""")
