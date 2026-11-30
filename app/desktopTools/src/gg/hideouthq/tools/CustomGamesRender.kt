package gg.hideouthq.tools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import gg.hideouthq.App
import gg.hideouthq.AppContainer
import gg.hideouthq.core.customgames.CustomGamesPlatform
import gg.hideouthq.core.customgames.FirewallDecision
import gg.hideouthq.core.customgames.MenusBlock
import gg.hideouthq.core.customgames.ModeListing
import gg.hideouthq.core.customgames.parseListing
import gg.hideouthq.core.customgames.solo
import gg.hideouthq.core.data.Preferences
import gg.hideouthq.core.data.ProcessScan
import gg.hideouthq.core.data.fake.FakeCustomGamesFeed
import gg.hideouthq.core.data.fake.FakeCustomGamesPlatform
import gg.hideouthq.core.data.fake.FakeProcesses
import gg.hideouthq.core.data.fake.MemoryStorage
import gg.hideouthq.core.designsystem.image.RemoteImages
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.inCitadel
import gg.hideouthq.core.navigation.Route
import gg.hideouthq.core.network.hideoutHttpClient
import gg.hideouthq.core.ui.LocalWindowChrome
import gg.hideouthq.data.CoilRemoteImages
import gg.hideouthq.rememberHideoutAppState
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

fun main(args: Array<String>) {
    val listing = File(requireNotNull(args.firstOrNull()) { "Name the folder that holds hideout.json and its art" })
    val outDir = File(args.getOrNull(1) ?: "build/customgames-render").apply { mkdirs() }
    val client = hideoutHttpClient(OkHttp.create(), "Hideout custom games render tool (dev evidence; not shipped)")
    val images = CoilRemoteImages(client, File(outDir, "image-cache"))
    val targets = customGamesTargets(images, listing)
    val selected = selectTargets(args.getOrNull(2), targets.map { it.name })
    targets.filter { it.name in selected }.forEach { target ->
        runScript(
            outDir, target.name, target.widthDp, target.heightDp, target.content,
            outputDirectory = File(outDir, target.name), coroutineContext = Dispatchers.Main.immediate,
        ) {
            waitForLocalImages()
            target.script(this)
        }
    }
}

private class CustomGamesTarget(val name: String, val widthDp: Int, val heightDp: Int, val content: @Composable () -> Unit, val script: Script.() -> Unit)

