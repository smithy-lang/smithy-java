# Epoll waits during channel close

`EpollWait.tla` models a platform thread that reuses its kernel waiter across two channels.
Run TLC separately from the Java build to check the model. The model does not verify the Java code.

## What it models

Thread `T` owns one epoll set and one eventfd. It reads from channel A, then connects channel B.
Thread `C` can close A at any time. The environment can send data on A or complete B's handshake.
It can also hold a reference to A's socket, as a child process can between `fork` and `exec`.

`LinuxModel` implements the same descriptor and readiness rules for the simulator.
`EpollKernelConformanceTest` compares scripted calls on the simulator with Linux results.

| Rule in the specification | In `LinuxModel` |
|---|---|
| An open file and a descriptor number identify an epoll entry (`items`) | `epollCtl`, `Item` |
| Dropping the last file reference removes its entries (`DropRef`) | `close`, `release` |
| A new descriptor gets the lowest free number (`LowestFree`) | `install` |
| A removal matches both the number and the file it names (`Del`) | `epollCtl` with `EPOLL_CTL_DEL` |
| A kick keeps the eventfd readable until a read clears its counter | `EventFd.poll`, `eventfdRead` |

## How the steps map to the Java code

| Label | Code |
|---|---|
| `rTop`, `rChk`, `rRecv` | `readLocked` and `guardedRecv` check for close and guard `recv` with the read lock |
| `kPub` | `kernelAwait` publishes the waiter in `readerWaiter` |
| `kChk`, `kAdd` | `kernelAwait` checks for close and calls `EpollKernelWaiter.add` under the descriptor read lock |
| `kWait`, `kPost` | `EpollKernelWaiter.await` and the checks after it |
| `kFin` | `kernelAwait` calls `EpollKernelWaiter.remove` and clears `readerWaiter` |
| `kUnpub` | `kernelAwait` clears `readerWaiter` when close prevents registration |
| `bOpen` to `bFinish` | `EpollChannel.connect` and `doConnect` wait for writability. They then call `finishConnect` and check that the socket has a peer. |
| `c0` to `c2` | `EpollChannel.close(int)` sets the close state and kicks the waiter if it sees one |
| `c3` to `c5` | `EpollChannel.close(int)` closes the socket under the descriptor write lock |

## Properties

| Name | Meaning |
|---|---|
| `NoForeignEvent` | A wait that reports socket readiness includes an event from the expected socket. |
| `NoStaleDescriptorUse` | `recv`, `EPOLL_CTL_ADD`, and `finishConnect` use a number that still names their socket. |
| `ConnectByOwnHandshake` | `T` reports B connected only after B's handshake completes. |
| `CloseEndsRead` | Once `C` marks A closed, the read on A eventually ends. Both threads have weak fairness. |

## Configurations

All configurations let the environment hold a second reference to A's socket.
Each mutant removes one safeguard.
TLC must reject each mutant. A mutant that passes shows that the model cannot detect that mistake.

| Configuration | Change | Expected result |
|---|---|---|
| `design.cfg` | none | No error, 1,336 distinct states |
| `design-slice.cfg` | Allow a wait to time out | No error, 1,886 distinct states |
| `mutant-no-descriptor-lock.cfg` | Omit the descriptor lock | `NoStaleDescriptorUse` fails |
| `mutant-late-publish.cfg` | Publish the waiter after the close check | `CloseEndsRead` fails |
| `mutant-ignored-removal.cfg` | Ignore a failed `EPOLL_CTL_DEL` | `NoForeignEvent` fails |

The late-publish mutant disables slice timeouts. If close misses the waiter, the thread can sleep indefinitely.
In the Java code, the default 100 ms slice lets the waiter check for close again.

A second reference keeps A's epoll entry alive after A closes its descriptor.
`EPOLL_CTL_DEL` cannot remove that entry with A's old number.
In the ignored-removal mutant, an event from A can then end the wait for B.

With `RebuildOnFailedDel` set to `TRUE`, the model clears the socket entries when removal fails.
The next call to `EpollKernelWaiter.add` replaces the set. No wait occurs between removal and that call.

## How to run it

Get `tla2tools.jar` from the releases of <https://github.com/tlaplus/tlaplus>. It needs Java 11 or later.

```sh
cd http/http-client/design/epoll-wait
for c in design design-slice mutant-no-descriptor-lock mutant-late-publish mutant-ignored-removal; do
    java -cp /path/to/tla2tools.jar tlc2.TLC -deadlock -config $c.cfg -metadir /tmp/tlc-$c EpollWait.tla
done
```

`-deadlock` disables TLC's deadlock check. The model permits a terminal state after both threads finish.

## Model limits

- TLC checks one waiting thread, two sockets, and two socket descriptor numbers. Each model step is atomic.
  Java threads can interleave between operations that the model groups into one step.
- A model wait consumes all ready entries and any pending kick in one step. A Java platform waiter reports at most
  two events per wait.
- `SimulatedEpollKernel` checks the Java code for stale socket calls and stale events.
  An `EPOLL_CTL_ADD` call supplies only a descriptor number, so the simulator cannot identify the intended socket.
- The model omits descriptor and memory exhaustion, virtual threads, the reactor, and pooled waiters.
  The model assumes that epoll set replacement succeeds.
- The model has no clock. Slice timeouts can occur, but the model does not check elapsed time, deadlines,
  watchdogs, or interrupts.
