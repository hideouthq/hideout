package gg.hideouthq.core.report

import gg.hideouthq.core.crash.CrashFixtures
import gg.hideouthq.core.crash.Dump
import gg.hideouthq.core.customgames.Choices
import gg.hideouthq.core.customgames.CustomGamesFetch
import gg.hideouthq.core.customgames.GameRecord
import gg.hideouthq.core.customgames.GuestPaths
import gg.hideouthq.core.customgames.InstalledMode
import gg.hideouthq.core.customgames.InviteCode
import gg.hideouthq.core.customgames.LiveSession
import gg.hideouthq.core.customgames.ModeList
import gg.hideouthq.core.customgames.OwnGame
import gg.hideouthq.core.customgames.Player
import gg.hideouthq.core.customgames.Role
import gg.hideouthq.core.customgames.Session
import gg.hideouthq.core.data.FileRead
import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.data.FolderEntry
import gg.hideouthq.core.data.FolderListing
import gg.hideouthq.core.data.InstallDefaults
import gg.hideouthq.core.data.SettingsSnapshot
import gg.hideouthq.core.data.fake.FakeCustomGamesFeed
import gg.hideouthq.core.library.ArchiveIdentity
import gg.hideouthq.core.library.CitadelPath
import gg.hideouthq.core.library.EntryKind
import gg.hideouthq.core.library.FileImage
import gg.hideouthq.core.library.FoundVia
import gg.hideouthq.core.library.GameActivity
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.GameStatus
import gg.hideouthq.core.library.InstalledSource
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.LoadingOwner
import gg.hideouthq.core.library.ModLoading
import gg.hideouthq.core.library.Placement
import gg.hideouthq.core.library.Profile
import gg.hideouthq.core.library.ProfileBook
import gg.hideouthq.core.library.ProfileColour
import gg.hideouthq.core.library.ProfileId
import gg.hideouthq.core.library.SetFolder
import gg.hideouthq.core.library.SetOrigin
import gg.hideouthq.core.library.Slot
import gg.hideouthq.core.library.SubmissionIdentity
import gg.hideouthq.core.library.SubmissionKind
import gg.hideouthq.core.library.VersionPosition
import gg.hideouthq.core.library.directory
import gg.hideouthq.core.library.oneSetRecord
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import gg.hideouthq.core.customgames.InGameConsent

class BugReportTest {
    private val root = GameRoot("/games/Deadlock")
    private val lash = record("lash", "Lash Gold", 101, number = 1)
    private val haze = record("haze", "Haze Hood", 102, number = null)
    private val main = Profile(ProfileId("main"), "Main", ProfileColour.Sage, setOf("lash"), mapOf(root to listOf("lash", "haze")))
    private val ranked = Profile(ProfileId("ranked"), "Ranked", ProfileColour.Blue, setOf("lash", "haze"), mapOf(root to listOf("haze", "lash")))
    private val book = ProfileBook(main.id, listOf(main, ranked))
    private val state = LibraryState(
        game = GameStatus.Ready(root, FoundVia.Steam),
        library = LibraryStatus.Ready(listOf(haze, lash)),
        loading = ModLoading.Loads(LoadingOwner.Hideout),
        deadlock = GameActivity.Closed,
        profiles = book,
        shownProfiles = book,
    )

    @Test
    fun theLibraryAndItsProfilesAreListedInTheActiveLoadOrderWithWhereEachModCameFrom() {
        val text = report(state, FolderListing.Listed(listOf(file("pak01_dir.vpk", 2048))))

        assertSection(
            text,
            """
            ## Game
            Folder: /games/Deadlock, found through Steam
            Deadlock: closed
            Mod loading: on, through Hideout's lines in gameinfo.gi
            Other mod managers open: unknown
            Free space: game folder 1.5 GB, Hideout's data unknown
            """,
        )
        assertSection(
            text,
            """
            ## Library
            Status: ready, 2 mods, 1 on
            Downloads: 0 kept, 0 Clear may delete
            - 1. Lash Gold (mod-101) [lash]: on, pak01
                GameBanana file 501 (version 1 of 2), part pak01_dir.vpk, 1 file, 2.0 KB
            - 2. Haze Hood (mod-102) [haze]: off
                GameBanana file 502 (version 1 of 2), part pak01_dir.vpk, 1 file, 2.0 KB
            """,
        )
        assertSection(
            text,
            """
            ## Profiles
            - Main (active): 1 of 2 on
                order in /games/Deadlock: Lash Gold (on), Haze Hood
            - Ranked: 2 of 2 on
                order in /games/Deadlock: Haze Hood (on), Lash Gold (on)
            """,
        )
        assertSection(
            text,
            """
            ## Settings
            Game folder: none chosen, Steam says where
            Ask which files to install: on
            Keep downloaded files: on
            Download folder: Hideout's own
            Repair skins automatically: on
            Download updates automatically: on
            Load 3D previews by default: on
            Hide mature mods: off
            Custom games: on
            Hideout games inside Deadlock: unanswered
            Host mode folders: off
            Stop empty games: after 15 min
            Stats: on, Steam tracking off, sharing match IDs off
            Unfinished downloads: none
            """,
        )
        assertTrue(text.endsWith("## Log\n2026-11-16T10:00:00Z Hideout 1.2.3 started\n"), text)
    }

