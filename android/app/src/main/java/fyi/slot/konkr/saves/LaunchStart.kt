package fyi.slot.konkr.saves

/**
 * What a launch found and what it then used of one save file ([SaveKinds.mainExts]), when the save folder and slot.'s own
 * copy were put together (`RetroArchStorage.importBeforeLaunch`). The cloud sync hears of it (`CloudSync.noteStartedFrom`):
 * the folder can have the save that was last synced while the game goes on from another one of slot.'s.
 *
 * @property seen the hash of what slot. had last seen in the save folder before this launch, null when it never saw it.
 * @property folder what the folder had, null: nothing.
 * @property started what the game starts from, null: nothing.
 */
internal class StartedFile(val ext: String, val seen: String?, val folder: ByteArray?, val started: ByteArray?)
