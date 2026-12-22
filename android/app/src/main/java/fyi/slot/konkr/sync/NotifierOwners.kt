package fyi.slot.konkr.sync

/**
 * Which foreground services show the one sync notification (spec T8). The one that ends last removes it; an earlier
 * one only detaches. Pure and thread-safe.
 */
internal class NotifierOwners {
    enum class Owner { KEEP_ALIVE, ROM }

    /** What the ending service does with the notification; [NONE]: it was not showing it. */
    enum class End { REMOVE, DETACH, NONE }

    private val owners = HashSet<Owner>()

    @Synchronized fun add(owner: Owner) {
        owners.add(owner)
    }

    @Synchronized fun remove(owner: Owner): End = when {
        !owners.remove(owner) -> End.NONE
        owners.isEmpty() -> End.REMOVE
        else -> End.DETACH
    }

    @Synchronized fun has(owner: Owner): Boolean = owner in owners

    @Synchronized fun isEmpty(): Boolean = owners.isEmpty()
}
