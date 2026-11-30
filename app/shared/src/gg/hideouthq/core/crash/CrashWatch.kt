package gg.hideouthq.core.crash

import gg.hideouthq.core.data.CacheStorage
import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.data.FolderListing
import gg.hideouthq.core.data.GameInventory
import gg.hideouthq.core.library.ChoiceSync
import gg.hideouthq.core.library.GameActivity
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.GameStatus
import gg.hideouthq.core.library.LeftoverOutcome
import gg.hideouthq.core.library.LibraryProblem
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.ModLibrary
import gg.hideouthq.core.library.ModLoading
import gg.hideouthq.core.library.Mounted
import gg.hideouthq.core.library.MutationResult
import gg.hideouthq.core.library.NewProfile
import gg.hideouthq.core.library.ProfileId
import gg.hideouthq.core.library.ProfileSeed
import gg.hideouthq.core.library.ResourceIndex
import gg.hideouthq.core.library.ResourceIndexCache
import gg.hideouthq.core.library.RewrittenBy
import gg.hideouthq.core.library.SetFolder
import gg.hideouthq.core.library.freeProfileName
import gg.hideouthq.core.library.mountedNow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the crash dialog shows; null while there is nothing to say. */
sealed interface CrashDialog {
    /** The dump named no file, so the mounted sets are being checked. */
    data object Looking : CrashDialog

    /** [problem] is why the last fix asked for was refused; it stays offered to try again. */
    data class Ready(val report: CrashReport, val problem: LibraryProblem? = null) : CrashDialog

    /**
     * Launch [number] of about [estimate] in the search for the mods behind a crash, with [modsOn] of the [modsTotal] mods
     * on. [problem] is why the library could not set those mods up yet, while it is [RoundStep.Preparing].
     */
    data class Round(
        val number: Int, val estimate: Int, val modsOn: Int, val modsTotal: Int, val step: RoundStep, val secondsIn: Int, val playFor: Int,
        val playedSeconds: Int = 0, val problem: LibraryProblem? = null,
    ) : CrashDialog

    /** The search found [mods]: one, or several that crash only together. */
    data class Found(val mods: List<Culprit.Mod>) : CrashDialog

    /**
     * It still crashed with every one of Hideout's mods off. [foreign] are the sets Hideout did not install that load
     * from `addons`, which the search never turns off.
     */
    data class NotAMod(val foreign: List<String> = emptyList()) : CrashDialog

    /** The search is over but the player's own profile is not active again, for [problem]; its answer waits until it is. */
    data class ProfileNotBack(val problem: LibraryProblem) : CrashDialog
}

/** [GameRunning] shows nothing: the dialog waits behind the game. */
enum class RoundStep { Preparing, ReadyToStart, GameRunning, AskDidItCrash }

/** One crash, as the player is told about it. */
class CrashReport internal constructor(
    val dump: DumpName,
    val blame: Blame,
    /** The game marked its files damaged, so Steam checks them before its next start, which turns mods off. */
    val steamChecks: Boolean,
    /** About how far into the game it stopped. */
    val secondsIn: Int,
    /** For a bug report: what the game said, where and when, with no path above the game folder. */
    val details: String,
    internal val signature: String,
    /** Hideout's mods that were on, in load order: what a search narrows down. */
    internal val modsOn: List<String>,
) {
    /** The buttons' fixes, from the library as it is now. */
    fun fixes(state: LibraryState): List<Fix> = culprits().mapNotNull { fixFor(it, state) }

    fun culprits(): List<Culprit> = when (blame) {
        is Blame.Named -> listOf(blame.culprit)
        is Blame.Suspect -> listOf(blame.culprit)
        is Blame.Damaged -> listOf(blame.culprit) + blame.alsoDamaged
        is Blame.Unattributed -> emptyList()
    }

    fun aftermath(state: LibraryState): Aftermath? = when {
        !steamChecks -> null
        (state.loading as? ModLoading.Off)?.alerts == true -> Aftermath.AlreadyOff
        else -> Aftermath.WillCheck
    }
}

enum class Aftermath { WillCheck, AlreadyOff }