    @Test
    fun aModAddedFromTheGamesFoldersSaysWhereItWasFoundAndNamesNoImport() {
        val found = lash.copy(sets = lash.sets.map { it.copy(source = InstalledSource.Local("k5", "pak05_dir.vpk"), originalName = null, version = null, origin = SetOrigin.Found(CitadelPath("addons/pak05_dir.vpk"))) })
        val text = report(state.copy(library = LibraryStatus.Ready(listOf(haze, found))), FolderListing.Listed(listOf(file("pak01_dir.vpk", 2048))))

        assertTrue("    local file pak05_dir.vpk, found in addons, part pak01_dir.vpk, 1 file, 2.0 KB\n" in text, text)
        assertFalse("import" in text, text)
    }

    @Test
    fun theGameSectionListsTheSearchPathsInTheOrderDeadlockReadsThemWithHideoutsMarked() {
        val searchPaths = listOf(
            "Game_LowViolence\tcitadel_lv", "// MODLOCK DEV BEGIN", "Game\t\t\tcitadel/modlock_dev/31bb65da30bd1ed1", "Mod\t\t\t\"citadel\"", "Write\t\t\t\"citadel\"",
            "// MODLOCK DEV END", "// Hideout start", "Game\t\t\t\tcitadel/hideout_games/menus", "Game\t\t\t\tcitadel/hideout_games/mode", "Game\t\t\t\tcitadel/addons",
            "Mod\t\t\t\tcitadel", "Write\t\t\t\tcitadel", "// Hideout end", "Game\t\t\t\tcitadel", "Game\t\t\t\tcore",
        )
        val info = "\"GameInfo\"\r\n{\r\n\tFileSystem\r\n\t{\r\n\t\tSearchPaths\r\n\t\t{\r\n${searchPaths.joinToString("") { "\t\t\t$it\r\n" }}\t\t}\r\n\t}\r\n}\r\n"

        assertSection(
            report(state, FolderListing.Listed(emptyList()), gameInfo = FileRead.Present(info.encodeToByteArray())),
            """
            ## Game
            Folder: /games/Deadlock, found through Steam
            Deadlock: closed
            Mod loading: on, through Hideout's lines in gameinfo.gi
            Search paths: citadel/modlock_dev/31bb65da30bd1ed1, citadel/hideout_games/menus (Hideout's), citadel/hideout_games/mode (Hideout's), citadel/addons (Hideout's), citadel
            Other mod managers open: unknown
            Free space: game folder 1.5 GB, Hideout's data unknown
            """,
        )
        assertTrue("Search paths: gameinfo.gi is missing\n" in report(state, FolderListing.Listed(emptyList()), gameInfo = FileRead.Absent))
        assertTrue("Search paths: gameinfo.gi could not be used: NoSearchPaths\n" in report(state, FolderListing.Listed(emptyList()), gameInfo = FileRead.Present("GameInfo\n{\n}\n".encodeToByteArray())))
    }

