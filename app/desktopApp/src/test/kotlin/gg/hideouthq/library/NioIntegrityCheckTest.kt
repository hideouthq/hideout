package gg.hideouthq.library

import gg.hideouthq.core.crash.Budget
import gg.hideouthq.core.crash.CheckedSet
import gg.hideouthq.core.crash.Damage
import gg.hideouthq.core.crash.Depth
import gg.hideouthq.core.crash.IntegrityReport
import gg.hideouthq.core.crash.ResourcePath
import gg.hideouthq.core.data.fake.FakeVpk
import gg.hideouthq.core.library.GameRoot
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals

class NioIntegrityCheckTest {
    private val heroes = "scripts/heroes.vdata_c"
    private val files = mapOf(heroes to ByteArray(3000) { (it * 7).toByte() }, "materials/a.vtex_c" to ByteArray(100) { 1 })

    private fun game(sets: Map<String, ByteArray>): Pair<GameRoot, List<CheckedSet>> {
        val root = Files.createTempDirectory("integrity").toRealPath()
        val addons = root.resolve("game/citadel/addons").createDirectories()
        val checked = sets.entries.mapIndexed { index, (id, bytes) ->
            val name = "pak${(index + 11).toString().padStart(2, '0')}_dir.vpk"
            addons.resolve(name).writeBytes(bytes)
            CheckedSet(id, "game/citadel/addons/$name", emptyMap())
        }
        return GameRoot(root.toString()) to checked
    }

    private fun check(sets: Map<String, ByteArray>, depth: Depth, budget: Budget = Budget()) = runBlocking {
        val (root, checked) = game(sets)
        NioIntegrityCheck().verify(root, checked, depth, budget)
    }

    @Test
    fun anIntactSetPassesBothDepths() {
        assertEquals(IntegrityReport.Done(emptyMap()), check(mapOf("a" to FakeVpk.of(files)), Depth.Tree))
        assertEquals(IntegrityReport.Done(emptyMap()), check(mapOf("a" to FakeVpk.of(files)), Depth.Payload))
    }

    @Test
    fun aFlippedPayloadByteIsFoundOnlyByThePayloadCheck() {
        val vpk = FakeVpk.of(files).also { it[it.size - 200] = (it[it.size - 200].toInt() xor 1).toByte() }
        val sets = mapOf("fine" to FakeVpk.of(mapOf("x.txt" to byteArrayOf(1))), "flipped" to vpk)
        assertEquals(IntegrityReport.Done(emptyMap()), check(sets, Depth.Tree), "the install check would pass it too")
        assertEquals(IntegrityReport.Done(mapOf("flipped" to Damage.PayloadMismatch(ResourcePath(heroes)))), check(sets, Depth.Payload))
    }

    @Test
    fun aTreeOrPayloadCutShortIsUnreadable() {
        val vpk = FakeVpk.of(files)
        assertEquals(IntegrityReport.Done(mapOf("cut" to Damage.TreeUnreadable)), check(mapOf("cut" to vpk.copyOf(40)), Depth.Tree))
        assertEquals(IntegrityReport.Done(mapOf("cut" to Damage.TreeUnreadable)), check(mapOf("cut" to vpk.copyOf(vpk.size - 10)), Depth.Tree))
    }

    @Test
    fun aMissingFileIsUnreadable() = runBlocking {
        val root = GameRoot(Files.createTempDirectory("integrity").toRealPath().toString())
        assertEquals(IntegrityReport.Done(mapOf("gone" to Damage.TreeUnreadable)), NioIntegrityCheck().verify(root, listOf(CheckedSet("gone", "game/citadel/addons/pak11_dir.vpk", emptyMap())), Depth.Tree))
    }

    @Test
    fun theBudgetStopsTheCheckAndSaysHowFarItGot() {
        val sets = mapOf("a" to FakeVpk.of(files), "b" to FakeVpk.of(files))
        assertEquals(IntegrityReport.Partial(emptyMap(), 0, 2), check(sets, Depth.Payload, Budget(bytes = 1)))
    }

    @Test
    fun aLinkInPlaceOfASetIsNotFollowed() = runBlocking {
        val (root, checked) = game(mapOf("a" to FakeVpk.of(files)))
        val target = Path.of(root.path).resolve(checked.single().directory)
        val real = Files.move(target, target.resolveSibling("real.vpk"))
        Files.createSymbolicLink(target, real)
        assertEquals(IntegrityReport.Done(mapOf("a" to Damage.TreeUnreadable)), NioIntegrityCheck().verify(root, checked, Depth.Tree))
    }
}
