// Two physical copies of observed sequence 5, the following observed sequence 6
// and an unobserved sequence 7. Index omission hides only the copy under key 1.
module lowerDelete {
  const EXPAND: bool
  const STOP_ON_LOSS: bool
  type Row = { owner: int, seq: int, kind: str, payload: List[int], attrs: int }
  pure def nr(k: int): int = if (k < 2) 5 else if (k == 2) 6 else 7
  pure def live(k: int): Row = {owner: 1, seq: nr(k), kind: "live", payload: List(4, k), attrs: 81 + k}
  pure val absent: Row = { owner: 0, seq: 0, kind: "absent", payload: List(), attrs: 0 }
  pure def removable(r: Row, k: int): bool = r.owner == 1 and r.seq == nr(k) and
    ((r.kind == "live" and r.payload.length() > 0) or (r.kind == "tomb" and r.payload == List()))
  pure def retained(r: Row, k: int): bool = r.owner == 1 and r.seq == nr(k) and r.kind == "soft" and r.payload.length() > 0
  type State = { rows: int -> Row, seen5: bool, keys: List[int], pos: int, phase: str,
                 sends: List[int], lost: bool, confirmed: bool }
  var s: State
  action start(legacy: Row, seen: bool): bool = {
    val rows = Set(0,1,2,3).mapBy(k => if (k == 1) legacy else live(k))
    s' = {rows: rows, seen5: seen, keys: List(), pos: 0, phase: "highest",
          sends: List(), lost: false, confirmed: false}
  }
  action init = {
    nondet legacy = Set(absent, live(1), {...live(1), kind:"soft"}, {...live(1), kind:"tomb", payload:List()},
      {...live(1), owner:2}, {...live(1), seq:99}, {...live(1), kind:"malformed"}).oneOf()
    nondet seen = Set(true,false).oneOf()
    start(legacy, seen)
  }
  action highest = all {
    s.phase == "highest",
    s' = {...s, phase:"lower", confirmed:true, pos:0,
          keys:if (not(s.seen5)) List(2) else if (EXPAND) List(0,1,2) else List(0,2)}
  }
  action lower(drop: bool): bool = all {
    s.phase == "lower",
    val k = s.keys.nth(s.pos)
    val row = s.rows.get(k)
    val applied = removable(row,k)
    val valid = applied or row == absent or retained(row,k)
    val lost = applied and drop
    val retry = lost and not(STOP_ON_LOSS)
    val sent = s.sends.append(k)
    s' = {...s, rows:if (applied) s.rows.set(k,absent) else s.rows,
          sends:if (retry) sent.append(k) else sent, lost:s.lost or lost,
          pos:s.pos + 1,
          phase:if (not(valid) or (lost and STOP_ON_LOSS)) "failed"
                else if (s.pos+1 == s.keys.length()) "done" else "lower"}
  }
  action retryPage(seen: bool): bool = all {
    s.phase == "failed", s.lost,
    // An explicit new request captures a fresh page. Seq 5 may have disappeared.
    s' = {...s, phase:"highest", seen5:seen, keys:List(), pos:0, sends:List(), lost:false, confirmed:false}
  }
  action explicitRetry = {
    nondet seen = Set(true,false).oneOf()
    retryPage(seen)
  }
  action step = any {highest, lower(false), lower(true), explicitRetry, s' = s}
  val noLiveCopyAfterSuccess = s.phase == "done" and s.seen5 implies
    Set(0,1).forall(k => not(removable(s.rows.get(k),k)))
  val noHiddenLoss = s.lost implies s.phase == "failed"
  val scopeAndOrder = (s.sends.length() > 0 implies s.confirmed) and s.rows.get(3) == live(3)
  val safe = noLiveCopyAfterSuccess and noHiddenLoss and scopeAndOrder
}
module knownLower { import lowerDelete(EXPAND=true,STOP_ON_LOSS=true).* }
module indexedLowerOnly { import lowerDelete(EXPAND=false,STOP_ON_LOSS=true).* }
module maskedLowerLoss { import lowerDelete(EXPAND=true,STOP_ON_LOSS=false).* }
