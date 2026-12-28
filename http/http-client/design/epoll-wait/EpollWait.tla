---------------------------- MODULE EpollWait ----------------------------
(* Platform thread T reads from A, then reuses its epoll set and eventfd to connect B.
   Thread C can close A during either operation. A held reference can keep A's socket
   in the epoll set after its descriptor number becomes available for B.
   See README.md for the Java methods and TLC configurations. *)
EXTENDS Naturals, FiniteSets

CONSTANTS
  AllowHold,           \* environment may hold fA open past its descriptor
  UseFdLock,           \* FALSE omits the descriptor read/write lock
  PublishFirst,        \* FALSE publishes the waiter after the close check
  SliceTimeout,        \* TRUE permits a timeout when no event is ready
  RebuildOnFailedDel   \* FALSE keeps the socket entries if EPOLL_CTL_DEL fails

Files == {"fA", "fB"}
FDs   == {1, 2}
None  == "none"

VARIABLES
  fdt,        \* descriptor table: number -> open file or None
  refs,       \* references to each open file (descriptor, hold)
  held,       \* environment holds fA
  ready,      \* the file would report the event its epoll entry asks for
  items,      \* socket entries of W's epoll set: <<file, number>>
  kick,       \* W's eventfd counter is non-zero
  hsDone,     \* B's handshake has completed
  closeA,     \* "open" | "closed"   (EpollChannel.closeState of A)
  slotA,      \* A.readerWaiter = W
  rd, wr,     \* A.fdLock: T holds the read lock / C holds the write lock
  tpc, tKind, tEv,   \* T: program counter, last wait result, files in the last batch
  cpc, cSaw,         \* C: program counter, whether it saw the slot
  fdB,        \* B's descriptor number, 0 before the socket exists
  connected,  \* T reported B connected
  staleUse    \* Records a descriptor mismatch in recv, EPOLL_CTL_ADD, or finishConnect

vars == <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, wr,
          tpc, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>

Init ==
  /\ fdt = [n \in FDs |-> IF n = 1 THEN "fA" ELSE None]
  /\ refs = [f \in Files |-> IF f = "fA" THEN 1 ELSE 0]
  /\ held = FALSE /\ ready = [f \in Files |-> FALSE]
  /\ items = {} /\ kick = FALSE /\ hsDone = FALSE
  /\ closeA = "open" /\ slotA = FALSE /\ rd = FALSE /\ wr = FALSE
  /\ tpc = "rTop" /\ tKind = "NONE" /\ tEv = {}
  /\ cpc = "c0" /\ cSaw = FALSE /\ fdB = 0 /\ connected = FALSE /\ staleUse = FALSE

\* ---- kernel helpers ----
DropRef(f) ==
  /\ refs' = [refs EXCEPT ![f] = @ - 1]
  /\ IF refs[f] = 1
       THEN /\ items' = {it \in items : it[1] # f}
            /\ ready' = [ready EXCEPT ![f] = FALSE]
       ELSE UNCHANGED <<items, ready>>

\* After EPOLL_CTL_DEL fails, the next EpollKernelWaiter.add replaces the set.
\* No wait occurs before that call, so Del can model the replacement here.
Del(n) ==
  LET f == fdt[n] IN
  IF f # None /\ <<f, n>> \in items
    THEN items' = items \ {<<f, n>>}
    ELSE IF RebuildOnFailedDel THEN items' = {} ELSE items' = items

\* epoll_wait + EpollKernelWaiter.drain
Wait(next) ==
  LET rdy == {it \in items : ready[it[1]]} IN
  /\ tpc' = next
  /\ \/ /\ rdy # {}
        /\ tKind' = "SOCKET" /\ tEv' = {it[1] : it \in rdy} /\ kick' = FALSE
     \/ /\ rdy = {} /\ kick
        /\ tKind' = "KICKED" /\ tEv' = {} /\ kick' = FALSE
     \/ /\ rdy = {} /\ ~kick /\ SliceTimeout
        /\ tKind' = "TIMEOUT" /\ tEv' = {} /\ kick' = kick

LowestFree == CHOOSE n \in FDs : fdt[n] = None /\ \A m \in FDs : m < n => fdt[m] # None