    @Test
    fun filesInAddonsHideoutDidNotPutThereAreCalledOutAndAModsMissingFileIsListed() {
        val both = state.copy(library = LibraryStatus.Ready(listOf(lash, haze.copy(placement = Placement.On(Slot(2))))))
        val listing = FolderListing.Listed(
            listOf(file("readme.txt", 10), file("pak05_dir.vpk", 5000), file("pak01_dir.vpk", 4096), file("pak01_dir.vpk.hideout-ab12", 2048)),
        )

        assertSection(
            report(both, listing),
            """
            ## Files in game/citadel/addons
            Summary: 4 entries, 2 Hideout's, 2 not, 1 missing
            - pak01_dir.vpk, 4.0 KB: Hideout's, Lash Gold (mod-101), but Hideout wrote 2.0 KB
            - pak01_dir.vpk.hideout-ab12, 2.0 KB: a temporary of a change Hideout is making
            - pak05_dir.vpk, 4.9 KB: NOT Hideout's, it loads all the same
            - readme.txt, 10 B: not Hideout's
            - pak02_dir.vpk: missing, of Haze Hood (mod-102)
            """,
        )
    }

    @Test
    fun aFolderPastAddonsGetsItsOwnSectionWhileItHoldsAnythingAndAModThereSaysWhichFolder() {
        val past = state.copy(library = LibraryStatus.Ready(listOf(lash, haze.copy(placement = Placement.On(Slot(102))))))
        val listings = mapOf(
            SetFolder.On(2) to FolderListing.Listed(listOf(file("pak03_dir.vpk", 2048), file("pak01_dir.vpk", 300))),
            SetFolder.On(3) to FolderListing.Listed(emptyList()),
        )
        val text = report(past, FolderListing.Listed(listOf(file("pak01_dir.vpk", 2048))), past = listings)

        assertSection(
            text,
            """
            ## Files in game/citadel/hideout_addons2
            Summary: 2 entries, 1 Hideout's, 1 not, 0 missing
            - pak01_dir.vpk, 300 B: NOT Hideout's, it loads all the same
            - pak03_dir.vpk, 2.0 KB: Hideout's, Haze Hood (mod-102)
            """,
        )
        assertTrue("- 2. Haze Hood (mod-102) [haze]: on, hideout_addons2/pak03\n" in text, text)
        assertFalse("hideout_addons3" in text, "an empty folder with nothing of Hideout's in it gets no section")
    }

    @Test
    fun customGamesShowTheSessionTheListAndTheInstalledModesWithoutTheInviteCode() {
        val code = InviteCode.parse("P95-MAN-26D")!!
        val mode = FakeCustomGamesFeed.BebopWars
        val hosting = Session.Hosting(code, "street", mapOf(0 to Player("nori", "7656"), 1 to Player("Ann", "7657")), OwnGame.In, GuestPaths(direct = 1))
        val record = GameRecord(Role.Host(mode, Choices.None), null, startedAt = Instant.parse("2026-11-16T10:01:00Z"))
        val modes = ModeList(
            feed = FakeCustomGamesFeed.Placeholder,
            problem = CustomGamesFetch.Unreachable("timed out"),
            installed = mapOf(mode.id to InstalledMode(mode.copy(version = "0.0.9", origin = FakeCustomGamesFeed.SampleMode.origin), 12_582_912, null)),
        )

        val text = report(state, FolderListing.Listed(emptyList()), CustomGamesFacts(LiveSession(hosting, record), modes))

        val aaaa = "a".repeat(12)
        assertSection(
            text,
            """
            ## Custom games
            Available: yes, turned on
            Session: hosting on street, 2 players, guests 1 direct and 0 through the relay; this computer's game is in the match
            Game: hosting Bebop Wars (bebop-wars 0.1.0, from the list), started 2026-11-16T10:01:00Z
            List: sequence 1, 1 mode, runtime Modlock linux $aaaa, windows $aaaa, host $aaaa, platform $aaaa, renderer $aaaa; the last read failed: unreachable, timed out
            - Installed: Bebop Wars (bebop-wars 0.0.9, from the list), 12.0 MB, last played never, version 0.1.0 available
            """,
        )
        assertTrue(listOf(code.value, code.shown).none { it in text }, text)
    }

