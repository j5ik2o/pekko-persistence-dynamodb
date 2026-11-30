module lowerDelete_test {
  import lowerDelete(EXPAND=true, STOP_ON_LOSS=true).* from "./lowerDelete"
  run omittedLiveTest = start(live(1),true).then(highest).then(lower(false)).then(lower(false)).then(lower(false))
    .expect(assert(s.phase=="done" and safe and s.rows.get(0)==absent and s.rows.get(1)==absent))
  run retainedSoftTest = start({...live(1),kind:"soft",attrs:99},true).then(highest).then(lower(false)).then(lower(false)).then(lower(false))
    .expect(assert(safe and s.rows.get(1)=={...live(1),kind:"soft",attrs:99}))
  run initialAbsenceTest = start(absent,true).then(highest).then(lower(false)).then(lower(false)).then(lower(false))
    .expect(assert(safe and s.phase=="done" and s.rows.get(1)==absent))
  run mismatchStopsTest = start({...live(1),seq:99},true).then(highest).then(lower(false)).then(lower(false))
    .expect(assert(safe and s.phase=="failed" and s.rows.get(1)=={...live(1),seq:99} and s.rows.get(2)==live(2)))
  run replyLostTest = start(absent,true).then(highest).then(lower(true))
    .expect(assert(safe and s.phase=="failed" and s.sends==List(0) and s.rows.get(0)==absent and s.rows.get(2)==live(2)))
    .then(retryPage(false)).then(highest).then(lower(false))
    .expect(assert(safe and s.phase=="done" and s.sends==List(2) and not(s.lost) and s.rows.get(2)==absent))
  run unobservedTest = start(live(1),false).then(highest).then(lower(false))
    .expect(assert(safe and s.phase=="done" and s.rows.get(0)==live(0) and s.rows.get(1)==live(1)))
}