\* ---- thread T ----
TStep ==
  \/ /\ tpc = "rTop"       \* readLocked: top of loop
     /\ tpc' = IF closeA = "closed" THEN "bOpen" ELSE "rChk"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "rChk"       \* guardedRecv: lock, check
     /\ UseFdLock => ~wr
     /\ IF closeA = "closed" THEN tpc' = "rTop" /\ rd' = rd
                             ELSE tpc' = "rRecv" /\ rd' = UseFdLock
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "rRecv"      \* recv(1), unlock
     /\ staleUse' = (staleUse \/ fdt[1] # "fA")
     /\ rd' = FALSE
     /\ IF fdt[1] # None /\ ready[fdt[1]]
          THEN ready' = [ready EXCEPT ![fdt[1]] = FALSE] /\ tpc' = "bOpen"   \* got bytes
          ELSE ready' = ready /\ tpc' = "kPub"                               \* EAGAIN
     /\ UNCHANGED <<fdt, refs, held, items, kick, hsDone, closeA, slotA, wr, tKind, tEv, cpc, cSaw, fdB, connected>>
  \/ /\ tpc = "kPub"       \* kernelAwait: publish the waiter slot
     /\ slotA' = PublishFirst
     /\ tpc' = "kChk"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "kChk"       \* lock, check
     /\ UseFdLock => ~wr
     /\ IF closeA = "closed" THEN tpc' = "kUnpub" /\ rd' = rd
                             ELSE tpc' = "kAdd" /\ rd' = UseFdLock
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "kAdd"       \* EPOLL_CTL_ADD(1), unlock
     /\ staleUse' = (staleUse \/ fdt[1] # "fA")
     /\ items' = IF fdt[1] = None THEN items ELSE items \cup {<<fdt[1], 1>>}
     /\ rd' = FALSE /\ slotA' = TRUE /\ tpc' = "kWait"
     /\ UNCHANGED <<fdt, refs, held, ready, kick, hsDone, closeA, wr, tKind, tEv, cpc, cSaw, fdB, connected>>
  \/ /\ tpc = "kWait" /\ Wait("kPost")
     /\ UNCHANGED <<fdt, refs, held, ready, items, hsDone, closeA, slotA, rd, wr, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "kPost"
     /\ tpc' = IF closeA = "closed" \/ tKind = "SOCKET" THEN "kFin" ELSE "kWait"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "kFin"       \* The model combines removal and clearing the slot in one step.
     /\ Del(1) /\ slotA' = FALSE /\ tpc' = "rTop"
     /\ UNCHANGED <<fdt, refs, held, ready, kick, hsDone, closeA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "kUnpub"
     /\ slotA' = FALSE /\ tpc' = "rTop"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \* ---- connect of B ----
  \/ /\ tpc = "bOpen"      \* socket(), connect() -> EINPROGRESS
     /\ fdB' = LowestFree
     /\ fdt' = [fdt EXCEPT ![LowestFree] = "fB"]
     /\ refs' = [refs EXCEPT !["fB"] = 1]
     /\ tpc' = "bAdd"
     /\ UNCHANGED <<held, ready, items, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, connected, staleUse>>
  \/ /\ tpc = "bAdd"       \* kernelAwait(EPOLLOUT): EPOLL_CTL_ADD(fdB)
     /\ staleUse' = (staleUse \/ fdt[fdB] # "fB")
     /\ items' = items \cup {<<fdt[fdB], fdB>>}
     /\ tpc' = "bWait"
     /\ UNCHANGED <<fdt, refs, held, ready, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected>>
  \/ /\ tpc = "bWait" /\ Wait("bPost")
     /\ UNCHANGED <<fdt, refs, held, ready, items, hsDone, closeA, slotA, rd, wr, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "bPost"
     /\ tpc' = IF tKind = "SOCKET" THEN "bFin" ELSE "bWait"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "bFin"
     /\ Del(fdB) /\ tpc' = "bFinish"
     /\ UNCHANGED <<fdt, refs, held, ready, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ tpc = "bFinish"    \* SO_ERROR can be zero during the handshake. getpeername succeeds only after it.
     /\ staleUse' = (staleUse \/ fdt[fdB] # "fB")
     /\ IF hsDone THEN connected' = TRUE /\ tpc' = "done"
                  ELSE connected' = connected /\ tpc' = "bAdd"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, wr, tKind, tEv, cpc, cSaw, fdB>>