sealed interface CrashAction {
    data object Fix : CrashAction

    data object Dismiss : CrashAction

    data object FindTheMod : CrashAction

    data class DidItCrash(val crashed: Boolean) : CrashAction

    data object StopSearching : CrashAction

    /** Retries setting up the search's launch after the library failed to. */
    data object TryAgain : CrashAction
}

@Serializable
internal data class CrashRecord(
    /** When the watch first ran: no dump written before it is ever shown. */
    val baselineMs: Long,
    /** Every dump answered or passed over, by name; names no longer on disk are dropped at the next look. */
    val handled: Set<String> = emptySet(),
    /** A dialog told the player Steam would check the files; until a session ends after it, its rewrite needs no chip. */
    val aftermathSinceMs: Long? = null,
    val search: SearchJournal? = null,
)

/**
 * Watches for the game's own crash dumps. It looks once when Deadlock is seen closed, and once at start for a crash
 * while Hideout was closed: one listing of `game/bin/win64`, and nothing more unless a dump is there that was never
 * shown. The library the game ran with is the [LibraryState] of the moment it was first seen running, kept by
 * reference, so choices applied as it closes cannot renumber the slots the dump names.
 */
class CrashWatch(
    private val library: ModLibrary,
    private val inventory: GameInventory,
    private val dumps: CrashDumps,
    private val integrity: IntegrityCheck,
    private val indexes: ResourceIndexCache?,
    private val data: CacheStorage,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val log: (String) -> Unit = {},
) {
    private val published = MutableStateFlow<CrashDialog?>(null)
    val dialog: StateFlow<CrashDialog?> = published.asStateFlow()

    private val mutex = Mutex()
    private var record: CrashRecord? = null
    private var seen: Seen? = null
    private var shown: DumpName? = null
    private var following: Job? = null

    /** A game seen running from [at], with [state] as it started; [trial] is the search's journal when it started with exactly that launch's mods. */
    private class Seen(val state: LibraryState, val at: Instant, val trial: SearchJournal?)

    fun start() {
        scope.launch {
            library.state.map { it.deadlock to (it.game as? GameStatus.Ready)?.root }.distinctUntilChanged().collect { (activity, root) ->
                when (activity) {
                    GameActivity.Running -> if (seen == null) {
                        val state = library.state.value
                        val at = clock.now()
                        mutex.withLock {
                            val trial = loaded().search?.takeIf { state.loading is ModLoading.Loads && state.setUpFor(it) }
                            seen = Seen(state, at, trial)
                            if (trial != null) published.update { if (it is CrashDialog.Round) it.copy(step = RoundStep.GameRunning) else it }
                        }
                    }
                    GameActivity.Closed -> if (root != null) safely { look(root, clock.now()) }
                    GameActivity.Unread, GameActivity.Unknown -> Unit
                }
            }
        }
        scope.launch { safely { mutex.withLock { loaded().search?.let { resume(it) } } } }
        scope.launch {
            library.state.map { it.rewrite?.takeIf { rewrite -> !rewrite.seen && rewrite.by is RewrittenBy.AnotherProgram } }.distinctUntilChanged().collect { rewrite ->
                if (rewrite != null && mutex.withLock { loaded().aftermathSinceMs } != null) library.dismissRewrite()
            }
        }
    }

    /**
     * Returns once any crash of the last session has been looked at and no answer is awaited about a mod that is still
     * on, so putting mods back after Steam's check cannot re-enable the mod a crash names before the player chose.
     */
    suspend fun awaitReapplyAllowed() {
        (library.state.value.game as? GameStatus.Ready)?.root?.let { root -> safely { look(root, clock.now()) } }
        combine(published, library.state, ::holdsReapply).first { !it }
    }

    fun act(action: CrashAction) {
        scope.launch {
            safely {
                mutex.withLock {
                    when (val shownNow = published.value) {
                        is CrashDialog.Ready -> when (action) {
                            CrashAction.Fix, CrashAction.Dismiss -> {
                                // The library lists the loading folders only on its own changes, so a file swapped in since would still look like the one that crashed.
                                if (action == CrashAction.Fix && shownNow.report.culprits().any { it is Culprit.Foreign }) library.refreshLeftovers().join()
                                val refused = if (action == CrashAction.Fix) shownNow.report.fixes(library.state.value).mapNotNull { apply(it) }.firstOrNull() else null
                                if (refused != null) published.value = shownNow.copy(problem = refused)
                                else {
                                    remember(shownNow.report.dump)
                                    close()
                                }
                            }
                            CrashAction.FindTheMod -> if ((shownNow.report.blame as? Blame.Unattributed)?.canSearch == true) begin(shownNow.report)
                            else -> Unit
                        }
                        is CrashDialog.Round -> when (action) {
                            is CrashAction.DidItCrash -> loaded().search?.let { journal ->
                                if (shownNow.step == RoundStep.AskDidItCrash) journal.pending?.let { advance(journal.answered(it, action.crashed)) }
                            }
                            CrashAction.StopSearching, CrashAction.Dismiss -> loaded().search?.let { finish(it.copy(pending = null, stopped = true)) } ?: close()
                            CrashAction.TryAgain -> if (shownNow.problem != null) loaded().search?.let { journal ->
                                library.retryChoices()
                                prepare(journal)
                            }
                            else -> Unit
                        }
                        is CrashDialog.Found -> {
                            if (action == CrashAction.Fix) shownNow.mods.mapNotNull { fixFor(it, library.state.value) }.forEach { apply(it) }
                            if (action == CrashAction.Fix || action == CrashAction.Dismiss) close()
                        }
                        is CrashDialog.NotAMod -> if (action == CrashAction.Dismiss) close()
                        is CrashDialog.ProfileNotBack -> when (action) {
                            CrashAction.TryAgain -> loaded().search?.let { finish(it) } ?: close()
                            CrashAction.Dismiss -> close()
                            else -> Unit
                        }
                        CrashDialog.Looking, null -> Unit
                    }
                }
            }
        }
    }

    /** Null once [fix] is under way; else why it was refused. Turning off and reinstalling report through the library. */
    private suspend fun apply(fix: Fix): LibraryProblem? {
        val refused = when (fix) {
            is Fix.TurnOff -> null.also { library.setEnabled(fix.installId, false) }
            is Fix.Reinstall -> null.also { library.reinstall(fix.installId) }
            is Fix.MoveOut -> (library.moveOut(listOf(fix.leftover)) as? LeftoverOutcome.Refused)?.problem
        }
        log("Crash fix: $fix" + refused?.let { ", refused: $it" }.orEmpty())
        return refused
    }

    private fun close() {
        shown = null
        published.value = null
    }

    private fun holdsReapply(dialog: CrashDialog?, state: LibraryState): Boolean = when (dialog) {
        CrashDialog.Looking -> true
        is CrashDialog.Ready -> dialog.report.culprits().any { it is Culprit.Mod && fixFor(it, state) != null }
        null, is CrashDialog.Round, is CrashDialog.Found, is CrashDialog.NotAMod, is CrashDialog.ProfileNotBack -> false
    }

    /**
     * Copies the player's profile to a scratch one and runs the first launch there; their own profile is never edited.
     * The scratch profile is made active only once the journal that leads back from it is saved.
     */
    private suspend fun begin(report: CrashReport) {
        val book = library.state.value.shownProfiles ?: return
        val scratch = when (val made = library.createProfile(NewProfile(freeProfileName(SearchProfile, book.profiles), book.nextColour, ProfileSeed.Copy(book.active), activate = false))) {
            is MutationResult.Done -> made.value
            is MutationResult.Refused -> return log("Couldn't start the search: ${made.problem}")
        }
        val journal = SearchJournal(report.dump.value, report.signature, report.modsOn, book.active.value, scratch.value, report.secondsIn)
        if (!save(loaded().copy(search = journal)) || library.switchProfile(scratch) is MutationResult.Refused) {
            restore(journal)
            return log("Couldn't start the search: its journal or profile was not saved")
        }
        remember(report.dump)
        log("Finding the mod behind ${report.dump.value} among ${journal.all.size} mods")
        advance(journal)
    }

    /** Saves [journal], then sets up its next launch or ends with what it found. */
    private suspend fun advance(journal: SearchJournal) {
        when (val step = nextStep(journal.all, journal.history)) {
            is Step.Run -> {
                val next = journal.copy(pending = step.on)
                save(loaded().copy(search = next))
                prepare(next)
            }
            is Step.Found -> {
                log("The search found ${step.mods.size} mod(s) after ${journal.history.size} launches")
                finish(journal)
            }
            Step.NotAMod -> {
                log("The search found no mod: it crashed with every mod off")
                finish(journal)
            }
        }
    }

    /**
     * Puts the player's profile back, then says what the search found unless it was stopped; until the profile is back,
     * says why not, and the journal stays for another try. True once it is back.
     */
    private suspend fun finish(journal: SearchJournal): Boolean {
        save(loaded().copy(search = journal))
        restore(journal)?.let { problem ->
            published.value = CrashDialog.ProfileNotBack(problem)
            log("Couldn't put the profile back after the search: $problem")
            return false
        }
        val step = if (journal.stopped) null else nextStep(journal.all, journal.history)
        val titles = (library.state.value.library as? LibraryStatus.Ready)?.records.orEmpty().associate { it.installId to it.title }
        when (step) {
            is Step.Found -> published.value = CrashDialog.Found(journal.all.filter { it in step.mods }.map { Culprit.Mod(it, titles[it] ?: it) })
            Step.NotAMod -> published.value = CrashDialog.NotAMod(library.state.value.mountedNow().orEmpty().mapNotNull { (it.by as? Mounted.Foreign)?.name })
            is Step.Run, null -> close()
        }
        return true
    }

    private suspend fun prepare(journal: SearchJournal) {
        val on = journal.pending ?: return
        val round = round(journal, RoundStep.Preparing)
        published.value = round
        following?.cancel()
        turnOnOnly(journal, on)?.let { problem ->
            published.value = round.copy(problem = problem)
            return log("Couldn't set up search launch ${round.number}: $problem")
        }
        following = scope.launch { library.state.first { state -> mutex.withLock { setUp(round.number, journal, state) } } }
    }

    /** Saves the scratch profile with exactly [on] of this game's mods on, whatever it held; null once saved, else why not. */
    private suspend fun turnOnOnly(journal: SearchJournal, on: Set<String>): LibraryProblem? {
        val state = library.state.value
        val root = (state.game as? GameStatus.Ready)?.root ?: return LibraryProblem.GameNotFound
        val scratch = state.shownProfiles?.profiles?.firstOrNull { it.id.value == journal.scratch } ?: return LibraryProblem.ProfileNotFound
        for (id in scratch.orders[root].orEmpty()) {
            if ((id in scratch.enabled) == (id in on)) continue
            (library.setMembership(scratch.id, id, id in on) as? MutationResult.Refused)?.let { return it.problem }
        }
        return null
    }

    /** Follows the library setting up launch [number]: ready once its files are [journal]'s, saying why while they can't be. True once there is nothing more to follow. */
    private fun setUp(number: Int, journal: SearchJournal, state: LibraryState): Boolean {
        val shownNow = published.value as? CrashDialog.Round ?: return true
        if (shownNow.number != number || shownNow.step != RoundStep.Preparing) return true
        val ready = state.choiceSync == ChoiceSync.Settled && !state.saving && state.setUpFor(journal)
        published.value = if (ready) shownNow.copy(step = RoundStep.ReadyToStart, problem = null) else shownNow.copy(problem = (state.choiceSync as? ChoiceSync.Failed)?.problem)
        return ready
    }

    private fun round(journal: SearchJournal, step: RoundStep, played: Int = 0) = CrashDialog.Round(
        journal.history.size + 1, maxOf(launchesFor(journal.all.size), journal.history.size + 1), journal.pending?.size ?: 0, journal.all.size, step,
        journal.secondsIn, journal.playFor.inWholeSeconds.toInt(), played,
    )

    /** Back to the player's own profile, the scratch one gone, then the journal; safe to run any number of times. Null once done, else what stopped it. */
    private suspend fun restore(journal: SearchJournal): LibraryProblem? {
        val original = ProfileId(journal.original)
        val scratch = ProfileId(journal.scratch)
        val book = library.state.value.shownProfiles ?: return LibraryProblem.LibraryUnavailable(null)
        if (book.active == scratch && book.profiles.any { it.id == original }) (library.switchProfile(original) as? MutationResult.Refused)?.let { return it.problem }
        if (library.state.value.shownProfiles?.profiles?.any { it.id == scratch } == true) (library.deleteProfile(scratch, offerUndo = false) as? MutationResult.Refused)?.let { return it.problem }
        save(loaded().copy(search = null))
        return null
    }

    private suspend fun resume(journal: SearchJournal) {
        val scratch = ProfileId(journal.scratch)
        val book = library.state.first { it.shownProfiles != null }.shownProfiles!!
        if (journal.stopped || book.profiles.none { it.id == scratch } || book.active != scratch) finish(journal)
        else if (journal.pending == null) advance(journal) else prepare(journal)
    }

    /**
     * A launch of the search ended: its own dump, or none after long enough, answers it; anything else asks or tries
     * again. Without a game seen running, as at start or when the put-back check looks, only a new dump says anything;
     * a game that started with other mods than the launch's says nothing, and its dumps are passed over. [fresh] is null
     * when the dumps could not be listed, so the player is asked; [crash] is the newest of them. [closedAlike]: a dump left
     * as the game quit has the searched crash's signature, and only the player knows whether they closed it, so they are asked.
     */
    private suspend fun roundEnded(journal: SearchJournal, session: Seen?, closedAt: Instant, fresh: List<DumpFile>?, crash: Dump?, closedAlike: Boolean): Boolean {
        val on = journal.pending ?: return false
        if (session != null && session.trial != journal) {
            if (!fresh.isNullOrEmpty()) save(loaded().copy(handled = loaded().handled + fresh.map { it.name.value }))
            if (session.trial == null) log("Deadlock ran with other mods than search launch ${journal.history.size + 1} wants, so it answers nothing")
            return true
        }
        if (crash != null) {
            if (crash.signature != journal.signature && journal.strays >= MaxStrays) return !finish(journal.copy(pending = null, stopped = true))
            save(loaded().copy(handled = loaded().handled + fresh.orEmpty().map { it.name.value }))
            if (crash.signature == journal.signature) advance(journal.answered(on, true))
            else {
                save(loaded().copy(search = journal.copy(strays = journal.strays + 1)))
                published.value = round(journal, RoundStep.ReadyToStart)
                log("A search launch crashed differently (${crash.signature}); trying it again")
            }
            return true
        }
        if (session == null && !closedAlike) return true
        val played = session?.let { closedAt - it.at } ?: Duration.ZERO
        if (fresh != null && played >= journal.playFor && !closedAlike) advance(journal.answered(on, false))
        else published.value = round(journal, RoundStep.AskDidItCrash, played.inWholeSeconds.toInt())
        return true
    }

    /**
     * The game was seen closed at [closedAt]; a launch of the search lasted until then, however long its dumps take to
     * read. The session seen running ends at the first look after it, so whichever of the watch and the put-back's check
     * looks first judges it, and the other finds no session to judge again.
     */
    private suspend fun look(root: GameRoot, closedAt: Instant) = mutex.withLock {
        val session = seen
        seen = null
        endAftermath(session)
        val listed = when (val listing = dumps.list(root)) {
            is DumpListing.Listed -> listing.files
            is DumpListing.Unreadable -> null.also { log("Couldn't list Deadlock's crash dumps: ${listing.reason}") }
        }
        listed?.mapTo(HashSet()) { it.name.value }?.let { onDisk ->
            val handled = loaded().handled
            if (!onDisk.containsAll(handled)) save(loaded().copy(handled = handled.filterTo(HashSet()) { it in onDisk }))
        }
        val record = loaded()
        val unseen = listed?.filter { it.stamp.modifiedAt > record.baselineMs && it.name.value !in record.handled && it.name != shown && closedAt - it.writtenAt < MaxAge }
            ?.sortedByDescending { it.stamp.modifiedAt }
        var crash: Dump? = null
        val closed = mutableListOf<Dump>()
        for (file in unseen.orEmpty()) {
            val dump = readSettled(root, file).let { (settled, parts) -> Dump.parse(settled, parts) }
            if (!dump.closedByPlayer) {
                crash = dump
                break
            }
            closed += dump
            save(loaded().copy(handled = loaded().handled + file.name.value))
            log("Deadlock stopped while quitting: ${dump.signature}, ${file.name.value}; not shown")
        }
        val fresh = unseen?.filter { it.name.value !in loaded().handled }
        record.search?.let { journal -> if (roundEnded(journal, session, closedAt, fresh, crash, closed.any { it.signature == journal.signature })) return@withLock }
        val dump = crash ?: return@withLock
        val passedOver = fresh.orEmpty().filter { it.name != dump.file.name }.map { it.name.value }
        if (passedOver.isNotEmpty()) loaded().let { save(it.copy(handled = it.handled + passedOver)) }
        val file = dump.file
        val world = session?.takeIf { it.at in dump.session.startedAt - StartSlack..dump.session.crashedAt }
            ?.let { World(it.state, World.Provenance.FrozenAtStart) } ?: World(library.state.value, World.Provenance.ReadNow)
        if (dump.needsCheck) published.value = CrashDialog.Looking
        val blame = blame(dump, world, lookups(root, world))
        shown = file.name
        val modsOn = world.mounts.mapNotNull { (it.by as? Mounted.Managed)?.installId }.distinct()
        val secondsIn = dump.session.uptime?.inWholeSeconds?.toInt() ?: 0
        published.value = CrashDialog.Ready(CrashReport(file.name, blame, dump.contentMarkedCorrupt, secondsIn, details(dump, blame, world), dump.signature, modsOn))
        if (dump.contentMarkedCorrupt) save(loaded().copy(aftermathSinceMs = closedAt.toEpochMilliseconds()))
        log("Deadlock crashed: ${dump.signature}, ${blame.level()}, ${file.name.value}, ${world.provenance}")
    }

    /** Re-lists until the dump has stopped growing; the handler finishes within about a second of the game ending. */
    private suspend fun readSettled(root: GameRoot, first: DumpFile): Pair<DumpFile, MinidumpParts?> {
        var file = first
        repeat(SettleTries) {
            when (val read = if (file.stamp.sizeBytes > 0) dumps.read(root, file.name) else DumpRead.StillWriting) {
                is DumpRead.Present -> return file to read.parts
                is DumpRead.Unreadable -> return file to null.also { log("Couldn't read ${file.name.value}: ${read.reason}") }
                DumpRead.StillWriting -> {
                    delay(SettleStep)
                    file = (dumps.list(root) as? DumpListing.Listed)?.files?.firstOrNull { it.name == file.name } ?: return file to null
                }
            }
        }
        return file to null
    }

    /**
     * The files a blame reads; one that fails to read leaves its index unread or its check cut short, so the dialog still
     * answers. A check reads while the library is free to change, so it looks at the records and the files' stamps before
     * and after: any difference, and what it read may not be what the records place there.
     */
    private fun lookups(root: GameRoot, world: World) = Lookups(
        index = { by -> readOr(ResourceIndex.Unavailable) { indexes?.of(by, world.records, root) ?: ResourceIndex.Unavailable } },
        check = { sets, depth ->
            val unread = IntegrityReport.Partial(emptyMap(), 0, sets.size)
            readOr<IntegrityReport?>(unread) {
                val (placed, before) = library.readingPlaced { records -> placedNow(sets, records)?.let { it to stamps(root, it) } } ?: return@readOr null
                if (before == null) return@readOr unread
                val report = integrity.verify(root, placed, depth)
                val after = library.readingPlaced { records -> if (placedNow(sets, records) == placed) stamps(root, placed) else null }
                report.takeIf { after == before }
            }
        },
    )

    /** Each file of [sets] as its folder lists it; nothing when a folder cannot be listed. */
    private suspend fun stamps(root: GameRoot, sets: List<CheckedSet>): List<FileStamp?>? {
        val paths = sets.flatMap { listOf(it.directory) + it.chunks.values }
        val folders = paths.map { it.substringBeforeLast('/') }.distinct().associateWith { folder ->
            (inventory.list(root, folder.removePrefix(SetFolder.GameSegments.joinToString("/", postfix = "/"))) as? FolderListing.Listed)?.entries ?: return null
        }
        return paths.map { path -> folders.getValue(path.substringBeforeLast('/')).firstOrNull { it.name == path.substringAfterLast('/') }?.stamp }
    }

    private suspend fun <T> readOr(unread: T, read: suspend () -> T): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Couldn't read the mods' files after the crash: ${e.message ?: e::class.simpleName}")
        unread
    }

    private suspend fun endAftermath(session: Seen?) {
        val since = loaded().aftermathSinceMs ?: return
        val over = session != null && session.at.toEpochMilliseconds() > since && library.state.value.loading is ModLoading.Loads
        if (over || clock.now() - Instant.fromEpochMilliseconds(since) > AftermathAge) save(loaded().copy(aftermathSinceMs = null))
    }

    private suspend fun remember(name: DumpName) {
        save(loaded().copy(handled = loaded().handled + name.value))
    }

    private suspend fun loaded(): CrashRecord = record ?: (
        try {
            data.read(FileName)?.let { Json.decodeFromString<CrashRecord>(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: CrashRecord(baselineMs = clock.now().toEpochMilliseconds()).also { save(it) }
        ).also { record = it }

    /** True once [next] is on disk; it is the record in memory either way. */
    private suspend fun save(next: CrashRecord): Boolean {
        record = next
        return try {
            data.write(FileName, Json.encodeToString(next))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Couldn't save the crash record: ${e.message}")
            false
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("The crash watch failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private companion object {
        const val FileName = "crash-record.json"
        val MaxAge: Duration = 72.hours
        val AftermathAge: Duration = 7.days
        val StartSlack: Duration = 60.seconds
        val SettleStep: Duration = 500.milliseconds
        const val SettleTries = 20
        const val MaxStrays = 2
        const val SearchProfile = "Finding the crash"
    }
}

private fun SearchJournal.answered(on: Set<String>, crashed: Boolean) = copy(history = history + TrialResult(on, crashed), pending = null, strays = 0)

/** The files stand as [journal]'s launch wants: its scratch profile saved active, and exactly its mods placed to load. */
private fun LibraryState.setUpFor(journal: SearchJournal): Boolean {
    val placed = mountedNow() ?: return false
    return profiles?.active?.value == journal.scratch && placed.mapNotNullTo(HashSet()) { (it.by as? Mounted.Managed)?.installId } == journal.pending
}

private fun Blame.level(): String = when (this) {
    is Blame.Named -> "named"
    is Blame.Suspect -> "suspect"
    is Blame.Damaged -> "damaged"
    is Blame.Unattributed -> "unattributed (${why.name})"
}

private fun details(dump: Dump, blame: Blame, world: World): String = buildList {
    addAll(dump.summary)
    add("Crash file ${dump.file.name.value}")
    add(
        "Hideout: " + when (blame) {
            is Blame.Named -> "${blame.file.slot.label()} is ${blame.culprit.label()}"
            is Blame.Suspect -> "${blame.resource.value} loads from ${blame.culprit.label()}"
            is Blame.Damaged -> "${blame.culprit.label()} is damaged (${blame.damage.label()})" + blame.alsoDamaged.joinToString("") { ", and ${it.label()}" }
            is Blame.Unattributed -> "no mod named (${blame.why.name})"
        } + ", ${world.mounts.size} mounted",
    )
}.joinToString("\n")

private fun gg.hideouthq.core.library.Slot.label(): String = "${folder.segments.last()}/${pak.stem}"

private fun Culprit.label(): String = when (this) {
    is Culprit.Mod -> "\"$title\""
    is Culprit.Foreign -> name
}

private fun Damage.label(): String = when (this) {
    Damage.TreeUnreadable -> "its file list"
    is Damage.PayloadMismatch -> resource.value
}
