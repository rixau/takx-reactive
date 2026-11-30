# A destroyed panel keeps its WebView until WebKit's deferred open has run (OpenJFX crash in `WebPage.twkOpen`)

**Decision:**
- **Root cause, an OpenJFX 21.0.5 bug that the runtime reaches in TAKX, not only in the tests.** `WebEngine.load(url)` calls `WebPage.open(frame, url)`. If the page is still loading (`twkIsLoading`, which is true while any fetch or XHR of the page is in flight, not only during the main load), `open` does not load at once: it posts `twkOpen(frame, url)` to the FX queue with `Invoker.postOnEventThread`. That posted call has no `isDisposed` or frame check (its lambda is just `twkOpen(frameID, url)`), and it holds the `WebPage` but not the `WebEngine`. If the `WebEngine` becomes unreachable and is collected before the posted call runs, and WebKit's `Disposer` FX task drains the engine's `SelfDisposer` first, `WebPage.dispose()` destroys the native page, and the deferred `twkOpen` then dereferences a destroyed frame: `SIGSEGV` at `libjfxwebkit.so+0x1bb9bad` (`si_addr 0x18`), under `Java_com_sun_webkit_WebPage_twkOpen+0x211`. That is the exact signature of the PR #116 round-1 crash.
- **Where the runtime triggers it:** `ReactivePanel.destroy()` blanks the page with `load(null)` on the FX thread and then drops the WebView (8-panel-lifecycle.md). A page with a fetch in flight at that moment (the dev waiting page's `status` request, an HMR poll, any app page that polls or long-polls) gets a deferred open, and nothing references the engine any more. The crash needs a GC between that task and the deferred open, with the Disposer's FX task already queued ahead of the open. That is rare, but TAKX garbage-collects all the time and a crash takes the whole TAKX process down, so it is a runtime bug, not a harness one. The test only made it likelier: `DevServerReconnectFxTest` destroys the panel on the polling waiting page and then calls `System.gc()` in a loop until the WebView is gone.
- **Fix, in the runtime:** right after `load(null)`, `destroy()`'s FX task queues one more FX task that holds the WebView (`Reference.reachabilityFence(v)`). The FX queue is FIFO, so that task runs after the deferred open. Until then the engine can't be collected, so the page can't be disposed before the open has run. The other `load` calls (`DevServerWait`, `NavigationLock`) run while the panel still references its WebView, and their deferred opens are queued before `destroy()`'s task, so this one keep-alive covers them too. The EDT does nothing new and waits on nothing (`0000-write-contract-sync.md`). The WebView is still collected, one FX turn later.
- **The harness is left as it is.** Its `System.gc()` loop after `destroy()` is what a host does all the time. Hiding the race in the test would hide it in TAKX too.
- **CI keeps crash evidence:** the `runtime-compile` job uploads `**/hs_err_pid*.log` (and `replay_pid*.log`) as an artifact when any step fails. Test JVMs, and the child JVMs some tests start, write them to `runtime/`.

**Evidence:**
- **Deterministic reproduction.** `DestroyWhileLoadingTest` (dev build) runs a child JVM: a panel whose dev page leaves a fetch hanging. The test stalls the FX thread and queues `destroy()`. It then collects an object of its own with a `Disposer` record, so the Disposer's FX task is queued behind `destroy()`'s task and ahead of its deferred open, and holds that task until it has tried to collect the WebEngine. Without the fix the child JVM crashed 3 out of 3 times with the same frames and pc offset as the review's crash. With the fix the engine stays reachable and the child survives. A plain-OpenJFX version of the same harness (no takx-reactive code, a bare `WebEngine`) crashed the same way when the page had a fetch in flight, and didn't crash when the main resource was still loading (that open is also deferred, but WebKit survives it). With the same keep-alive it didn't crash.
- **Natural rate.** See the PR description for the stress counts (dev-build runtime suite, and `DevServerReconnectFxTest` alone, under xvfb, several JVMs in parallel). The race needs a GC to land inside a sub-millisecond window, so it is rare. The reviewer saw it once in about 5 runs. The hs_err files from the review and the reproduction were kept with the ticket's evidence.

**Context:** #119; PR #116 review round 1, finding 1; `77-dev-server-reconnect.md` (the waiting page polls `status`); `8-panel-lifecycle.md` (`destroy()` blanks the page and drops the WebView so a destroyed panel can't leak it).

**Options considered:**
- *Fix the harness only* (no GC loop, or wait before collecting). Rejected: the same ordering happens in TAKX whenever a GC lands after a destroy.
- *Cancel the load first* (`getLoadWorker().cancel()`), so `load(null)` isn't deferred. Rejected as the fix: whether WebKit reports "not loading" synchronously after a cancel, with subresources and page timers, isn't guaranteed, and a page script could start a new fetch before the open. The keep-alive is correct whatever WebKit's loading state is.
- *Don't blank the page on destroy* (skip `load(null)`). Rejected: blanking stops the page's scripts and timers on destroy, which 8-panel-lifecycle.md relies on. Any other `load` racing a destroy would still reach the bug.
- *Keep destroyed WebViews for a fixed time.* Rejected: arbitrary, and the FIFO keep-alive is exact.

**Consequences:**
- A destroyed panel's WebView lives one extra FX turn. Leak checks (`ReactiveRuntime.liveWebViews()`, the tests' GC loops) still see it collected.
- Anything added later that calls `WebEngine.load`/`loadContent` and then drops the engine in the same FX turn must keep it reachable the same way. `WebPage.load` (`loadContent`) defers through the same unchecked pattern.
- Until OpenJFX fixes this, an embedder can hit it with any WebView it drops while its page is loading. Ours only drops them in `destroy()`.

