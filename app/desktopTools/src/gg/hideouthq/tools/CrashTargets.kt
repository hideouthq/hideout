package gg.hideouthq.tools

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import gg.hideouthq.AppContainer
import gg.hideouthq.core.crash.Budget
import gg.hideouthq.core.crash.CheckedSet
import gg.hideouthq.core.crash.CrashDumps
import gg.hideouthq.core.crash.Damage
import gg.hideouthq.core.crash.Depth
import gg.hideouthq.core.crash.DumpFile
import gg.hideouthq.core.crash.DumpListing
import gg.hideouthq.core.crash.DumpName
import gg.hideouthq.core.crash.DumpRead
import gg.hideouthq.core.crash.FaultRecord
import gg.hideouthq.core.crash.IntegrityCheck
import gg.hideouthq.core.crash.IntegrityReport
import gg.hideouthq.core.crash.MinidumpParts
import gg.hideouthq.core.crash.ResourcePath
import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.data.fake.FakeConfig
import gg.hideouthq.core.data.fake.InMemoryLibraryStore
import gg.hideouthq.core.data.fake.MemoryStorage
import gg.hideouthq.core.data.fake.SampleGameInfo
import gg.hideouthq.core.data.fake.SampleGameRoot
import gg.hideouthq.core.data.fake.sampleGameFiles
import gg.hideouthq.core.data.fake.sampleLibraryManifest
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.ProfileBook
import gg.hideouthq.core.library.ProfileColour
import gg.hideouthq.core.library.ProfileId
import gg.hideouthq.core.library.ResourceIndex
import gg.hideouthq.core.library.ResourceIndexSource
import gg.hideouthq.core.library.relativePath
import gg.hideouthq.core.navigation.Route
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

internal val crashTargets: List<Target> = listOf(
    Target("crash_named", 1440, 900) { CrashApp(Crash.Named) },
    Target("crash_named_narrow", 840, 700, scale = 1f) { CrashApp(Crash.Named) },
    Target("crash_named_details", 1440, 900, interact = { clickLabel("Details") }) { CrashApp(Crash.Named) },
    Target("crash_named_steam_checked", 1440, 900) { CrashApp(Crash.Named, steamChecked = true) },
    Target("crash_named_foreign", 1440, 900) { CrashApp(Crash.Foreign) },
    Target("crash_suspect", 1440, 900) { CrashApp(Crash.Suspect) },
    Target("crash_damaged", 1440, 900) { CrashApp(Crash.Damaged) },
    Target("crash_no_mod", 1440, 900) { CrashApp(Crash.NoMod) },
    Target("crash_no_mod_narrow", 840, 700, scale = 1f) { CrashApp(Crash.NoMod) },
    Target("crash_search_round", 1440, 900, interact = { clickLabel("Find the mod for me"); advance(1_500) }) { CrashApp(Crash.NoMod, everyFile = true) },
    Target("crash_search_round_not_set_up", 1440, 900, interact = { clickLabel("Find the mod for me"); advance(1_500) }) { CrashApp(Crash.NoMod) },
    Target("crash_found", 1440, 900) { SearchApp(Searched.Found) },
    Target("crash_found_together", 1440, 900) { SearchApp(Searched.FoundTogether) },
    Target("crash_not_a_mod", 1440, 900) { SearchApp(Searched.NotAMod) },
    Target("crash_not_a_mod_foreign", 1440, 900) { SearchApp(Searched.NotAMod, foreign = true) },
    Target("crash_profile_not_back", 1440, 900) { SearchApp(Searched.Found, saves = false) },
)

/** Each level, from the real dump of the scenario that shows it, its slot and search path moved onto the sample library's mods. */
private enum class Crash(val scenario: String) {
    Named("proton/vpk-directory-corrupt"),
    Foreign("proton/vpk-directory-corrupt"),
    Suspect("proton/panorama-layout-broken"),
    Damaged("proton/vpk-chunk-corrupt-access-violation"),
    NoMod("proton/mod-mounted-engine-crash"),
}

private const val ForeignPak = 60

/** The sample library's mods in the catalogue, with covers, so the dialog's mod row shows the cover its library row does. */
private object SampleCovers : PaintedCovers(
    mapOf(
        "mod-551201" to (Color(0xFF5A1A2E) to Color(0xFFE85D75)),
        "mod-551202" to (Color(0xFF2B2D42) to Color(0xFFF4A261)),
        "mod-551203" to (Color(0xFF1B4332) to Color(0xFF95D5B2)),
        "mod-551204" to (Color(0xFF14213D) to Color(0xFF8ECAE6)),
    ),
)

