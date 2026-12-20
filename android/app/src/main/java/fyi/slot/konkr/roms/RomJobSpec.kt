package fyi.slot.konkr.roms

/**
 * What the periodic ROM Sync job is scheduled with (test4, review 7c). `RomSyncJobs.schedule` runs at every app start
 * and every switch change; it schedules again only when no job is pending or the pending one differs, because
 * `JobScheduler.schedule` of an existing periodic job restarts its 6-hour period (an app opened every few hours would
 * otherwise never reach a pass).
 */
internal data class RomJobSpec(val periodMs: Long, val flexMs: Long, val unmetered: Boolean, val charging: Boolean) {
    companion object {
        /** True when [pending] (null: no job of ours is pending) must be replaced by [wanted]. */
        fun needsSchedule(pending: RomJobSpec?, wanted: RomJobSpec): Boolean = pending != wanted
    }
}