/** The page target checks Bebop Wars's own words, so with another mode's folder pick other targets, such as library and host. */
private fun customGamesTargets(images: RemoteImages, folder: File): List<CustomGamesTarget> {
    val app: @Composable (Route) -> Unit = { start -> CustomGamesApp(images, folder, start) }
    val listing = listingIn(folder)
    return listOf(
        CustomGamesTarget("page", 1440, 1900, { app(Route.CustomGames) }) {
            openMode(listing)
            check(hasText("Hook pulled teammates home.")) { "the banner shows the listing's summary" }
            check(hasText("Higher score after 8 minutes, then sudden death")) { "the side panel shows the listing's facts" }
            check(hasText("The canal")) { "the legend shows under the map" }
            capture("page")
        },
        CustomGamesTarget("page_compact", 1000, 2000, { app(Route.CustomGames) }) {
            openMode(listing)
            capture("page_compact")
        },
        CustomGamesTarget("library", 1440, 900, { app(Route.CustomGames) }) {
            capture("library")
            moveTo(nodes().first { it.hasLabel(listing.name) })
            advance(600)
            capture("bebop_hovered")
        },
        CustomGamesTarget("optin", 1440, 900, { CustomGamesApp(images, folder, Route.CustomGames, inGame = null) }) {
            optInShown()
            capture("optin")
            clickLabel("Turn on")
            advance(600)
            check(!hasText(OptInTitle)) { "Turn on answers the question for good" }
            capture("optin_answered")
        },
        CustomGamesTarget("optin_compact", 1000, 700, { CustomGamesApp(images, folder, Route.CustomGames, inGame = null) }) {
            optInShown()
            capture("optin_compact")
            clickLabel("Not now")
            advance(600)
            check(!hasText(OptInTitle)) { "Not now answers it too" }
        },
        CustomGamesTarget("firewall_ask", 1440, 900, { CustomGamesApp(images, folder, Route.CustomGames, inGame = null, platform = asking()) }) { firewallAskThrough("firewall_ask") },
        CustomGamesTarget("firewall_ask_compact", 1000, 700, { CustomGamesApp(images, folder, Route.CustomGames, inGame = null, platform = asking()) }) { firewallAskThrough("firewall_ask_compact") },
        CustomGamesTarget("servers", 1440, 900, { app(Route.CustomGames) }) {
            clickLabel("Servers")
            advance(600)
            check(hasText("Play without hosting")) { "the Servers tab says what is coming" }
            check(!hasText("Search modes")) { "the Servers tab shows no search or filters" }
            capture("servers")
            clickLabel("Tell me when servers are live")
            advance(600)
            check(hasText("Done. We’ll let you know in Hideout.")) { "the notify switch says it is on" }
            capture("servers_notify_on")
        },
        CustomGamesTarget("servers_compact", 1000, 1000, { app(Route.CustomGames) }) {
            clickLabel("Servers")
            advance(600)
            capture("servers_compact")
        },
        CustomGamesTarget("discover", 1440, 2600, { app(Route.Discover) }) {
            capture("discover")
        },
        CustomGamesTarget("library_wide", 1920, 900, { app(Route.CustomGames) }) {
            capture("library_wide")
        },
        CustomGamesTarget("discover_wide", 1920, 2600, { app(Route.Discover) }) {
            capture("discover_wide")
        },
        CustomGamesTarget("host", 1440, 1000, { app(Route.CustomGames) }) { hostThrough("host", listing) },
        CustomGamesTarget("host_running", 1440, 1000, { CustomGamesApp(images, folder, Route.CustomGames, running = true) }) { hostThrough("host_running", listing) },
        CustomGamesTarget("menus_blocked_mod", 1440, 1000, { CustomGamesApp(images, folder, Route.CustomGames, blockedBy = ::firstLibrarySet) }) {
            blockedThrough("menus_blocked_mod", listing, "replaces Deadlock’s main menu, so Hideout’s menus can’t load. Turn it off while you play Hideout games")
        },
        CustomGamesTarget("menus_blocked_other", 1440, 1000, { CustomGamesApp(images, folder, Route.CustomGames, blockedBy = { MenusBlock("citadel/addons", "pak99_dir.vpk") }) }) {
            blockedThrough("menus_blocked_other", listing, "pak99_dir.vpk in citadel/addons replaces Deadlock’s main menu")
        },
        CustomGamesTarget("menus_blocked_dev", 1440, 1000, { CustomGamesApp(images, folder, Route.CustomGames, blockedBy = { MenusBlock("citadel/modlock_dev/31bb65da30bd1ed1", "pak01_dir.vpk") }) }) {
            blockedThrough("menus_blocked_dev", listing, "Stop the Modlock dev session and close Deadlock")
        },
        CustomGamesTarget("join", 1440, 1000, { CustomGamesApp(images, folder, Route.CustomGames, link = FakeCustomGamesPlatform.SampleCode.shown) }) { joinThrough("join") },
        CustomGamesTarget("join_running", 1440, 1000, { CustomGamesApp(images, folder, Route.CustomGames, running = true, link = FakeCustomGamesPlatform.SampleCode.shown) }) { joinThrough("join_running") },
    )
}

private fun Script.hostThrough(name: String, listing: ModeListing) {
    openMode(listing)
    clickLabel(if (listing.solo) "Play" else "Host a game")
    waitForLocalImages()
    capture("${name}_dialog")
    clickLabel("Start game")
    waitForLocalImages()
    capture("${name}_started")
}

private fun Script.blockedThrough(name: String, listing: ModeListing, says: String) {
    openMode(listing)
    clickLabel(if (listing.solo) "Play" else "Host a game")
    waitForLocalImages()
    clickLabel("Start game")
    waitForLocalImages()
    check(hasText(says)) { "the page says what is in the way and what to do" }
    check(!hasText("Its files couldn’t be downloaded or set up")) { "no download failure is claimed" }
    capture(name)
}