\* ---- thread C: EpollChannel.close() of A ----
CStep ==
  \/ /\ cpc = "c0" /\ closeA = "open"       \* CAS
     /\ closeA' = "closed" /\ cpc' = "c1"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, slotA, rd, wr, tpc, tKind, tEv, cSaw, fdB, connected, staleUse>>
  \/ /\ cpc = "c1"
     /\ cSaw' = slotA /\ cpc' = "c2"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, wr, tpc, tKind, tEv, fdB, connected, staleUse>>
  \/ /\ cpc = "c2"
     /\ kick' = (kick \/ cSaw) /\ cpc' = "c3"
     /\ UNCHANGED <<fdt, refs, held, ready, items, hsDone, closeA, slotA, rd, wr, tpc, tKind, tEv, cSaw, fdB, connected, staleUse>>
  \/ /\ cpc = "c3"                          \* fdLock.writeLock().lock()
     /\ UseFdLock => ~rd
     /\ wr' = UseFdLock /\ cpc' = "c4"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, tpc, tKind, tEv, cSaw, fdB, connected, staleUse>>
  \/ /\ cpc = "c4"                          \* close(1)
     /\ fdt' = [fdt EXCEPT ![1] = None]
     /\ DropRef("fA") /\ cpc' = "c5"
     /\ UNCHANGED <<held, kick, hsDone, closeA, slotA, rd, wr, tpc, tKind, tEv, cSaw, fdB, connected, staleUse>>
  \/ /\ cpc = "c5"
     /\ wr' = FALSE /\ cpc' = "done"
     /\ UNCHANGED <<fdt, refs, held, ready, items, kick, hsDone, closeA, slotA, rd, tpc, tKind, tEv, cSaw, fdB, connected, staleUse>>

\* ---- environment ----
Env ==
  \/ /\ AllowHold /\ ~held /\ fdt[1] = "fA"           \* fork: a copy of descriptor 1
     /\ held' = TRUE /\ refs' = [refs EXCEPT !["fA"] = @ + 1]
     /\ UNCHANGED <<fdt, ready, items, kick, hsDone, closeA, slotA, rd, wr, tpc, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ held                                          \* exec closes the inherited close-on-exec descriptor
     /\ held' = FALSE /\ DropRef("fA")
     /\ UNCHANGED <<fdt, kick, hsDone, closeA, slotA, rd, wr, tpc, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ refs["fA"] > 0 /\ ~ready["fA"]                \* A's peer sends
     /\ ready' = [ready EXCEPT !["fA"] = TRUE]
     /\ UNCHANGED <<fdt, refs, held, items, kick, hsDone, closeA, slotA, rd, wr, tpc, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>
  \/ /\ fdB # 0 /\ ~hsDone                            \* B's handshake completes
     /\ hsDone' = TRUE /\ ready' = [ready EXCEPT !["fB"] = TRUE]
     /\ UNCHANGED <<fdt, refs, held, items, kick, closeA, slotA, rd, wr, tpc, tKind, tEv, cpc, cSaw, fdB, connected, staleUse>>

Next == TStep \/ CStep \/ Env
Spec == Init /\ [][Next]_vars /\ WF_vars(TStep) /\ WF_vars(CStep)

\* ---- properties ----
TypeOK ==
  /\ fdt \in [FDs -> Files \cup {None}] /\ refs \in [Files -> 0..2]
  /\ items \subseteq (Files \X FDs) /\ fdB \in 0..2

\* A batch that signals socket readiness must include the expected socket.
NoForeignEvent ==
  /\ (tpc = "kPost" /\ tKind = "SOCKET") => "fA" \in tEv
  /\ (tpc = "bPost" /\ tKind = "SOCKET") => "fB" \in tEv
NoStaleDescriptorUse == ~staleUse
ConnectByOwnHandshake == connected => hsDone
ReadOver == tpc \in {"bOpen", "bAdd", "bWait", "bPost", "bFin", "bFinish", "done"}
CloseEndsRead == (closeA = "closed") ~> ReadOver
=============================================================================
