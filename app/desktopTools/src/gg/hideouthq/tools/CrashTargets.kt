package gg.hideouthq.tools

import androidx.compose.runtime.Composable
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
import gg.hideouthq.core.data.fake.MemoryStorage
import gg.hideouthq.core.data.fake.SampleGameInfo
import gg.hideouthq.core.data.fake.SampleGameRoot
import gg.hideouthq.core.data.fake.sampleGameFiles
import gg.hideouthq.core.data.fake.sampleLibraryManifest
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.ResourceIndex
import gg.hideouthq.core.library.ResourceIndexSource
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
    Target("crash_search_round", 1440, 900, interact = { clickLabel("Find the mod for me"); advance(1_500) }) { CrashApp(Crash.NoMod) },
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

@Composable
private fun CrashApp(crash: Crash, steamChecked: Boolean = false) = AppWith({
    val config = FakeConfig(gameInfo = if (steamChecked) SampleGameInfo.Rewritten else SampleGameInfo.HideoutBlock)
    val files = sampleGameFiles(config).apply {
        if (crash == Crash.Foreign) putBytes(SampleGameRoot, "game/citadel/addons/pak${ForeignPak}_dir.vpk", ByteArray(64))
    }
    val dumps = FixtureDump(crash, config)
    AppContainer.fake(
        config, files = files,
        crashDumps = dumps,
        crashData = MemoryStorage(mapOf("crash-record.json" to """{"baselineMs":0}""")),
        resourceIndexSource = ResourceIndexSource { _, _, _ -> ResourceIndex.Ready(mapOf("panorama/layout/hud.vxml_c" to 1L)) },
        integrity = FirstSetDamaged,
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
