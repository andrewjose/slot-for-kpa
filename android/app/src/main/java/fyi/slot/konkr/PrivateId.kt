package fyi.slot.konkr

/**
 * The id slot.'s own files of a game go by (resume states, guards, Polaroids and their links): one per save name, so
 * every copy of a game has the same (save_names.rs `private_id`; the engine names its files with it).
 */
internal object PrivateId {
    private external fun nativeSavePrivateId(core: String, saveStem: String): String?

    /** (core folder name, save stem) to 64 hex. The JVM tests put their own in its place. */
    @Volatile var of: (String, String) -> String = { core, saveStem ->
        checkNotNull(nativeSavePrivateId(core, saveStem)) { "No id for this game" }
    }
}
