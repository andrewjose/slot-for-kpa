package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.saves.FolderSurvey
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.android.SafSaveStore
import fyi.slot.konkr.saves.cloud.ListedStates
import fyi.slot.konkr.saves.cloud.StatesSurvey

/**
 * One listing per states folder and core, instead of a lookup per file ([ListedStates] has the rules). Only for folders
 * whose listing is known to be complete ([SafSaveStore.listsWhole]); every other game is looked at file by file.
 */
internal class AndroidStatesSurvey(private val states: AndroidLocalStates, private val manual: AndroidLocalManualStates) {
    private class Known(val folder: FolderSurvey, val place: String, val replaceOpen: Boolean, val changeOpen: Boolean)

    /**
     * On the game loader. Null: nothing could be listed. Everything local is read here, so that the answers can be used on
     * the network thread without touching the device.
     */
    fun take(games: List<LibraryGame>): StatesSurvey? {
        val stores = LinkedHashMap<String, SafSaveStore>()
        val inStore = LinkedHashMap<String, MutableList<LibraryGame>>()
        for (game in games) {
            val store = manual.surveyStore(game)?.takeIf { it.listsWhole } ?: continue
            stores.getOrPut(store.identity) { store }
            inStore.getOrPut(store.identity) { ArrayList() }.add(game)
        }
        val known = HashMap<LibraryGame, Known>()
        for ((identity, mine) in inStore) {
            val store = stores.getValue(identity)
            val folder = FolderSurvey.take(store, mine.mapTo(LinkedHashSet()) { it.core }) { manual.rootThere(store) } ?: continue
            for (game in mine) {
                try {
                    known[game] = Known(folder, manual.place(game), states.replaceOpen(game), manual.changeOpen(game))
                } catch (e: Exception) {
                    // this game is looked at file by file
                }
            }
        }
        if (known.isEmpty()) return null
        return ListedStates(
            folder = { known[it]?.folder },
            place = { known.getValue(it).place },
            replaceOpen = { known[it]?.replaceOpen ?: true },
            changeOpen = { known[it]?.changeOpen ?: true },
        )
    }
}
