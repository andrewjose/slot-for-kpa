package fyi.slot.konkr.setup

import fyi.slot.konkr.Systems
import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomNames
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomSystems
import fyi.slot.konkr.roms.RomUnit
import fyi.slot.konkr.roms.romKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.cloud.CloudLayout
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.saves.cloud.ReachCause
import fyi.slot.konkr.saves.cloud.ReachNetwork
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import java.util.Locale

/*
 * Guided setup from the server (docs/round-b-spec/SPEC.md G). Pure: the glue gathers [SetupFacts] from the real state,
 * [SetupFlow] says which step that is and what work it needs, SetupPages.kt draws it. Nothing is counted or stored
 * here, so a closed app or a second run carries on where things stand. No fact holds the password.
 */

internal enum class SetupStep { SERVER, CHECK, DEVICE_NAME, ROM_FOLDER, WHAT_TO_GET, GO, DONE }

internal enum class SetupCheckFail { NO_NETWORK, TAILSCALE, SERVER_SILENT, WRONG_LOGIN, CERTIFICATE, PLAIN_HTTP, OTHER }

/** The connection check of this run of the pages. */
internal sealed class SetupProbe {
    object NotRun : SetupProbe()
    object Running : SetupProbe()
    object Passed : SetupProbe()
    /** [sentence] never holds credentials: it is made by [SetupFlow.probeFailed]. */
    data class Failed(val cause: SetupCheckFail, val sentence: String) : SetupProbe()
}

/** The answer of step 4; [name] is what the app's preferences keep. */
internal enum class SetupChoice {
    WITH_SAVES, EVERYTHING, CHOOSE, NOTHING;

    companion object {
        fun parse(text: String?): SetupChoice? = values().firstOrNull { it.name == text }
    }
}

internal sealed class SetupListing {
    object NotAsked : SetupListing()
    object Loading : SetupListing()
    data class Failed(val sentence: String, val tailscale: Boolean = false) : SetupListing()
    data class Ready(val offer: SetupOffer) : SetupListing()
}

internal data class SetupFacts(
    val url: String = "",
    val user: String = "",
    val hasPassword: Boolean = false,
    val deviceName: String = "",
    val probe: SetupProbe = SetupProbe.NotRun,
    /** This install has never synced. */
    val neverSynced: Boolean = true,
    /** Whether `_devices/<name>.json` exists; null while not looked at. */
    val nameTaken: Boolean? = null,
    /** The free name to offer ([SetupFlow.nextName]). */
    val suggestedName: String = "",
    val nameAnswered: Boolean = false,
    /** An All Systems folder was chosen; [folderReadable] says it can still be read. */
    val folderChosen: Boolean = false,
    val folderReadable: Boolean = false,
    val listing: SetupListing = SetupListing.NotAsked,
    /** Free bytes on the device; negative when unknown. */
    val freeBytes: Long = -1L,
    val metered: Boolean = false,
    val choice: SetupChoice? = null,
    /** The stored choice was handed to the queue and a sync asked for, in this run. */
    val queued: Boolean = false,
    /** Downloads not ended yet (queued, running, paused). */
    val romOpen: Int = 0,
    val romDone: Int = 0,
    val romTotal: Int = 0,
    val romFailed: Int = 0,
    /** The ROM line of NOW ([fyi.slot.konkr.roms.RomNow]); "" for none. */
    val romNow: String = "",
    val savesRestored: Int = 0,
    val waiting: Int = 0,
    val syncEnded: Boolean = false,
)

/** What the glue has to start for the step to move on. */
internal enum class SetupWork { PROBE, LOOK_UP_NAME, FETCH_LISTING, QUEUE }

internal object SetupFlow {
    /**
     * Whether the welcome page comes up by itself on the idle shelf: only in a build with a server preset (Q3), with no
     * ROM folder and no earlier answer. Library > the setup row is there for everyone and needs none of this.
     */
    fun shouldOffer(hasPreset: Boolean, folderChosen: Boolean, done: Boolean, declined: Boolean): Boolean =
        hasPreset && !folderChosen && !done && !declined

    fun serverStored(f: SetupFacts): Boolean = f.user.isNotBlank() && CloudUiText.urlProblem(f.url) == null

