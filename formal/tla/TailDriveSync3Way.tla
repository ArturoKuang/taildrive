--------------------------- MODULE TailDriveSync3Way ---------------------------
(*
 * Formal TLA+ specification of TailDrive's 3-way folder sync planner and
 * reconciliation worker.
 *
 * Implementation mapping (see formal/manifest.json for the reviewed revision):
 *   - crates/taildrive-ffi/src/sync.rs:
 *       plan_folder_sync (Pass 1 top-down kind-conflict isolation,
 *                         Pass 2 bottom-up action & keep_*_folders planning,
 *                         Pass 3 forward top-down / delete bottom-up emission)
 *   - clients/macos/Sources/TailDriveSyncKit/SyncWorker.swift:
 *       SyncWorker.sync, runFullDuplexTransferWave, runDeleteWave, saveConflictLocked, Checkpoint
 *   - clients/macos/Sources/TailDriveSyncKit/LocalMirror.swift:
 *       LocalMirror.preserveConflict, LocalMirror.delete, LocalMirror.validate
 *
 * Content values represent digest bytes, independent of hexadecimal case.
 * fixtures/folder-sync.json exercises this abstraction through the Rust,
 * Kotlin and Swift APIs. Independent transfers may run concurrently in the
 * clients. This model checks the serial plan, not all worker interleavings.
 *
 * A placeholder counts as a file with the content hash it stands for. One the user moved is
 * planned as a local file at its new path. The worker copies the cloud content there before
 * bottom-up deletes, and holds back the delete of the old path if the copy fails. Items the
 * scan cannot identify, and everything below them, get no actions. While such an item may be a
 * missing one under a new name, the macOS worker also holds back the DeleteRemote of that one,
 * and the upload over an online-only file that such an item may have left. Those steps
 * only remove actions from the plan modeled here. PlaceholderSafetyTests.swift,
 * UnexplainedLossTests.swift and HeldDeletionTests.swift cover them.
 *
 * A moved placeholder whose new path holds other content is set aside like any conflict copy,
 * with the baseline dropped first (relocate). RefusedWriteTests.swift covers this.
 *
 * Both clients drop their baseline when the sync folder is empty or was replaced, so they restore
 * the content instead of deleting the remote copies (macOS restoreFromCloudIfFolderChanged).
 * StartSync models this as an optional step, so both outcomes are checked.
 *
 * Atomic boundaries modeled:
 *   - StartSync: remoteSnapshot + mirror.scan + plan_folder_sync + checkpoint
 *     equal/deleted pruning (SyncWorker.swift:162-193).
 *     OfflineSyncEngine.runFolderSyncPass may first forget baseline entries that do not prove a
 *     delete by the user. This stands for lost or replaced storage and uses one of the MaxEdits,
 *     except for an emptied folder. It also leaves every DeleteRemote to the next pass, which has
 *     to find the item missing too. Both are optional steps, because macOS does not wait.
 *   - ApplyNextAction: executes the next planned SyncAction in exact Pass 3
 *     order. The server evaluates every precondition in the transaction that
 *     commits the write (precondition.rs), so the check and the write are one
 *     step here: If-Match on uploads that replace a file, If-None-Match: * on
 *     uploads that create one, If-Match on deletes (a folder's tag is its id),
 *     and non-empty folder protection.
 *   - MidSyncRemoteEdit, MidSyncRemoteCreate, MidSyncRemoteDelete,
 *     MidSyncRemoteReplaceFolder: another TailDrive client changes the server
 *     between the snapshot and the upload or delete that was planned from it.
 *     MidSyncUploadBusy: another client's unfinished upload holds the path.
 *   - Crash: the client stops between two actions, or inside a conflict move,
 *     which first drops the path from the saved baseline and then renames.
 *   - UploadAnswerLost: the sync ends during an upload, by a cancel or a crash, without learning
 *     whether the server saved the file. Both clients remember what they sent (Android
 *     UnconfirmedUploads.kt, macOS Checkpoint.sentUploads), and StartSync takes exactly that content
 *     on the server for its own upload. After 15 minutes they are like a client that never remembered.
 *
 * A lost race is 409 ERR_CONFLICT, and the client then looks up the winner. An
 * upload keeps the local file as a conflict copy only if the server has another
 * version with other content. It leaves the file for the next cycle when the
 * server still has the snapshot version, has nothing, or has the same content.
 * With the same content the upload may also count as done at once.
 * A delete keeps the server's version and its baseline for the next cycle. The
 * macOS and Android workers (executeUploadAction/runDeleteWave and
 * OfflineSyncEngine) follow the same rules.
 *)

EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    BasePaths,      \* Subset of {"a", "a/f", "a/g", "b"}; always contains "a", "a/f", "b"
    ContentVals,    \* Set of file content hashes, e.g. {"v1", "v2"}
    MaxEdits,       \* Maximum number of user mutations before quiescence
    BUG_MODE        \* "none" or one injected bug from the list below

ASSUME BUG_MODE \in {"none", "drop_keep_folder_guard", "delete_overwrites_edit",
                     "unconditional_delete_race",   \* deletes without If-Match
                     "unconditional_create_race",   \* new-file uploads without If-None-Match
                     "conflict_move_before_baseline", \* rename first, then drop the baseline
                     "conflict_move_keeps_children", \* drop only the folder, not what is in it
                     "forget_sent_upload"}          \* ignore uploads whose answer was lost
ASSUME {"a", "a/f", "b"} \subseteq BasePaths
ASSUME BasePaths \subseteq {"a", "a/f", "a/g", "b"}

(* ------------------------------------------------------------------------- *)
(* Path hierarchy & conflict-sibling mapping (taildrive-core/src/path.rs)    *)
(* ------------------------------------------------------------------------- *)

HasG == "a/g" \in BasePaths

ConflictOf(p) ==
    CASE p = "a"   -> "a_c"
      [] p = "a/f" -> "a/f_c"
      [] p = "a/g" -> "a/g_c"
      [] p = "b"   -> "b_c"
      [] OTHER     -> p

\* Where the children of folder "a" are after it moved to its first or second conflict name.
MovedUnderAC(p) ==
    CASE p = "a/f" -> {"a_c/f", "a_c2/f"}
      [] p = "a/g" -> {"a_c/g", "a_c2/g"}
      [] OTHER     -> {}

AllPaths ==
    BasePaths
    \cup {ConflictOf(p) : p \in BasePaths}
    \cup {"a_c2", "a_c/f", "a_c2/f"}
    \cup (IF HasG THEN {"a_c/g", "a_c2/g"} ELSE {})

ParentOf(p) ==
    IF p \in {"a/f", "a/g", "a/f_c", "a/g_c"} THEN "a"
    ELSE IF p \in {"a_c/f", "a_c/g"} THEN "a_c"
    ELSE IF p \in {"a_c2/f", "a_c2/g"} THEN "a_c2"
    ELSE ""

Ancestors(p) ==
    IF ParentOf(p) = "" THEN {} ELSE {ParentOf(p)}

Descendants(p) ==
    {q \in AllPaths : ParentOf(q) = p}

Depth(p) ==
    IF ParentOf(p) = "" THEN 0 ELSE 1

\* Canonical ordering matching BTreeMap<DrivePath, _> / Reverse(depth) (sync.rs:63-67,173-174)
PathOrder ==
    IF HasG
    THEN <<"a", "a_c", "a_c2", "b", "b_c", "a/f", "a/f_c", "a/g", "a/g_c",
           "a_c/f", "a_c/g", "a_c2/f", "a_c2/g">>
    ELSE <<"a", "a_c", "a_c2", "b", "b_c", "a/f", "a/f_c", "a_c/f", "a_c2/f">>

\* Where a user edit originally made at base path p may legitimately reside
\* (at p itself, its conflict sibling(s), or under the moved conflict folder a_c/*).
AllowedLocations(p) ==
    IF p = "a" THEN {"a", "a_c", "a_c2"}
    ELSE IF p \in {"a/f", "a/g"} THEN {p, ConflictOf(p)} \cup MovedUnderAC(p)
    ELSE {p, ConflictOf(p)}

(* ------------------------------------------------------------------------- *)
(* Entry representation and pure plan_folder_sync (sync.rs:27-176)           *)
(* ------------------------------------------------------------------------- *)

Entries == {"NONE", "DIR"} \cup ContentVals

IsFile(e)    == e \in ContentVals
IsFolder(e)  == e = "DIR"
IsPresent(e) == e /= "NONE"
KindOf(e)    == IF e = "NONE" THEN "NONE" ELSE IF e = "DIR" THEN "DIR" ELSE "FILE"

Actions == {
    "None", "Upload", "Download",
    "CreateRemoteFolder", "CreateLocalFolder",
    "DeleteRemote", "DeleteLocal", "Conflict"
}

IsForward(a) == a \in {"Upload", "Download", "CreateRemoteFolder", "CreateLocalFolder", "Conflict"}
IsDelete(a)  == a \in {"DeleteRemote", "DeleteLocal"}

\* Pass 1 (top-down, sync.rs:42-59): identify kind conflicts so descendants are skipped.
KindConflicts(L, R) ==
    {p \in AllPaths :
        /\ IsPresent(L[p]) /\ IsPresent(R[p])
        /\ KindOf(L[p]) /= KindOf(R[p])
        /\ \A anc \in Ancestors(p) :
               ~(IsPresent(L[anc]) /\ IsPresent(R[anc]) /\ KindOf(L[anc]) /= KindOf(R[anc]))}

ActivePaths(L, R, B) ==
    {p \in AllPaths :
        /\ (IsPresent(L[p]) \/ IsPresent(R[p]) \/ IsPresent(B[p]))
        /\ \A anc \in Ancestors(p) : anc \notin KindConflicts(L, R)}

\* Core 3-way decision match (sync.rs:80-147)
ActionFor(p, L, R, B, keepRemote, keepLocal) ==
    LET l == L[p]
        r == R[p]
        b == B[p]
    IN
    IF IsPresent(l) /\ IsPresent(r) /\ KindOf(l) /= KindOf(r) THEN
        "Conflict"
    ELSE IF IsPresent(l) /\ IsPresent(r) THEN
        IF l = r THEN "None"
        ELSE IF IsFile(b) /\ b = r THEN "Upload"
        ELSE IF IsFile(b) /\ b = l THEN "Download"
        ELSE "Conflict"
    ELSE IF IsPresent(l) /\ ~IsPresent(r) /\ ~IsPresent(b) THEN
        IF IsFile(l) THEN "Upload" ELSE "CreateRemoteFolder"
    ELSE IF ~IsPresent(l) /\ IsPresent(r) /\ ~IsPresent(b) THEN
        IF IsFile(r) THEN "Download" ELSE "CreateLocalFolder"
    ELSE IF ~IsPresent(l) /\ IsPresent(r) /\ IsPresent(b) THEN
        IF IsFile(r) THEN
            IF IsFile(b) /\ b = r THEN "DeleteRemote"
            ELSE IF BUG_MODE = "delete_overwrites_edit" THEN "DeleteRemote"
            ELSE "Download"
        ELSE \* r is Folder
            IF IsFolder(b) /\ (BUG_MODE = "drop_keep_folder_guard" \/ p \notin keepRemote)
            THEN "DeleteRemote"
            ELSE "CreateLocalFolder"
    ELSE IF IsPresent(l) /\ ~IsPresent(r) /\ IsPresent(b) THEN
        IF IsFile(l) THEN
            IF IsFile(b) /\ b = l THEN "DeleteLocal"
            ELSE IF BUG_MODE = "delete_overwrites_edit" THEN "DeleteLocal"
            ELSE "Upload"
        ELSE \* l is Folder
            IF IsFolder(b) /\ (BUG_MODE = "drop_keep_folder_guard" \/ p \notin keepLocal)
            THEN "DeleteLocal"
            ELSE "CreateRemoteFolder"
    ELSE
        "None"

\* Pass 2 (bottom-up, sync.rs:61-170): evaluate depth-1 descendants first to
\* populate keep_remote_folders and keep_local_folders, then evaluate depth-0 roots.
ChildAction(p, L, R, B) ==
    IF p \in ActivePaths(L, R, B)
    THEN ActionFor(p, L, R, B, {}, {})
    ELSE "None"

KeepRemoteFolders(L, R, B) ==
    {anc \in AllPaths :
        \E c \in ActivePaths(L, R, B) :
            /\ anc \in Ancestors(c)
            /\ IsPresent(R[c])
            /\ ChildAction(c, L, R, B) /= "DeleteRemote"}

KeepLocalFolders(L, R, B) ==
    {anc \in AllPaths :
        \E c \in ActivePaths(L, R, B) :
            /\ anc \in Ancestors(c)
            /\ IsPresent(L[c])
            /\ ChildAction(c, L, R, B) /= "DeleteLocal"}

PlanFolderSync(L, R, B) ==
    [p \in AllPaths |->
        IF p \notin ActivePaths(L, R, B) THEN "None"
        ELSE IF Depth(p) = 1 THEN ChildAction(p, L, R, B)
        ELSE ActionFor(p, L, R, B, KeepRemoteFolders(L, R, B), KeepLocalFolders(L, R, B))]

(* ------------------------------------------------------------------------- *)
(* State variables                                                           *)
(* ------------------------------------------------------------------------- *)

VARIABLES
    local,              \* [AllPaths -> Entries]: local mirror filesystem tree
    remote,             \* [AllPaths -> Entries]: server tree
    baseline,           \* [AllPaths -> Entries]: SyncWorker checkpoint baseline
    phase,              \* "idle" | "syncing"
    snapLocal,          \* Local snapshot at StartSync (SyncWorker.swift:163)
    snapRemote,         \* Remote snapshot at StartSync (SyncWorker.swift:162)
    plan,               \* [AllPaths -> Actions]: remaining actions in current sync cycle
    unavailable,        \* SUBSET AllPaths: failed/blocked paths in current sync cycle (SyncWorker.swift:196)
    missing,            \* SUBSET AllPaths: items the last Android pass found missing without deleting them remotely
    sent,               \* [AllPaths -> Entries]: uploads whose answer was lost, until the next StartSync
    answersLeft,        \* 0..1: how many more uploads may end without an answer
    editsLeft,          \* 0..MaxEdits: remaining user edit budget for quiescence
    movedAside,         \* Ghost set SUBSET AllPaths: paths this client emptied by moving a conflict copy
    requiredSurviving,  \* Ghost set SUBSET (BasePaths \X ContentVals): active user edits that must not be silently lost
    cleanDeleted        \* Ghost set SUBSET BasePaths: files cleanly deleted by one side and untouched by the other

vars == <<
    local, remote, baseline, phase, snapLocal, snapRemote, plan, unavailable,
    missing, sent, answersLeft, editsLeft, movedAside, requiredSurviving, cleanDeleted
>>

(* ------------------------------------------------------------------------- *)
(* Representative synced initial states                                      *)
(* ------------------------------------------------------------------------- *)

EmptyTree == [p \in AllPaths |-> "NONE"]
TreeWithFolderAndFile ==
    [p \in AllPaths |->
        IF p = "a" THEN "DIR"
        ELSE IF p = "a/f" THEN "v1"
        ELSE IF p = "b" THEN "v1"
        ELSE "NONE"]
TreeWithEmptyFolder ==
    [p \in AllPaths |->
        IF p = "a" THEN "DIR"
        ELSE IF p = "b" THEN "v1"
        ELSE "NONE"]

InitTrees == {EmptyTree, TreeWithFolderAndFile, TreeWithEmptyFolder}

Init ==
    /\ \E t \in InitTrees :
           /\ local = t
           /\ remote = t
           /\ baseline = t
           /\ snapLocal = t
           /\ snapRemote = t
           /\ requiredSurviving = {<<p, t[p]>> : p \in {q \in BasePaths : IsFile(t[q])}}
    /\ phase = "idle"
    /\ plan = [p \in AllPaths |-> "None"]
    /\ unavailable = {}
    /\ missing = {}
    /\ sent = EmptyTree
    /\ answersLeft = 1
    /\ editsLeft = MaxEdits
    /\ movedAside = {}
    /\ cleanDeleted = {}

(* ------------------------------------------------------------------------- *)
(* Helper: ghost-set updates for user edits                                  *)
(* ------------------------------------------------------------------------- *)

\* Removing old file content at p when side S intentionally supersedes or deletes it.
RemoveOld(req, p, oldVal, otherVal, baseVal) ==
    IF IsFile(oldVal) /\ (otherVal /= oldVal \/ baseVal = oldVal)
    THEN req \ {<<p, oldVal>>}
    ELSE req

\* Adding new file content v at p when side S creates or edits it.
\* Note: reverting S[p] back to baseline[p] while O[p] /= baseline[p] is a revert
\* to baseline rather than a new edit in content-hash 3-way sync.
AddNew(req, p, newVal, otherVal, baseVal) ==
    IF newVal = baseVal /\ otherVal /= baseVal
    THEN req
    ELSE req \cup {<<p, newVal>>}

\* What this client knows to be on both sides. An edit or a delete on this client supersedes its own
\* upload like any synced version. What another client does is still judged by the saved baseline.
KnownBase(side, p) ==
    IF side = "local" /\ IsFile(sent[p]) /\ sent[p] = remote[p] THEN sent[p] ELSE baseline[p]

\* Clean-delete tracking for a single file p deleted on side S.
UpdateCleanDel(cd, p, oldVal, otherVal, baseVal) ==
    IF IsFile(oldVal) /\ otherVal = oldVal /\ baseVal = oldVal
    THEN cd \cup {p}
    ELSE cd \ {p}

(* ------------------------------------------------------------------------- *)
(* User mutations (when phase = "idle" /\ editsLeft > 0)                     *)
(* ------------------------------------------------------------------------- *)

\* Edit or create a file at p \in BasePaths on local (or remote)
UserWriteFile(side, p, v) ==
    /\ phase = "idle"
    /\ editsLeft > 0
    /\ p \in BasePaths
    /\ v \in ContentVals
    /\ LET S == IF side = "local" THEN local ELSE remote
           O == IF side = "local" THEN remote ELSE local
       IN
       /\ ~IsFolder(S[p])
       /\ S[p] /= v
       /\ \A anc \in Ancestors(p) : IsFolder(S[anc])
       /\ LET newS == [S EXCEPT ![p] = v]
              req1 == RemoveOld(requiredSurviving, p, S[p], O[p], KnownBase(side, p))
              req2 == AddNew(req1, p, v, O[p], baseline[p])
          IN
          /\ local' = IF side = "local" THEN newS ELSE local
          /\ remote' = IF side = "remote" THEN newS ELSE remote
          /\ requiredSurviving' = req2
          /\ cleanDeleted' = cleanDeleted \ {p}
          /\ editsLeft' = editsLeft - 1
          /\ UNCHANGED <<sent, answersLeft, missing, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Delete a file at p \in BasePaths on local (or remote)
UserDeleteFile(side, p) ==
    /\ phase = "idle"
    /\ editsLeft > 0
    /\ p \in BasePaths
    /\ LET S == IF side = "local" THEN local ELSE remote
           O == IF side = "local" THEN remote ELSE local
       IN
       /\ IsFile(S[p])
       /\ LET newS == [S EXCEPT ![p] = "NONE"]
              req1 == RemoveOld(requiredSurviving, p, S[p], O[p], KnownBase(side, p))
              cd1  == UpdateCleanDel(cleanDeleted, p, S[p], O[p], KnownBase(side, p))
          IN
          /\ local' = IF side = "local" THEN newS ELSE local
          /\ remote' = IF side = "remote" THEN newS ELSE remote
          /\ requiredSurviving' = req1
          /\ cleanDeleted' = cd1
          /\ editsLeft' = editsLeft - 1
          /\ UNCHANGED <<sent, answersLeft, missing, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Create folder "a" on local (or remote)
UserCreateFolder(side) ==
    /\ phase = "idle"
    /\ editsLeft > 0
    /\ LET S == IF side = "local" THEN local ELSE remote
       IN
       /\ S["a"] = "NONE"
       /\ LET newS == [S EXCEPT !["a"] = "DIR"]
          IN
          /\ local' = IF side = "local" THEN newS ELSE local
          /\ remote' = IF side = "remote" THEN newS ELSE remote
          /\ cleanDeleted' = cleanDeleted \ {"a"}
          /\ editsLeft' = editsLeft - 1
          /\ UNCHANGED <<sent, answersLeft, missing, baseline, phase, snapLocal, snapRemote, plan, unavailable, requiredSurviving>>

\* Recursively delete folder "a" (and all its children) on local (or remote)
UserDeleteFolderSubtree(side) ==
    /\ phase = "idle"
    /\ editsLeft > 0
    /\ LET S == IF side = "local" THEN local ELSE remote
           O == IF side = "local" THEN remote ELSE local
           children == {c \in BasePaths : ParentOf(c) = "a"}
       IN
       /\ IsFolder(S["a"])
       /\ LET newS == [q \in AllPaths |->
                          IF q = "a" \/ ParentOf(q) = "a" THEN "NONE" ELSE S[q]]
              \* Remove any child file values that were cleanly superseded/deleted
              removedPairs ==
                  {<<c, S[c]>> : c \in {x \in children :
                      IsFile(S[x]) /\ (O[x] /= S[x] \/ KnownBase(side, x) = S[x])}}
              newlyClean ==
                  {c \in children : IsFile(S[c]) /\ O[c] = S[c] /\ KnownBase(side, c) = S[c]}
          IN
          /\ local' = IF side = "local" THEN newS ELSE local
          /\ remote' = IF side = "remote" THEN newS ELSE remote
          /\ requiredSurviving' = requiredSurviving \ removedPairs
          /\ cleanDeleted' = cleanDeleted \cup newlyClean
          /\ editsLeft' = editsLeft - 1
          /\ UNCHANGED <<sent, answersLeft, missing, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Kind change on "a": replace folder "a" (and its subtree) with a file "a" = v
UserReplaceFolderWithFile(side, v) ==
    /\ phase = "idle"
    /\ editsLeft > 0
    /\ v \in ContentVals
    /\ LET S == IF side = "local" THEN local ELSE remote
           O == IF side = "local" THEN remote ELSE local
           children == {c \in BasePaths : ParentOf(c) = "a"}
       IN
       /\ IsFolder(S["a"])
       /\ LET newS == [q \in AllPaths |->
                          IF q = "a" THEN v
                          ELSE IF ParentOf(q) = "a" THEN "NONE"
                          ELSE S[q]]
              removedPairs ==
                  {<<c, S[c]>> : c \in {x \in children :
                      IsFile(S[x]) /\ (O[x] /= S[x] \/ KnownBase(side, x) = S[x])}}
              newlyClean ==
                  {c \in children : IsFile(S[c]) /\ O[c] = S[c] /\ KnownBase(side, c) = S[c]}
              req1 == requiredSurviving \ removedPairs
              req2 == AddNew(req1, "a", v, O["a"], baseline["a"])
          IN
          /\ local' = IF side = "local" THEN newS ELSE local
          /\ remote' = IF side = "remote" THEN newS ELSE remote
          /\ requiredSurviving' = req2
          /\ cleanDeleted' = (cleanDeleted \ {"a"}) \cup newlyClean
          /\ editsLeft' = editsLeft - 1
          /\ UNCHANGED <<sent, answersLeft, missing, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Kind change back on "a": replace a file "a" with a folder that holds "a/f" = v, for example
\* by restoring what UserReplaceFolderWithFile removed. One edit, like the other subtree edits.
UserReplaceFileWithFolder(side, v) ==
    /\ phase = "idle"
    /\ editsLeft > 0
    /\ v \in ContentVals
    /\ LET S == IF side = "local" THEN local ELSE remote
           O == IF side = "local" THEN remote ELSE local
       IN
       /\ IsFile(S["a"])
       /\ LET newS == [S EXCEPT !["a"] = "DIR", !["a/f"] = v]
              req1 == RemoveOld(requiredSurviving, "a", S["a"], O["a"], KnownBase(side, "a"))
              req2 == AddNew(req1, "a/f", v, O["a/f"], baseline["a/f"])
          IN
          /\ local' = IF side = "local" THEN newS ELSE local
          /\ remote' = IF side = "remote" THEN newS ELSE remote
          /\ requiredSurviving' = req2
          /\ cleanDeleted' = cleanDeleted \ {"a", "a/f"}
          /\ editsLeft' = editsLeft - 1
          /\ UNCHANGED <<sent, answersLeft, missing, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Another client edits an existing remote file while this client's Upload or
\* DeleteRemote of it is pending.
MidSyncRemoteEdit(p, v) ==
    /\ phase = "syncing"
    /\ editsLeft > 0
    /\ p \in BasePaths
    /\ v \in ContentVals
    /\ IsFile(snapRemote[p])
    /\ IsFile(remote[p])
    /\ remote[p] /= v
    /\ plan[p] \in {"Upload", "DeleteRemote"}
    /\ LET req1 == RemoveOld(requiredSurviving, p, remote[p], local[p], baseline[p])
           req2 == AddNew(req1, p, v, local[p], baseline[p])
       IN
       /\ remote' = [remote EXCEPT ![p] = v]
       /\ requiredSurviving' = req2
       /\ cleanDeleted' = cleanDeleted \ {p}
       /\ editsLeft' = editsLeft - 1
       /\ UNCHANGED <<sent, answersLeft, missing, local, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Another client creates p (a file, or folder "a") while this client's Upload
\* of a new file at p, or its DeleteRemote of the folder around p, is pending.
MidSyncRemoteCreate(p, e) ==
    /\ phase = "syncing"
    /\ editsLeft > 0
    /\ p \in BasePaths
    /\ IsFile(e) \/ (e = "DIR" /\ p = "a")
    /\ snapRemote[p] = "NONE"
    /\ remote[p] = "NONE"
    /\ \A anc \in Ancestors(p) : IsFolder(remote[anc])
    /\ \/ plan[p] = "Upload"
       \/ plan[p] = "None" /\ \E anc \in Ancestors(p) : plan[anc] = "DeleteRemote"
    /\ remote' = [remote EXCEPT ![p] = e]
    /\ requiredSurviving' = IF IsFile(e)
                            THEN AddNew(requiredSurviving, p, e, local[p], baseline[p])
                            ELSE requiredSurviving
    /\ cleanDeleted' = cleanDeleted \ {p}
    /\ editsLeft' = editsLeft - 1
    /\ UNCHANGED <<sent, answersLeft, missing, local, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* Another client deletes a file while this client's Upload over it is pending.
MidSyncRemoteDelete(p) ==
    /\ phase = "syncing"
    /\ editsLeft > 0
    /\ p \in BasePaths
    /\ IsFile(snapRemote[p])
    /\ IsFile(remote[p])
    /\ plan[p] = "Upload"
    /\ remote' = [remote EXCEPT ![p] = "NONE"]
    /\ requiredSurviving' = RemoveOld(requiredSurviving, p, remote[p], local[p], baseline[p])
    /\ cleanDeleted' = cleanDeleted \ {p}
    /\ editsLeft' = editsLeft - 1
    /\ UNCHANGED <<sent, answersLeft, missing, local, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

\* The server refuses the Upload of p because another client's unfinished upload holds the path.
\* The version there is still the snapshot's, so the file waits for the next cycle.
MidSyncUploadBusy(p) ==
    /\ phase = "syncing"
    /\ editsLeft > 0
    /\ plan[p] = "Upload"
    /\ plan' = [plan EXCEPT ![p] = "None"]
    /\ unavailable' = unavailable \cup {p}
    /\ editsLeft' = editsLeft - 1
    /\ UNCHANGED <<sent, answersLeft, missing, local, remote, baseline, phase, snapLocal, snapRemote,
                   requiredSurviving, cleanDeleted>>

\* Another client replaces folder "a" with a file while this client's
\* DeleteRemote of the folder is pending.
MidSyncRemoteReplaceFolder(v) ==
    /\ phase = "syncing"
    /\ editsLeft > 0
    /\ v \in ContentVals
    /\ plan["a"] = "DeleteRemote"
    /\ IsFolder(remote["a"])
    /\ LET removedPairs == {<<c, remote[c]>> : c \in {x \in BasePaths :
                              /\ ParentOf(x) = "a"
                              /\ IsFile(remote[x])
                              /\ (local[x] /= remote[x] \/ baseline[x] = remote[x])}}
       IN
       /\ remote' = [q \in AllPaths |->
                        IF q = "a" THEN v
                        ELSE IF ParentOf(q) = "a" THEN "NONE"
                        ELSE remote[q]]
       /\ requiredSurviving' =
              AddNew(requiredSurviving \ removedPairs, "a", v, local["a"], baseline["a"])
       /\ cleanDeleted' = cleanDeleted \ {"a"}
       /\ editsLeft' = editsLeft - 1
       /\ UNCHANGED <<sent, answersLeft, missing, local, baseline, phase, snapLocal, snapRemote, plan, unavailable>>

(* ------------------------------------------------------------------------- *)
(* SyncWorker.sync reconciliation (SyncWorker.swift:156-365)                 *)
(* ------------------------------------------------------------------------- *)

StartSync ==
    /\ phase = "idle"
    /\ (local /= remote \/ baseline /= local)
    \* Both clients drop the whole baseline when the sync folder is empty, so this is free then. Android
    \* also forgets missing items it cannot prove the user removed, and both forget everything if the
    \* folder was replaced.
    /\ LET emptied == \A q \in AllPaths : local[q] = "NONE" IN
       \E forgotten \in {{}} \cup (IF emptied THEN {AllPaths} ELSE {})
                 \cup (IF editsLeft = 0 THEN {} ELSE {AllPaths} \cup
                 (SUBSET {q \in AllPaths : IsPresent(baseline[q]) /\ ~IsPresent(local[q])})),
          looksTwice \in BOOLEAN :
       LET base == [q \in AllPaths |->
                       IF q \in forgotten THEN "NONE"
                       ELSE IF BUG_MODE = "forget_sent_upload" THEN baseline[q]
                       ELSE KnownBase("local", q)]
           p == PlanFolderSync(local, remote, base)
           waiting == IF looksTwice
                      THEN {q \in AllPaths :
                               /\ p[q] = "DeleteRemote"
                               /\ \E c \in {q} \cup Descendants(q) :
                                      p[c] = "DeleteRemote" /\ c \notin missing}
                      ELSE {}
           \* SyncWorker.swift:183-192: prune paths absent from both sides,
           \* and immediately record paths already equal on both sides.
           newBase == [q \in AllPaths |->
                          IF local[q] = "NONE" /\ remote[q] = "NONE" THEN "NONE"
                          ELSE IF local[q] = remote[q] /\ IsPresent(local[q]) THEN local[q]
                          ELSE base[q]]
           hasWork == \E q \in AllPaths \ waiting : p[q] /= "None"
       IN
       /\ baseline' = newBase
       /\ snapLocal' = local
       /\ snapRemote' = remote
       /\ plan' = [q \in AllPaths |-> IF q \in waiting THEN "None" ELSE p[q]]
       /\ unavailable' = IF hasWork THEN waiting ELSE {}
       /\ missing' = waiting
       /\ sent' = EmptyTree
       /\ phase' = IF hasWork THEN "syncing" ELSE "idle"
       /\ editsLeft' = IF forgotten = {} \/ (emptied /\ forgotten = AllPaths)
                       THEN editsLeft ELSE editsLeft - 1
       \* Forgetting an item brings it back on purpose.
       /\ cleanDeleted' = cleanDeleted \ forgotten
       /\ UNCHANGED <<answersLeft, local, remote, requiredSurviving>>

\* Deterministic Pass 3 emission order (sync.rs:172-175):
\* Tier 1: Forward depth 0, Tier 2: Forward depth 1,
\* Tier 3: Delete  depth 1, Tier 4: Delete  depth 0.
PendingAt(tier) ==
    CASE tier = 1 -> {i \in 1..Len(PathOrder) :
                         LET q == PathOrder[i] IN Depth(q) = 0 /\ IsForward(plan[q])}
      [] tier = 2 -> {i \in 1..Len(PathOrder) :
                         LET q == PathOrder[i] IN Depth(q) = 1 /\ IsForward(plan[q])}
      [] tier = 3 -> {i \in 1..Len(PathOrder) :
                         LET q == PathOrder[i] IN Depth(q) = 1 /\ IsDelete(plan[q])}
      [] tier = 4 -> {i \in 1..Len(PathOrder) :
                         LET q == PathOrder[i] IN Depth(q) = 0 /\ IsDelete(plan[q])}

MinOf(S) == CHOOSE x \in S : \A y \in S : x <= y

NextTier ==
    IF PendingAt(1) /= {} THEN 1
    ELSE IF PendingAt(2) /= {} THEN 2
    ELSE IF PendingAt(3) /= {} THEN 3
    ELSE IF PendingAt(4) /= {} THEN 4
    ELSE 0

\* Helper: LocalMirror.preserveConflict (LocalMirror.swift:115-134) +
\* SyncWorker.saveConflict (SyncWorker.swift:330-340):
\* Picks an unoccupied sibling path (checking both local and remote) and moves
\* the local item (and subtree if folder "a") there, clearing p from baseline.
PreserveConflictLocal(L, R, p) ==
    LET taken == IsPresent(L["a_c"]) \/ IsPresent(R["a_c"]) IN
    IF p = "a" /\ IsFolder(L["a"]) THEN
        LET c == IF taken THEN "a_c2" ELSE "a_c" IN
        [q \in AllPaths |->
            IF q = "a" \/ ParentOf(q) = "a" THEN "NONE"
            ELSE IF q = c THEN "DIR"
            ELSE IF ParentOf(q) = c THEN (IF q \in MovedUnderAC("a/f") THEN L["a/f"] ELSE L["a/g"])
            ELSE L[q]]
    ELSE IF p = "a" /\ taken THEN
        [L EXCEPT !["a_c2"] = L["a"], !["a"] = "NONE"]
    ELSE
        [L EXCEPT ![ConflictOf(p)] = L[p], ![p] = "NONE"]

\* The baseline after p is forgotten for a conflict move (Checkpoint.remove, preserveLocalConflict).
\* A folder takes its contents along. Below a file that replaced a folder, the user deleted them.
ForgetMoved(p) ==
    [q \in AllPaths |->
        IF q = p \/ (/\ p \in Ancestors(q)
                    /\ IsFolder(local[p])
                    /\ BUG_MODE /= "conflict_move_keeps_children")
        THEN "NONE" ELSE baseline[q]]

\* The server refuses an upload of p because of If-Match or If-None-Match: *.
UploadRefused(p) ==
    IF IsPresent(snapRemote[p])
    THEN remote[p] /= snapRemote[p]
    ELSE IsPresent(remote[p]) /\ BUG_MODE /= "unconditional_create_race"

\* The refused upload has no rival version to keep apart from the local file.
UploadDeferred(p) == ~IsPresent(remote[p]) \/ remote[p] = local[p]

\* The server refuses a delete of p because of If-Match or because the folder
\* gained children. A path that is already gone is 404, which counts as deleted.
DeleteRefused(p) ==
    \/ /\ IsPresent(remote[p])
       /\ remote[p] /= snapRemote[p]
       /\ BUG_MODE /= "unconditional_delete_race"
    \/ /\ IsFolder(remote[p])
       /\ \E c \in Descendants(p) : IsPresent(remote[c])

ApplyNextAction ==
    /\ phase = "syncing"
    /\ NextTier > 0
    /\ LET idx == MinOf(PendingAt(NextTier))
           p   == PathOrder[idx]
           act == plan[p]
           \* SyncWorker.swift:200-206: skip action if blocked by unavailable ancestor/descendant
           blocked == IF IsDelete(act)
                      THEN \E c \in Descendants(p) : c \in unavailable
                      ELSE \E anc \in Ancestors(p) : anc \in unavailable
       IN
       IF blocked THEN
           /\ plan' = [plan EXCEPT ![p] = "None"]
           /\ unavailable' = unavailable \cup {p}
           /\ UNCHANGED <<sent, answersLeft, missing, local, remote, baseline, phase, snapLocal, snapRemote,
                          editsLeft, requiredSurviving, cleanDeleted>>
       ELSE
           CASE act = "CreateRemoteFolder" ->
               /\ remote' = [remote EXCEPT ![p] = "DIR"]
               /\ baseline' = [baseline EXCEPT ![p] = "DIR"]
               /\ plan' = [plan EXCEPT ![p] = "None"]
               /\ UNCHANGED <<sent, answersLeft, missing, local, phase, snapLocal, snapRemote, unavailable,
                              editsLeft, requiredSurviving, cleanDeleted>>
             [] act = "CreateLocalFolder" ->
               /\ local' = [local EXCEPT ![p] = "DIR"]
               /\ baseline' = [baseline EXCEPT ![p] = "DIR"]
               /\ plan' = [plan EXCEPT ![p] = "None"]
               /\ UNCHANGED <<sent, answersLeft, missing, remote, phase, snapLocal, snapRemote, unavailable,
                              editsLeft, requiredSurviving, cleanDeleted>>
             [] act = "Upload" ->
               IF UploadRefused(p) /\ UploadDeferred(p) THEN
                   \* The next cycle uploads the file again or records the same content, unless
                   \* the transfer core (commit.rs) already found that content on the server and
                   \* reports the upload as done.
                   /\ plan' = [plan EXCEPT ![p] = "None"]
                   /\ \/ /\ unavailable' = unavailable \cup {p}
                         /\ UNCHANGED baseline
                      \/ /\ remote[p] = local[p]
                         /\ baseline' = [baseline EXCEPT ![p] = local[p]]
                         /\ UNCHANGED unavailable
                   /\ UNCHANGED <<sent, answersLeft, missing, local, remote, phase, snapLocal, snapRemote,
                                  editsLeft, requiredSurviving, cleanDeleted>>
               ELSE IF UploadRefused(p) THEN
                   \* 409 ERR_CONFLICT -> saveConflict preserves local copy as sibling
                   /\ local' = PreserveConflictLocal(local, remote, p)
                   /\ baseline' = ForgetMoved(p)
                   /\ plan' = [plan EXCEPT ![p] = "None"]
                   /\ UNCHANGED <<sent, answersLeft, missing, remote, phase, snapLocal, snapRemote, unavailable,
                                  editsLeft, requiredSurviving, cleanDeleted>>
               ELSE
                   /\ remote' = [remote EXCEPT ![p] = local[p]]
                   /\ baseline' = [baseline EXCEPT ![p] = local[p]]
                   /\ plan' = [plan EXCEPT ![p] = "None"]
                   /\ UNCHANGED <<sent, answersLeft, missing, local, phase, snapLocal, snapRemote, unavailable,
                                  editsLeft, requiredSurviving, cleanDeleted>>
             [] act = "Download" ->
               /\ local' = [local EXCEPT ![p] = remote[p]]
               /\ baseline' = [baseline EXCEPT ![p] = remote[p]]
               /\ plan' = [plan EXCEPT ![p] = "None"]
               /\ UNCHANGED <<sent, answersLeft, missing, remote, phase, snapLocal, snapRemote, unavailable,
                              editsLeft, requiredSurviving, cleanDeleted>>
             [] act = "DeleteRemote" ->
               \* 409 ERR_CONFLICT or ERR_NOT_EMPTY. The worker skips the delete of every
               \* folder around an unavailable path (hasDescendant), so those deletes are
               \* dropped in the same step.
               IF DeleteRefused(p) THEN
                   LET skipped == {p} \cup {anc \in Ancestors(p) : plan[anc] = "DeleteRemote"} IN
                   /\ plan' = [q \in AllPaths |-> IF q \in skipped THEN "None" ELSE plan[q]]
                   /\ unavailable' = unavailable \cup skipped
                   /\ UNCHANGED <<sent, answersLeft, missing, local, remote, baseline, phase, snapLocal, snapRemote,
                                  editsLeft, requiredSurviving, cleanDeleted>>
               ELSE
                   /\ remote' = [remote EXCEPT ![p] = "NONE"]
                   /\ baseline' = [baseline EXCEPT ![p] = "NONE"]
                   /\ plan' = [plan EXCEPT ![p] = "None"]
                   /\ UNCHANGED <<sent, answersLeft, missing, local, phase, snapLocal, snapRemote, unavailable,
                                  editsLeft, requiredSurviving, cleanDeleted>>
             [] act = "DeleteLocal" ->
               \* LocalMirror.delete rejects non-empty folder (LocalMirror.swift:150-155)
               IF IsFolder(local[p]) /\ (\E c \in Descendants(p) : IsPresent(local[c])) THEN
                   /\ plan' = [plan EXCEPT ![p] = "None"]
                   /\ unavailable' = unavailable \cup {p}
                   /\ UNCHANGED <<sent, answersLeft, missing, local, remote, baseline, phase, snapLocal, snapRemote,
                                  editsLeft, requiredSurviving, cleanDeleted>>
               ELSE
                   /\ local' = [local EXCEPT ![p] = "NONE"]
                   /\ baseline' = [baseline EXCEPT ![p] = "NONE"]
                   /\ plan' = [plan EXCEPT ![p] = "None"]
                   /\ UNCHANGED <<sent, answersLeft, missing, remote, phase, snapLocal, snapRemote, unavailable,
                                  editsLeft, requiredSurviving, cleanDeleted>>
             [] act = "Conflict" ->
               \* SyncWorker.saveConflict (SyncWorker.swift:324-340): moves local copy
               \* to sibling path and forgets it in the baseline, leaving rescan to converge.
               /\ local' = PreserveConflictLocal(local, remote, p)
               /\ baseline' = ForgetMoved(p)
               /\ plan' = [plan EXCEPT ![p] = "None"]
               /\ UNCHANGED <<sent, answersLeft, missing, remote, phase, snapLocal, snapRemote, unavailable,
                              editsLeft, requiredSurviving, cleanDeleted>>

\* The client stops during a sync. Between two actions nothing is half done. A conflict move has
\* two steps (saveConflictLocked, preserveLocalConflict), and only the first one has happened.
Crash ==
    /\ phase = "syncing"
    /\ editsLeft > 0
    /\ \/ UNCHANGED <<local, baseline>>
       \/ /\ NextTier > 0
          /\ LET p == PathOrder[MinOf(PendingAt(NextTier))] IN
             /\ \A anc \in Ancestors(p) : anc \notin unavailable
             /\ plan[p] = "Conflict"
                \/ (plan[p] = "Upload" /\ UploadRefused(p) /\ ~UploadDeferred(p))
             /\ IF BUG_MODE = "conflict_move_before_baseline"
                THEN local' = PreserveConflictLocal(local, remote, p) /\ UNCHANGED baseline
                ELSE baseline' = ForgetMoved(p) /\ UNCHANGED local
    /\ phase' = "idle"
    /\ plan' = [q \in AllPaths |-> "None"]
    /\ unavailable' = {}
    /\ missing' = {}
    /\ editsLeft' = editsLeft - 1
    /\ UNCHANGED <<sent, answersLeft, remote, snapLocal, snapRemote, requiredSurviving, cleanDeleted>>

\* The sync ends during the Upload of p. The server saves the file or not, and this client does not
\* learn which. With remembers = FALSE it does not even know that it sent something.
UploadAnswerLost(remembers) ==
    /\ phase = "syncing"
    /\ answersLeft > 0
    /\ NextTier > 0
    /\ LET p == PathOrder[MinOf(PendingAt(NextTier))] IN
       /\ plan[p] = "Upload"
       /\ \A anc \in Ancestors(p) : anc \notin unavailable
       /\ ~UploadRefused(p)
       /\ remote' = [remote EXCEPT ![p] = local[p]] \/ UNCHANGED remote
       /\ sent' = IF remembers THEN [sent EXCEPT ![p] = local[p]] ELSE sent
    /\ phase' = "idle"
    /\ plan' = [q \in AllPaths |-> "None"]
    /\ unavailable' = {}
    /\ missing' = {}
    /\ answersLeft' = answersLeft - 1
    /\ UNCHANGED <<editsLeft, local, baseline, snapLocal, snapRemote, requiredSurviving, cleanDeleted>>

FinishSync ==
    /\ phase = "syncing"
    /\ NextTier = 0
    /\ phase' = "idle"
    /\ unavailable' = {}
    /\ UNCHANGED <<sent, answersLeft, missing, local, remote, baseline, snapLocal, snapRemote, plan,
                   editsLeft, requiredSurviving, cleanDeleted>>

\* Stuttering step once converged (keeps the transition system deadlock-free)
ConvergedIdle ==
    /\ phase = "idle"
    /\ local = remote
    /\ baseline = local
    /\ UNCHANGED vars

(* ------------------------------------------------------------------------- *)
(* Next-state relation and fairness                                          *)
(* ------------------------------------------------------------------------- *)

\* Only a conflict move empties a path whose plan is Upload or Conflict, or a path in a folder
\* whose plan is Conflict. The path stays in the ghost set until it holds something again. Every step updates it here, from local and local'.
TrackMoves ==
    movedAside' = {p \in AllPaths :
        /\ ~IsPresent(local'[p])
        /\ \/ p \in movedAside
           \/ /\ phase = "syncing"
              /\ IsPresent(local[p])
              /\ \/ plan[p] \in {"Upload", "Conflict"}
                 \/ \E anc \in Ancestors(p) : plan[anc] = "Conflict"}

SyncProgress == (StartSync \/ ApplyNextAction \/ FinishSync) /\ TrackMoves

EnvironmentStep ==
    \/ \E s \in {"local", "remote"}, p \in BasePaths, v \in ContentVals : UserWriteFile(s, p, v)
    \/ \E s \in {"local", "remote"}, p \in BasePaths : UserDeleteFile(s, p)
    \/ \E s \in {"local", "remote"} : UserCreateFolder(s)
    \/ \E s \in {"local", "remote"} : UserDeleteFolderSubtree(s)
    \/ \E s \in {"local", "remote"}, v \in ContentVals : UserReplaceFolderWithFile(s, v)
    \/ \E s \in {"local", "remote"}, v \in ContentVals : UserReplaceFileWithFolder(s, v)
    \/ \E p \in BasePaths, v \in ContentVals : MidSyncRemoteEdit(p, v)
    \/ \E p \in BasePaths, e \in ContentVals \cup {"DIR"} : MidSyncRemoteCreate(p, e)
    \/ \E p \in BasePaths : MidSyncRemoteDelete(p)
    \/ \E p \in BasePaths : MidSyncUploadBusy(p)
    \/ \E v \in ContentVals : MidSyncRemoteReplaceFolder(v)
    \/ Crash
    \/ \E remembers \in BOOLEAN : UploadAnswerLost(remembers)

Next ==
    \/ EnvironmentStep /\ TrackMoves
    \/ SyncProgress
    \/ ConvergedIdle

Spec == Init /\ [][Next]_vars /\ WF_vars(SyncProgress)

(* ------------------------------------------------------------------------- *)
(* Safety Invariants                                                         *)
(* ------------------------------------------------------------------------- *)

TypeOK ==
    /\ local \in [AllPaths -> Entries]
    /\ remote \in [AllPaths -> Entries]
    /\ baseline \in [AllPaths -> Entries]
    /\ phase \in {"idle", "syncing"}
    /\ snapLocal \in [AllPaths -> Entries]
    /\ snapRemote \in [AllPaths -> Entries]
    /\ plan \in [AllPaths -> Actions]
    /\ unavailable \subseteq AllPaths
    /\ missing \subseteq AllPaths
    /\ sent \in [AllPaths -> Entries]
    /\ answersLeft \in 0..1
    /\ editsLeft \in 0..MaxEdits
    /\ movedAside \subseteq AllPaths
    /\ requiredSurviving \subseteq (BasePaths \X ContentVals)
    /\ cleanDeleted \subseteq BasePaths

\* Every present entry in both local and remote trees has its parent present as a folder.
TreeWellFormed ==
    /\ \A p \in AllPaths :
           IsPresent(local[p]) => \A anc \in Ancestors(p) : IsFolder(local[anc])
    /\ \A p \in AllPaths :
           IsPresent(remote[p]) => \A anc \in Ancestors(p) : IsFolder(remote[anc])

\* Every active user edit survives either on local or remote at its original path,
\* its conflict sibling, or under the moved conflict folder (a_c/*).
NoSilentEditLoss ==
    \A pair \in requiredSurviving :
        \E q \in AllowedLocations(pair[1]) :
            local[q] = pair[2] \/ remote[q] = pair[2]

\* A cleanly deleted file (deleted on one side, unchanged on the other, not recreated)
\* is never resurrected by sync (never planned for Upload/Download, absent once converged).
NoResurrectionOfCleanDelete ==
    \A p \in cleanDeleted :
        /\ (phase = "syncing" => plan[p] \notin {"Upload", "Download"})
        /\ (phase = "idle" /\ local = remote => local[p] = "NONE" /\ remote[p] = "NONE")

\* A path this client emptied by moving a conflict copy never looks like the user deleted it, even
\* after a crash inside the move.
ConflictMoveIsNotADelete ==
    \A p \in movedAside : plan[p] /= "DeleteRemote"

\* plan_folder_sync never plans DeleteRemote/DeleteLocal on a folder whose descendant
\* on that side is being kept (keep_remote_folders / keep_local_folders guard, sync.rs:119,137).
NonEmptyFolderProtected ==
    /\ \A p \in AllPaths :
           (phase = "syncing" /\ plan[p] = "DeleteRemote" /\ IsFolder(snapRemote[p])) =>
               \A c \in Descendants(p) :
                   IsPresent(snapRemote[c]) =>
                       (plan[c] = "DeleteRemote" \/ remote[c] = "NONE")
    /\ \A p \in AllPaths :
           (phase = "syncing" /\ plan[p] = "DeleteLocal" /\ IsFolder(snapLocal[p])) =>
               \A c \in Descendants(p) :
                   IsPresent(snapLocal[c]) =>
                       (plan[c] = "DeleteLocal" \/ local[c] = "NONE")

(* ------------------------------------------------------------------------- *)
(* Temporal Liveness Property                                                *)
(* ------------------------------------------------------------------------- *)

\* Once the bounded user edits finish, fair sync cycles eventually converge
\* local, remote, and baseline to identical well-formed trees.
EventualConvergence ==
    <>[] (phase = "idle" /\ local = remote /\ baseline = local)

=============================================================================