@Composable
private fun CrashApp(crash: Crash, steamChecked: Boolean = false, everyFile: Boolean = false) = AppWith({
    val config = FakeConfig(gameInfo = if (steamChecked) SampleGameInfo.Rewritten else SampleGameInfo.HideoutBlock, catalogued = SampleCovers.mods)
    val files = sampleGameFiles(config).apply {
        if (everyFile) sampleLibraryManifest(config).records.forEach { record -> record.files.forEach { putFile(record.gameRoot, it.relativePath(record), it.sizeBytes, it.sha256) } }
        if (crash == Crash.Foreign) putBytes(SampleGameRoot, "game/citadel/addons/pak${ForeignPak}_dir.vpk", ByteArray(64))
    }
    val dumps = FixtureDump(crash, config)
    AppContainer.fake(
        config, files = files, images = SampleCovers,
        crashDumps = dumps,
        crashData = MemoryStorage(mapOf("crash-record.json" to """{"baselineMs":0}""")),
        resourceIndexSource = ResourceIndexSource { _, _, _ -> ResourceIndex.Ready(mapOf("panorama/layout/hud.vxml_c" to 1L)) },
        integrity = FirstSetDamaged,
    )
}, Route.Library)

/** How a search ended: Hideout restarts with its journal one answer from the end, in the scratch profile it made. */
private enum class Searched(val history: String) {
    Found("""[{"on":[],"crashed":false},{"on":["lilith"],"crashed":true}]"""),
    FoundTogether("""[{"on":[],"crashed":false},{"on":["lilith"],"crashed":false},{"on":["werecat"],"crashed":false}]"""),
    NotAMod("""[{"on":[],"crashed":true}]"""),
}

/** With [foreign], a set Hideout did not install sits in `addons`; without [saves], the install list cannot be saved, so the profile cannot go back. */
@Composable
private fun SearchApp(searched: Searched, foreign: Boolean = false, saves: Boolean = true) = AppWith({
    val config = FakeConfig(catalogued = SampleCovers.mods)
    val manifest = sampleLibraryManifest(config)
    val main = manifest.profiles.activeProfile
    val scratch = main.copy(id = ProfileId("finding-the-crash"), name = "Finding the crash", colour = ProfileColour.Blue)
    val journal = """{"dump":"deadlock_2026_1129_061500_0_crash.mdmp","signature":"fault:c0000005:engine2.dll","all":["lilith","werecat"],""" +
        """"original":"${main.id.value}","scratch":"${scratch.id.value}","repro":{"map":"new_player_basics","secondsIn":40},"playForMs":70000,"history":${searched.history}}"""
    AppContainer.fake(
        config, images = SampleCovers,
        files = sampleGameFiles(config).apply { if (foreign) putBytes(SampleGameRoot, "game/citadel/addons/pak${ForeignPak}_dir.vpk", ByteArray(64)) },
        libraryStore = InMemoryLibraryStore(manifest.copy(profiles = ProfileBook(scratch.id, manifest.profiles.profiles + scratch))).apply {
            if (!saves) refuse = { "the disk is full" }
        },
        crashData = MemoryStorage(mapOf("crash-record.json" to """{"baselineMs":0,"search":$journal}""")),
    )
}, Route.Library)

/** The scenario's own dump, served as if the game had just written it. */
private class FixtureDump(private val crash: Crash, private val config: FakeConfig) : CrashDumps {
    private val folder = File("app/shared/testResources/crash/${crash.scenario}")
    private val info = Json.parseToJsonElement(File(folder, "dump0.json").readText()).jsonObject
    private val name = DumpName.parse(info.getValue("file").jsonPrimitive.content)!!
    private val written = System.currentTimeMillis()

    override suspend fun list(root: GameRoot): DumpListing = DumpListing.Listed(listOf(DumpFile(name, FileStamp(info.getValue("bytes").jsonPrimitive.content.toLong(), written))))

    override suspend fun read(root: GameRoot, name: DumpName): DumpRead {
        val own = sampleLibraryManifest(config).records.filter { it.enabled }.flatMap { record -> record.sets.mapNotNull(record::numberOf) }.map { it.value }.sorted()
        val slot = if (crash == Crash.Foreign) ForeignPak else own.first()
        val paks = own + listOfNotNull(ForeignPak.takeIf { crash == Crash.Foreign })
        val comment = File(folder, "dump0.comment.txt").readText().lines().filter { !Regex("""^\d+\([0-9.]+\):\s+GAME\s+".*addons\\pak\d+\.vpk" \(vpk\)""").containsMatchIn(it) }
            .joinToString("\n").replace("""addons\pak11""", """addons\pak${slot.toString().padStart(2, '0')}""")
            .replace("Console History (reversed)\n", "Console History (reversed)\n" + paks.joinToString("") { "1(1.0):  GAME  \"S:\\steamapps\\common\\Deadlock\\game\\citadel\\addons\\pak${it.toString().padStart(2, '0')}.vpk\" (vpk)\n" })
        val exception = info.getValue("exception").jsonObject
        val fault = FaultRecord(exception.getValue("code").jsonPrimitive.content.removePrefix("0x").toLong(16), exception.getValue("module").jsonPrimitive.content.substringBefore('+').lowercase())
        return DumpRead.Present(MinidumpParts(comment, fault))
    }
}

/** Sample files carry no bytes to check, so the render says the first mounted set failed its check. */
private object FirstSetDamaged : IntegrityCheck {
    override suspend fun verify(root: GameRoot, sets: List<CheckedSet>, depth: Depth, budget: Budget): IntegrityReport =
        IntegrityReport.Done(if (depth == Depth.Payload) mapOf(sets.first().installId to Damage.PayloadMismatch(ResourcePath("scripts/heroes.vdata_c"))) else emptyMap())
}