    @Test
    fun theGamesCrashDumpsAreListedWithWhatTheNewestSaid() {
        val real = CrashFixtures.gameDump("windows/vpk-directory-corrupt")
        val older = CrashFixtures.gameDump("proton/console-crash").file()
        val newest = Dump.parse(real.file(), real.parts)
        val text = report(state, FolderListing.Listed(emptyList()), crashes = CrashFacts(listOf(newest.file, older), newest))
        assertSection(
            text,
            """
            ## Crashes
            Dumps: 2 in game/bin/win64
            - deadlock_2026_1129_041038_0_error.mdmp, 403.1 KB, 2026-11-29T04:10:38Z
                Deadlock said: VPK directory for 'game\citadel\addons\pak11.vpk' corrupt
                After 1815 s, while starting
                Build 10973 (revision 11282490)
                It marked its files damaged, so Steam checks them before the next start
                Its last console lines:
                [0.020294] Steam AppId(1422450)
                [0.020310] InitSteamLogin: Initializing breakpad.
                [0.079369] SteamAPI_Init succeeded.  SteamID is [U:1:0] ((steam id)), AppID is 1422450
                [0.079388] ResetBreakpadAppId: Universe is 1 (k_EUniversePublic)
                [0.079389] InitSteamLogin: SteamAPI_SetBreakpadAppID: 1422450
                [0.079441] CSteam3Client::Activate succeeded.  SteamID is [U:1:0] ((steam id)), AppID is 1422450
                [0.105505] Visibility enabled.
                [0.129161] WARNING: File might be corrupt or missing - 'game\citadel\addons\pak11.vpk'
                [0.129340] basefilesystem.cpp (6414) : Assertion Failed in function CBaseFileSystem::MarkContentCorrupt(): Content being marked corrupt.  bMissingFilesOnly = false, pFile specified as 'game\citadel...
                [0.131024] Calling Steam to write a minidump for the assert
                [0.498523] Sending Steam API content notification
                [0.498748] FATAL ERROR: VPK directory for 'game\citadel\addons\pak11.vpk' corrupt
            - deadlock_2026_1129_012037_0_accessviolation.mdmp, 388.3 KB, ${Instant.fromEpochMilliseconds(older.stamp.modifiedAt)}
            """,
        )
        assertFalse("Program Files" in text.substringAfter("## Crashes").substringBefore("## Custom games"))
    }

    @Test
    fun theNewestCrashShowsTheGamesLastTwentyConsoleLinesOldestFirst() {
        val real = CrashFixtures.gameDump("proton/panorama-layout-broken")
        val newest = Dump.parse(real.file(), real.parts)
        val crashes = report(state, FolderListing.Listed(emptyList()), crashes = CrashFacts(listOf(newest.file), newest)).substringAfter("## Crashes").substringBefore("## Custom games")
        val lines = crashes.substringAfter("    Its last console lines:\n").lines().filter { it.isNotEmpty() }
        val stamps = lines.map { it.substringAfter('[').substringBefore(']').toDouble() }
        assertTrue(lines.size == 20 && lines.all { it.startsWith("    [") && it.length <= 204 }, crashes)
        assertTrue(stamps == stamps.sorted(), "oldest first\n$crashes")
        assertTrue("[2.778723] Error loading resource \"panorama/layout/hud.vxml\" (Invalid header version: 31333 != 12)" in crashes, crashes)
        assertTrue(lines.last().startsWith("    [2.781733] FATAL ERROR: Unable to load layout file 'file://{resources}/layout/hud.xml'."), crashes)
    }

    @Test
    fun theConsoleLinesNameNoPlayerAccountOrInstallFolder() {
        val real = CrashFixtures.gameDump("windows/vpk-directory-corrupt")
        val history = """
            14(0.611000):  CServerSideClientBase::Connect( name='nori', userid=0, fake=0, connectiontypeflags=3, chan->addr=203.0.113.9:40265 )
            13(0.610000):  SV:  "nori<0><[U:1:648584687]><>" STEAM USERID validated, account id 648584687, steamid:76561198608850415
        """.trimIndent()
        val comment = real.comment.replace("Console History (reversed)\n\n", "Console History (reversed)\n\n$history\n")
        val newest = Dump.parse(real.file(), real.parts.copy(comment = comment))
        val crashes = report(state, FolderListing.Listed(emptyList()), crashes = CrashFacts(listOf(newest.file), newest)).substringAfter("## Crashes").substringBefore("## Custom games")
        assertTrue("[0.079369] SteamAPI_Init succeeded.  SteamID is [U:1:0] ((steam id)), AppID is 1422450" in crashes, crashes)
        assertTrue("[0.498748] FATAL ERROR: VPK directory for 'game\\citadel\\addons\\pak11.vpk' corrupt" in crashes, crashes)
        assertTrue("[0.611000] CServerSideClientBase::Connect( name='(player)', userid=0, fake=0, connectiontypeflags=3, chan->addr=(address):40265 )" in crashes, crashes)
        assertTrue("[0.610000] SV:  \"(player)<0><[U:1:0]><>\" STEAM USERID validated, account id (id), steamid:(id)" in crashes, crashes)
        listOf("Program Files", "C:\\", "S:\\", "nori", "648584687", "7656119", "203.0.113").forEach { assertFalse(it in crashes, "$it in\n$crashes") }
    }

