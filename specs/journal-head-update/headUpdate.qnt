// One in-place update of an existing live event. -1 denotes an absent revision and -2 a
// non-integral stored number (1.5). Conflicts are external writes, not effects of this update.
module headUpdate {
  pure val maximum = 9223372036854775807
  pure def revision(r: int): int = if (r == -1) 0 else r

  var state: { phase: str, initial: int, stored: int, next: int, conflict: bool,
               initialHead: int, head: int, nextHead: int, hasEvent: bool,
               observed: int, prior: int, sent: List[int], sentHeads: List[int], journal: str, event: str }
  action scenario(r: int, race: bool, nextRevision: int, headNumber: int, nextHead: int, hasEvent: bool): bool =
    state' = { phase: "read", initial: r, stored: r, next: nextRevision, conflict: race,
               initialHead: headNumber, head: headNumber, nextHead: nextHead, hasEvent: hasEvent,
               observed: -1, prior: -1, sent: [], sentHeads: [], journal: "old2", event: "old2" }

  action start(r: int, race: bool, nextRevision: int): bool = scenario(r, race, nextRevision, 2, 2, true)
  action missing = start(-1, false, 0)
  action zero = start(0, false, 0)
  action lastAllowed = start(maximum - 1, false, 0)
  action atLimit = start(maximum, false, 0)
  action malformed = start(-2, false, 0)
  action retried = start(1, true, 3)
  action backwards = start(2, true, 1)
  action outside = scenario(maximum, false, 0, 2, 2, false)
  action headMovesBack = scenario(1, true, 4, 3, 2, true)
  action newHead = scenario(9, true, -1, 2, 3, true)
  action badReread = start(1, true, -2)
  action init = any { missing, zero, lastAllowed, atLimit, malformed, retried, backwards, outside, headMovesBack, newHead, badReread }

  action advance(mode: str): bool =
    if (state.phase == "read") {
      val r = if (state.stored == -2 and mode == "truncate") 1 else state.stored
      val backwardsHead = state.head < state.initialHead or
                          (state.head == state.initialHead and revision(r) < revision(state.prior))
      val bad = r < -1 or (state.sent.length() > 0 and backwardsHead)
      val phase = if (bad) "refused" else if (not(state.hasEvent)) "outside"
                  else if (r >= maximum and mode != "overflow") "refused" else "transact"
      state' = state.with("observed", r).with("phase", phase)
    } else if (state.phase == "transact") {
      val condition = if (mode == "stale" and state.sent.length() > 0) state.prior else state.observed
      val attempted = state.with("sent", state.sent.append(condition)).with("sentHeads",state.sentHeads.append(state.head))
      if (state.conflict and state.sent.length() == 0)
        state' = attempted.with("phase","external").with("prior", state.observed)
      else
        state' = attempted.with("phase","done").with("stored", revision(state.observed) + 1)
                          .with("journal","new2").with("event","new2")
    } else if (state.phase == "external") state' = state.with("stored",state.next).with("head",state.nextHead).with("phase","read")
    else state' = state
  action step = advance("checked")
  action truncate = advance("truncate")
  action overflow = advance("overflow")
  action stale = advance("stale")

  val safe = all {
    state.phase != "done" or all {
      state.journal == "new2", state.event == "new2",
      state.stored <= maximum, state.initial >= -1, state.hasEvent,
      state.sentHeads.nth(state.sentHeads.length() - 1) == state.head,
      state.sent.nth(state.sent.length() - 1) == (if (state.conflict) state.next else state.initial),
      state.stored == revision(if (state.conflict) state.next else state.initial) + 1
    },
    (state.phase != "refused" and state.phase != "outside") or all {
      state.journal == "old2", state.event == "old2",
      state.sent.length() == (if (state.conflict) 1 else 0),
      state.stored == (if (state.conflict) state.next else state.initial)
    }
  }
  val success = state.phase == "done"
  val refused = state.phase == "refused"
  val unsupported = state.phase == "outside"
}