    private fun nameOpen(f: SetupFacts): Boolean = f.neverSynced && !f.nameAnswered && f.nameTaken != false

    /** The first step that is not done. */
    fun step(f: SetupFacts): SetupStep = when {
        !serverStored(f) -> SetupStep.SERVER
        f.probe != SetupProbe.Passed -> SetupStep.CHECK
        nameOpen(f) -> if (f.nameTaken == null) SetupStep.CHECK else SetupStep.DEVICE_NAME
        !f.folderReadable -> SetupStep.ROM_FOLDER
        // A stored choice whose list cannot be read has nothing to queue: that page says so and has the ways on.
        f.choice == null || (needsListing(f) && f.listing is SetupListing.Failed) -> SetupStep.WHAT_TO_GET
        f.queued && f.romOpen == 0 && f.syncEnded -> SetupStep.DONE
        else -> SetupStep.GO
    }

    /** The stored choice still has to be turned into games, which takes the server's list (a second run has none yet). */
    private fun needsListing(f: SetupFacts): Boolean =
        !f.queued && (f.choice == SetupChoice.WITH_SAVES || f.choice == SetupChoice.EVERYTHING)

    fun work(f: SetupFacts): SetupWork? = when (step(f)) {
        SetupStep.CHECK -> when (f.probe) {
            SetupProbe.NotRun -> SetupWork.PROBE
            SetupProbe.Passed -> SetupWork.LOOK_UP_NAME
            else -> null
        }
        SetupStep.WHAT_TO_GET -> if (f.listing == SetupListing.NotAsked) SetupWork.FETCH_LISTING else null
        SetupStep.GO -> when {
            f.queued -> null
            !needsListing(f) || f.listing is SetupListing.Ready -> SetupWork.QUEUE
            f.listing == SetupListing.NotAsked -> SetupWork.FETCH_LISTING
            else -> null
        }
        else -> null
    }

    /** Where B goes from [step]: the step before it that has a page to come back to; null leaves the setup. */
    fun back(step: SetupStep): SetupStep? = when (step) {
        SetupStep.CHECK, SetupStep.DEVICE_NAME, SetupStep.ROM_FOLDER -> SetupStep.SERVER
        SetupStep.WHAT_TO_GET -> SetupStep.ROM_FOLDER
        SetupStep.SERVER, SetupStep.GO, SetupStep.DONE -> null
    }

    /** A failed check, sorted into the causes that have their own rows. */
    fun probeFailed(failure: DavFailure, host: String, networks: List<ReachNetwork>): SetupProbe.Failed {
        Reach.cause(failure, host, networks)?.let {
            val cause = when (it) {
                ReachCause.NO_NETWORK -> SetupCheckFail.NO_NETWORK
                ReachCause.TAILSCALE_DOWN -> SetupCheckFail.TAILSCALE
                ReachCause.SERVER_SILENT -> SetupCheckFail.SERVER_SILENT
            }
            return SetupProbe.Failed(cause, Reach.sentence(it))
        }
        val cause = when {
            failure is DavFailure.Unauthorized || failure is DavFailure.Forbidden -> SetupCheckFail.WRONG_LOGIN
            failure is DavFailure.Tls -> SetupCheckFail.CERTIFICATE
            failure is DavFailure.Refused && failure.detail.contains("http", ignoreCase = true) -> SetupCheckFail.PLAIN_HTTP
            else -> SetupCheckFail.OTHER
        }
        val said = CloudUiText.describe(failure)
        val sentence = said.replaceFirstChar { it.uppercaseChar() }.let { if (it.endsWith(".")) it else "$it." }
        return SetupProbe.Failed(cause, sentence)
    }

    /** [base]-2, -3, ...: the first that no file in `_devices/` has ([taken]: device names, any case). */
    fun nextName(base: String, taken: Collection<String>): String {
        val used = taken.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        val root = CloudLayout.safeDevice(base)
        var n = 2
        while (true) {
            val tail = "-$n"
            val name = root.take(40 - tail.length) + tail
            if (name.lowercase(Locale.ROOT) !in used) return name
            n++
        }
    }

    /** The system modes [choice] sets; CHOOSE stored its own as they were picked, the others leave systems as they are. */
    fun modes(choice: SetupChoice, offer: SetupOffer): Map<String, RomMode> =
        if (choice == SetupChoice.EVERYTHING) offer.systems.associate { it.dir to RomMode.AUTO } else emptyMap()