**Draft upstream report (OpenJFX; not posted, the owner decides).** Search JBS first. JDK-8164076 ("JVM crash when executing WebPage.twkOpen", 8u112) may be related. It wasn't checked whether it covers the deferred path.

> **Title:** Deferred `WebPage.open`/`load` can run `twkOpen`/`twkLoad` on a disposed page (SIGSEGV)
>
> **Version:** OpenJFX 21.0.5 (linux-x64), JDK 21.0.13 / 17.0.17.
>
> **Description:** `WebPage.open(frameID, url)` posts `twkOpen(frameID, url)` with `Invoker.postOnEventThread` when `twkIsLoading(frameID)` is true (it is while a `fetch` of the page is in flight). The posted lambda doesn't re-check `isDisposed` or `frames.contains(frameID)` and doesn't take the page lock. The lambda references the `WebPage`, not the `WebEngine`, so the engine can be collected while the open is pending. If `Disposer`'s FX task (already queued for another record) drains the engine's `SelfDisposer` before the posted open runs, `WebPage.dispose()` → `twkDestroyPage` runs first, and the posted `twkOpen` then crashes:
> ```
> SIGSEGV (0xb) ... si_addr: 0x0000000000000018
> C  [libjfxwebkit.so+0x1bb9bad]
> C  [libjfxwebkit.so+0x765831]  Java_com_sun_webkit_WebPage_twkOpen+0x211
> j  com.sun.webkit.WebPage.twkOpen(JLjava/lang/String;)V+0
> j  com.sun.webkit.WebPage.lambda$open$4(JLjava/lang/String;)V+3
> ```
> `WebPage.load(frameID, text, contentType)` (`loadContent`) defers `twkLoad` the same way.
>
> **Steps to reproduce:** load a page whose script starts a `fetch` that the server never answers. Stall the FX thread and queue a task that calls `engine.load(null)` and drops the last reference to the engine. Register a `com.sun.webkit.Disposer` record for a throwaway object and collect it, so the Disposer's FX task is queued behind that task. Let the Disposer task block in that record until the engine has been collected (`System.gc()` until a `WeakReference` to it clears), then release it. The JVM crashes in `twkOpen` every time. A standalone program is available.
>
> **Expected:** the deferred open is dropped when the page has been disposed.
>
> **Possible fix:** in the posted lambdas of `open` and `load`, take `lockPage()`, return if `isDisposed` or the frame is no longer in `frames`, then call `twkOpen`/`twkLoad`.
>
> **Workaround:** keep the `WebEngine` reachable until a task posted with `Platform.runLater` after the `load` call has run.

**Made by:** implementer agent, #119.