    @Test
    fun aShortPlayerNameAndAnIpv6AddressAreScrubbedToo() {
        val real = CrashFixtures.gameDump("windows/vpk-directory-corrupt")
        val history = """
            16(0.613000):  Added prediction for player slot 0 (Jo)
            15(0.612000):  Client 0 'Jo' signon state SIGNONSTATE_SPAWN -> SIGNONSTATE_FULL, Joined
            14(0.611000):  CServerSideClientBase::Connect( name='Jo', userid=0, fake=0, connectiontypeflags=3, chan->addr=[2001:db8::42]:40265 )
            13(0.610000):  SV:  "Jo<0><[U:1:648584687]><>" STEAM USERID validated from fe80::1c2b:3aff:fe4d:5e6f
        """.trimIndent()
        val comment = real.comment.replace("Console History (reversed)\n\n", "Console History (reversed)\n\n$history\n")
        val newest = Dump.parse(real.file(), real.parts.copy(comment = comment))
        val crashes = report(state, FolderListing.Listed(emptyList()), crashes = CrashFacts(listOf(newest.file), newest)).substringAfter("## Crashes").substringBefore("## Custom games")
        assertTrue("[0.611000] CServerSideClientBase::Connect( name='(player)', userid=0, fake=0, connectiontypeflags=3, chan->addr=[(address)]:40265 )" in crashes, crashes)
        assertTrue("[0.612000] Client 0 '(player)' signon state SIGNONSTATE_SPAWN -> SIGNONSTATE_FULL, Joined" in crashes, crashes)
        assertTrue("[0.613000] Added prediction for player slot 0 ((player))" in crashes, crashes)
        assertTrue("[0.610000] SV:  \"(player)<0><[U:1:0]><>\" STEAM USERID validated from (address)" in crashes, crashes)
        listOf("'Jo'", "(Jo)", "2001:db8", "fe80").forEach { assertFalse(it in crashes, "$it in\n$crashes") }
    }

    @Test
    fun aBuildWithoutCustomGamesSaysSoInOneLine() {
        assertSection(
            report(state, FolderListing.Listed(emptyList())),
            """
            ## Custom games
            Available: no, this build has no custom games helper
            """,
        )
    }

    private fun report(
        state: LibraryState, addons: FolderListing, customGames: CustomGamesFacts? = null, gameInfo: FileRead? = null,
        past: Map<SetFolder.On, FolderListing> = emptyMap(), crashes: CrashFacts? = null,
    ) = bugReport(
        ReportFacts(
            savedAt = Instant.parse("2026-11-16T10:05:00Z"),
            machine = Machine("1.2.3", "appimage package, updates itself", "Linux 6.8 amd64 (Ubuntu 24.04)", "KDE, wayland", "en-GB", "Java 25, Substrate VM"),
            library = state,
            settings = SettingsSnapshot(null, InstallDefaults(), true, true, true, false, true, InGameConsent.Unanswered, false, true, false, false, emptyList()),
            customGames = customGames,
            loading = mapOf(SetFolder.Addons to addons) + past,
            gameInfo = gameInfo,
            gameFreeBytes = 1_610_612_736,
            dataFreeBytes = null,
            log = "2026-11-16T10:00:00Z Hideout 1.2.3 started\n",
            crashes = crashes,
        ),
    )

    private fun assertSection(text: String, expected: String) {
        val section = expected.trimIndent() + "\n"
        assertTrue("\n$section\n" in text, "expected\n$section\nin\n$text")
    }

    private fun file(name: String, size: Long) = FolderEntry(name, EntryKind.File, FileStamp(size, 0))

    private fun record(id: String, title: String, submission: Long, number: Int?) = oneSetRecord(
        id, root, InstalledSource.Remote(SubmissionIdentity(SubmissionKind.Mod, submission, submission + 400, null)), title, null,
        ArchiveIdentity("/downloads/$id.zip", 10, "a".repeat(64)), number, listOf(directory(FileImage(2048, "b".repeat(64)))),
        version = VersionPosition(1, 2), originalName = "$id.zip",
    )
}
