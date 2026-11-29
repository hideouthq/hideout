package gg.hideouthq.core.crash

import gg.hideouthq.core.library.GameRoot

/** The game's crash dumps in `game/bin/win64`, which sits outside `game/citadel` and so outside [gg.hideouthq.core.data.GameInventory]. */
interface CrashDumps {
    /** The plain files directly in the folder whose names parse as [DumpName], with their stamps. One listing; no file is read. */
    suspend fun list(root: GameRoot): DumpListing

    /** One dump's comment and fault, read by ranges through [Minidump]. */
    suspend fun read(root: GameRoot, name: DumpName): DumpRead

    object None : CrashDumps {
        override suspend fun list(root: GameRoot): DumpListing = DumpListing.Listed(emptyList())

        override suspend fun read(root: GameRoot, name: DumpName): DumpRead = DumpRead.Unreadable("no dumps here")
    }
}

sealed interface DumpListing {
    data class Listed(val files: List<DumpFile>) : DumpListing

    data class Unreadable(val reason: String) : DumpListing
}
