package gg.hideouthq.library

import gg.hideouthq.core.crash.CrashDumps
import gg.hideouthq.core.crash.DumpFile
import gg.hideouthq.core.crash.DumpListing
import gg.hideouthq.core.crash.DumpName
import gg.hideouthq.core.crash.DumpRead
import gg.hideouthq.core.crash.Minidump
import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.library.GameRoot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/** The game's own dumps in `game/bin/win64`. Links are never followed, and a dump is only ever read by ranges. */
object NioCrashDumps : CrashDumps {
    private val Segments = listOf("game", "bin", "win64")

    override suspend fun list(root: GameRoot): DumpListing = withContext(Dispatchers.IO) {
        try {
            val folder = gameFolder(root, Segments)
            val files = Files.newDirectoryStream(folder).use { entries ->
                entries.mapNotNull { path ->
                    val name = DumpName.parse(path.fileName.toString()) ?: return@mapNotNull null
                    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (!attributes.isRegularFile) return@mapNotNull null
                    DumpFile(name, FileStamp(attributes.size(), attributes.lastModifiedTime().toMillis()))
                }
            }
            DumpListing.Listed(files)
        } catch (_: NoSuchFileException) {
            DumpListing.Listed(emptyList())
        } catch (e: IOException) {
            DumpListing.Unreadable(e.message ?: e::class.simpleName.orEmpty())
        }
    }

    override suspend fun read(root: GameRoot, name: DumpName): DumpRead = withContext(Dispatchers.IO) {
        try {
            read(gameFolder(root, Segments).resolve(name.value))
        } catch (e: IOException) {
            DumpRead.Unreadable(e.message ?: e::class.simpleName.orEmpty())
        }
    }

    internal fun read(file: Path): DumpRead = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
        Minidump.read(channel.ranges(), channel.size())
    }
}
