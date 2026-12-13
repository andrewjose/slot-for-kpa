package fyi.slot.konkr.saves.cloud

/*
 * Does the server honour conditional PUTs? (review finding M1)
 *
 * Cloud sync leans on `If-None-Match: *` (create only) and `If-Match: <etag>` (replace only what
 * was seen) to never overwrite a copy it has not looked at. Some WebDAV servers (and proxies in
 * front of them) accept those headers and ignore them. The probe PUTs `slot-saves/_devices/.probe`
 * with If-None-Match: * twice: the second must be refused with 412. If it is not, the server
 * ignores preconditions and the engine only ever ADDS new files (see [CloudSync]); the player is
 * told to use tools/save-server/save_server.py, which does honour them.
 */

internal enum class PreconditionProbe {
    /** The second create-only PUT was refused (412): preconditions work. */
    HONOURED,

    /** The second create-only PUT succeeded: the server ignores If-None-Match (and likely If-Match). */
    IGNORED,

    /** The probe could not run (login, permissions, network): nothing is known. */
    UNKNOWN;

    companion object {
        /** The value stored by name in the preferences; null for anything unknown. */
        fun parse(text: String?): PreconditionProbe? = values().firstOrNull { it.name == text }
    }
}

internal object CloudProbe {
    /** The file the probe writes (a few bytes, informational like the rest of `_devices/`). */
    const val PATH = "${CloudLayout.ROOT}/${CloudLayout.DEVICES}/.probe"

    private val BODY = "slot. precondition probe".toByteArray(Charsets.UTF_8)

    /** Runs the probe (at most two PUTs, plus the folder when it is missing). Never throws. */
    fun run(client: WebDavApi): PreconditionProbe = try {
        fun attempt(): DavResult<DavPutResult> {
            var r = client.put(PATH, BODY, PutCondition.CreateOnly)
            if (r is DavFailure.Conflict) {
                client.mkdirs(CloudLayout.devicesDir())
                r = client.put(PATH, BODY, PutCondition.CreateOnly)
            }
            return r
        }
        val first = attempt()
        if (first is DavFailure && first !is DavFailure.PreconditionFailed) {
            PreconditionProbe.UNKNOWN
        } else {
            // Either created (first PUT ok) or already there (412): the second must be a 412.
            when (attempt()) {
                is DavFailure.PreconditionFailed -> PreconditionProbe.HONOURED
                is DavOk -> PreconditionProbe.IGNORED
                else -> PreconditionProbe.UNKNOWN
            }
        }
    } catch (e: Exception) {
        PreconditionProbe.UNKNOWN
    }
}
