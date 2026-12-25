# test23 sync fixes: spec (Opus, from de3fe6e0), condensed

1. announce() 428: stat then CreateOnly (404) or If-Match(etag); Conflict -> mkdirs + CreateOnly; retry once on
   PreconditionFailed; no etag -> not announced; never Unconditional. Fake server answers 428 to an unconditional PUT
   under slot-saves/ outside _devices/.
2. Stuck PullWanted entry: every early exit of pullMissing / pullFor either settles or records WantedOpen(title, why,
   soon). Only soon=true counts for the cloud icon. Unsyncable games and a folder named like a save settle. PULL_FOR
   with no cloud state is done even if the save can't be read. An entry older than 7 days whose open games are all
   soon=false is dropped. Log title and reason; add `wanted` to the debug report.
3. Skipped states: StateLeft (OTHER_SAVE, NOT_KNOWN) kept per game, said once per state content at launch (news
   notice), STATES LEFT ALONE on the Cloud Saves page, LEFT_ALONE_WHY rows. UpToDate keeps its shape.
4. Uploading a state with no pair record without opening the game: NOT done. File times cannot prove which save a
   state belongs to; a wrong pair could silently roll back a save on other devices. See M11 in turnkey-sync.md.
