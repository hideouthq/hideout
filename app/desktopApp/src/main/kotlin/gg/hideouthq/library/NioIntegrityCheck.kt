package gg.hideouthq.library

import gg.hideouthq.core.crash.Budget
import gg.hideouthq.core.crash.CheckedSet
import gg.hideouthq.core.crash.Damage
import gg.hideouthq.core.crash.Depth
import gg.hideouthq.core.crash.IntegrityCheck
import gg.hideouthq.core.crash.IntegrityReport
import gg.hideouthq.core.crash.Ranges
import gg.hideouthq.core.crash.SetCheck
import gg.hideouthq.core.crash.Sized
import gg.hideouthq.core.crash.checkSet
import gg.hideouthq.core.crash.verifySets
import gg.hideouthq.core.library.GameRoot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Checks the sets the game mounted straight from their files, by ranges, following no link. */
class NioIntegrityCheck : IntegrityCheck {
    override suspend fun verify(root: GameRoot, sets: List<CheckedSet>, depth: Depth, budget: Budget): IntegrityReport = withContext(Dispatchers.IO) {
        verifySets(sets, budget) { set, meter ->
            val opened = (mapOf(-1 to set.directory) + set.chunks).mapValues { (_, path) -> open(Path.of(root.path).resolve(path)) }
            try {
                val directory = opened[-1] ?: return@verifySets SetCheck.Damaged(Damage.TreeUnreadable)
                checkSet(sized(directory), { index -> opened[index]?.let(::sized) }, depth, meter)
            } finally {
                opened.values.forEach { it?.close() }
            }
        }
    }

    private fun open(path: Path): FileChannel? = try {
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        null
    }

    private fun sized(channel: FileChannel) = Sized(channel.ranges(), channel.size())
}

internal fun FileChannel.ranges() = Ranges { offset, length ->
    val buffer = ByteBuffer.allocate(length)
    var at = offset
    while (buffer.hasRemaining()) {
        val read = read(buffer, at)
        if (read < 0) break
        at += read
    }
    buffer.array().takeIf { !buffer.hasRemaining() }
}