/** The pack of the first set the sample library has on, as another tool's `addons` line would load it ahead of the menus. */
private fun firstLibrarySet(app: AppContainer): MenusBlock? =
    (app.modLibrary.state.value.library as? LibraryStatus.Ready)?.records?.firstNotNullOfOrNull { it.numbers.firstOrNull() }
        ?.let { MenusBlock("citadel/${it.folder.inCitadel}", "${it.pak.stem}_dir.vpk", it.folder) }

private fun Script.joinThrough(name: String) {
    waitForLocalImages()
    capture("${name}_dialog")
    clickLabel("Join game")
    waitForLocalImages()
    capture("${name}_started")
}

private const val OptInTitle = "Play Hideout games inside Deadlock"

/** A computer whose firewall hasn't seen the game server yet, and whose question stays up. */
private fun asking() = FakeCustomGamesPlatform().apply {
    firewall = FirewallDecision.Unknown
    firewallGate = CompletableDeferred()
}

private fun Script.firewallAskThrough(name: String) {
    optInShown()
    clickLabel("Turn on")
    waitForLocalImages()
    check(hasText("Windows may ask about Hideout’s game server. Either answer is fine.")) { "Hideout's line stays while Windows asks" }
    capture(name)
}

private fun Script.optInShown() {
    waitForLocalImages()
    check(hasText(OptInTitle)) { "the page asks before Hideout's UI goes into Deadlock" }
    check(hasText("Hideout games show up on the Play page and in Custom Match")) { "the first point" }
    check(hasText("Friends’ invites pop up in game")) { "the second point" }
    check(hasText("Stop or Leave from the Esc menu")) { "the third point" }
    check(hasText("Hideout adds a small menus file to Deadlock’s folder. Turn it off any time in Settings.")) { "what it changes" }
    check(shows("Turn on") && shows("Not now")) { "both answers" }
}

private fun Script.openMode(listing: ModeListing) {
    moveTo(nodes().first { it.hasLabel(listing.name) })
    click()
    waitForLocalImages()
}

/** Coil reads the folder's files on its own threads, which [Script.advance]'s fake clock never waits for. */
private fun Script.waitForLocalImages() {
    repeat(20) {
        advance(50)
        runUiQueue(150)
    }
}

@Composable
private fun CustomGamesApp(
    images: RemoteImages, folder: File, start: Route, running: Boolean = false, link: String? = null, inGame: Boolean? = true,
    platform: FakeCustomGamesPlatform = FakeCustomGamesPlatform(), blockedBy: ((AppContainer) -> MenusBlock?)? = null,
) {
    CompositionLocalProvider(LocalWindowChrome provides RenderedWindowChrome) {
        val container = remember {
            var made: AppContainer? = null
            val computer = blockedBy?.let { pick ->
                object : CustomGamesPlatform by platform {
                    override suspend fun menusBlockedBy(game: GameRoot): MenusBlock? = made?.let(pick)
                }
            } ?: platform
            val feed = FakeCustomGamesFeed.Placeholder.copy(modes = listOf(FakeCustomGamesFeed.BebopWars.copy(listing = listingIn(folder))))
            val preferences = Preferences(MemoryStorage()).also {
                runBlocking {
                    it.setCustomGames(true)
                    inGame?.let { on -> it.setInGameUi(on) }
                }
            }
            val processes = FakeProcesses(if (running) ProcessScan.Seen(game = true) else ProcessScan.Seen())
            AppContainer.fake(images = images, processes = processes, preferences = preferences, customGamesPlatform = computer, customGamesFeed = feed).also { app ->
                made = app
                link?.let { app.customGames?.openLink(it) }
            }
        }
        App(rememberHideoutAppState(container, start))
    }
}

private fun listingIn(folder: File): ModeListing {
    val json = Json.parseToJsonElement(File(folder, "hideout.json").readText()).jsonObject
    return checkNotNull(parseListing(json) { File(folder, it).toURI().toString() }) { "$folder/hideout.json breaks a listing rule" }
}
