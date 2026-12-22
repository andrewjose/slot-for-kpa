package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.SlotPage

/**
 * ROM Sync's three questions as slot pages (SPEC package K2, the pilot): the rows, their order and their words are
 * those of the dialogs they replace. Pure, so RomUiPagesTest reads them; RomUi supplies what each row does.
 * All three are questions: no answer preselects the next.
 */
internal object RomPages {
    fun notConfigured(openCloudSaves: () -> Unit) = SlotPage.question("rom-not-configured", RomUiText.TITLE) {
        note(RomUiText.NOT_CONFIGURED)
        action("OPEN CLOUD SAVES") { close(); openCloudSaves() }
        action("CLOSE") { close() }
    }

    fun firstPush(system: String, files: Int, size: String, answer: (RomSyncPlan.FirstPushAnswer) -> Unit) =
        SlotPage.question("rom-first-push", "UPLOAD NEW ROMS?") {
            body(system.uppercase(java.util.Locale.ROOT) + ": " + files + " file(s) on this device are not on the server (" +
                size + "). Upload them so your other devices can get them?")
            action("NOT NOW") { close(); answer(RomSyncPlan.FirstPushAnswer.NOT_NOW) }
            action("UPLOAD THEM") { close(); answer(RomSyncPlan.FirstPushAnswer.UPLOAD) }
            action("KEEP THEM ON THIS DEVICE ONLY") { close(); answer(RomSyncPlan.FirstPushAnswer.KEEP_LOCAL) }
        }

    fun request(summary: String, doIt: () -> Unit, dismiss: () -> Unit) =
        SlotPage.question("rom-request", "REQUEST FROM ANOTHER MACHINE") {
            body(summary)
            action("DO IT") { close(); doIt() }
            action("DISMISS") { close(); dismiss() }
        }
}