    /** Whether [bytes] more fit, with ROM Sync's own margin. Unknown free space refuses nothing. */
    fun fits(bytes: Long, freeBytes: Long): Boolean =
        freeBytes < 0L || bytes <= 0L || bytes + RomSyncPlan.SPACE_MARGIN <= freeBytes
}

/** Games still to fetch: their unit ids, how many, and their size. */
internal data class SetupSet(val unitIds: Set<String>, val bytes: Long) {
    val games: Int get() = unitIds.size
}

/** One server system folder for LET ME CHOOSE: what Auto-sync would still fetch. */
internal data class SetupSystem(val dir: String, val games: Int, val bytes: Long)

internal data class SetupOffer(
    val withSaves: SetupSet,
    val everything: SetupSet,
    val systems: List<SetupSystem>,
    /** Saves that no game on the server matches. */
    val savesWithoutGame: Int,
)

/** "Games I have saves for" and the sizes of step 4. Not for the UI thread: it walks the whole listing. */
internal object SetupPick {
    private val HASH_SUFFIX = Regex(" \\[(?:[0-9a-fA-F]{8}|[0-9a-fA-F]{12})]$")

    private class Game(val unit: RomUnit, val cores: Set<String>, val missingBytes: Long, val here: Boolean)

    /**
     * [saves]: core folder name to the file names in `slot-saves/<Core>/`. [present]: [romKey]s of the ROM files
     * already on this device; they are neither counted nor sized. Games the server ignores and folders slot has no
     * shelf for are left out.
     */
    fun offer(index: RomIndexData, saves: Map<String, Collection<String>>, present: Set<String> = emptySet()): SetupOffer {
        val files = index.files.associateBy { romKey(it.path) }
        val games = ArrayList<Game>()
        for (unit in index.units) {
            val shelf = RomSystems.platformOf(unit.system) ?: continue
            if (files[romKey(unit.primary)]?.ignored != null) continue
            val wanted = unit.files.mapNotNull { files[romKey(it)] }.filter { it.ignored == null }
            val missing = wanted.filter { romKey(it.path) !in present }
            games.add(Game(unit, Systems.coreFoldersFor(shelf.uppercase(Locale.ROOT)), missing.sumOf { it.size },
                wanted.isNotEmpty() && missing.isEmpty()))
        }

        val byStem = HashMap<String, ArrayList<Game>>()
        for (game in games) {
            val names = LinkedHashSet<String>()
            names.add(lower(RomNames.stemOf(game.unit.primary)))
            // A disc set's save is named after the set.
            if (game.unit.files.size > 1) names.add(lower(game.unit.title))
            for (name in names) byStem.getOrPut(name) { ArrayList() }.add(game)
        }

        val picked = LinkedHashMap<String, Game>()
        val matched = HashSet<String>()
        val unmatched = HashSet<String>()
        for ((core, names) in saves) {
            val exts = SaveKinds.extsFor(core)
            for (fileName in names) {
                val save = SaveKinds.parseName(fileName) ?: continue
                if (core.startsWith("_") || save.ext !in exts) continue
                val stem = lower(HASH_SUFFIX.replace(save.stem, ""))
                // The whole stem first: a ROM's own name may end in 8 hex characters.
                val found = byStem[lower(save.stem)].orEmpty().filter { core in it.cores }
                    .ifEmpty { byStem[stem].orEmpty().filter { core in it.cores } }
                if (found.isEmpty()) unmatched.add(stem) else matched.add(stem)
                for (game in found) picked[game.unit.id] = game
            }
        }

        fun set(of: Collection<Game>): SetupSet {
            val toGet = of.filter { !it.here }
            return SetupSet(toGet.mapTo(LinkedHashSet()) { it.unit.id }, toGet.sumOf { it.missingBytes })
        }
        val systems = games.groupBy { lower(it.unit.system) }.values.map { list ->
            val s = set(list)
            SetupSystem(list.first().unit.system, s.games, s.bytes)
        }.sortedBy { lower(it.dir) }
        return SetupOffer(set(picked.values), set(games), systems, (unmatched - matched).size)
    }

    private fun lower(s: String) = s.lowercase(Locale.ROOT)
}
