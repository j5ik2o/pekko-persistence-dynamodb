# Quint の採る前の確かめ（#1026 の journal の書き込み条件）

対象: [#1026](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1026) の設計（リポジトリの外の `design.md`。この節はその新しい節の写し）。仕様は `specs/journal-write-condition/` に置いた。(c) の行番号は、`Old` の行が main の `7e30ab5a`（対象のファイルは今の main の `fdd58a89` でも同じ）、新しい書き込みの行がこの枝の `95088ffd` のもの。

## 置いたものと結果

| ファイル | 中身 |
|---|---|
| `journalWrite.qnt` | 模型。設計 4 章の状態・遷移・不変条件と、ノードの版 |
| `journalWrite_test.qnt` | 設計 4.4 の決まった筋書き。109 本 |
| `ci-runs.txt` | CI の `quint` ジョブが流す run。pass 2 本、violation 12 本 |

`tools/quint-check-specs.sh` を、このディレクトリだけを写した `QUINT_SPECS_DIR` に流した結果（quint 0.32.0、seed 0x7）:

- typecheck 2 本、`quint test` 109 本すべて通過（7.4 秒）、`ci-runs.txt` の 14 行すべて期待どおり。合計 34 秒。
- 1 行目（全不変条件、1000 本 × 40 歩）は 4 秒で反例なし。最長の trace は 30 歩。
- 手元だけで、`safety` を 20000 本 × 60 歩（seed 0x1026）でも流し、反例は出なかった（63 秒）。

#1055 のレビューで直した模型の分は、筋書き 21〜24、版 `NoUndoTimedOut` と `UndoIgnoresDeleted`、不変条件 `softDeletedStays`、CI の 13・14 行目にあたる。3 回目のレビューで、`Old` の取り消しを main と同じく `deleted` を見ない形にし（筋書き `softDeleteBeforeUndo_Old`）、`wUnreadUndone` に `Unread` の行の取り消しを求めた（筋書き `unreadOnStartRow_NewOn`）。

ジョブの上限は 15 分で、今の key-migration の分が 4〜6 分なので、増えるのは 30 秒ほどになる。

## 模型の形

設計 4 章は `keyMigrationWriters.qnt` に足す形で書いていたが、依頼に合わせて別のディレクトリの独立したモジュールにした。キー移行は import せず、移行と索引の遅れは「復旧が読む最高番号が、索引が前に見せた値を返し得る」に置き換えた。

- 状態: 表 `table`（キー = 番号。行は id・番号・印・`deleted`）、索引が前に見せた最高番号 `idxHist`、DAX の query cache の値 `stuck`、ノードごとの版 `nodeVer`、ノードごとの実行中の呼び出し `active`、呼び出し `calls`（行ごとの結果 `out`、単位 `unitOf`、報告 `report`、故障を通ったか `faulty`、時間切れの行 `timedOut`、そのうち単位の終わりより後に届いた行 `landedAfter`、取り消しが最後まで動かなかったか `undoBroken`）、遅れて届く PutItem `late`。呼び出しには、確かめのための ghost として、取り消しで消した行 `undone`、soft delete で印を付けられた行 `softDeleted`、始めた時に実行中だった呼び出し `overlaps` も持たせた。
- ノードの実行中の呼び出し `active` を解くのは、その呼び出しの結果だけにした（`freedBy`）。`Old`・`NoSettle`・`CondOnly` では、報告した後の呼び出しにも結果が届く。#1055 のレビューの前は、その結果が同じノードの次の呼び出しの `active` を解き、同じノードで呼び出しが 2 つ並び得た。筋書き 21（`nextCall…Test`）が、3 か所それぞれで、直す前の模型で落ちることを確かめた。
- soft delete は、`softDeleteInPlace` に当たる動作を 1 つ入れた（`softDeleteInPlace(s)`）。p の生きた行を 1 つ選び、印を残したまま `deleted = true` にする。最高番号の読みは `deleted = true` の行も数えるので、索引は変えない。1 本の trace で 1 回までにした。回数を限らないと、trace の多くの行が `deleted = true` になり、生きた行を残す変異版（`NoUnreadUndo`）が 3000 本で見つからなくなった（seed 0x7 で最初の反例まで約 8500 本）。
- 止まったノード（`Crashed`）の呼び出しには、取り消しが動かない（`finishWith` の guard。`crashNoUndoAfterTest` が、guard を外すと落ちることを確かめた）。
- 印: 呼び出しごとに一意の番号（token）。W-T の `write-token` に当たる。最初からある行の印は 0。
- ノード: A と B の 2 つ。A が p@1 と p@2 を書いた後から始める。#1026 の 2026-11-28 の調べ（v1.0.60 と main の TCK と再現の報告、3 章）では、ActorSystem 2 つで e1〜e10 を書き、最高番号の読みを 10 から 9 に古くして、e10 が置き換わることを再現した。模型はそれを縮めたもので、B が古い最高番号 1 を読むのが、その再現に当たる。
- 版（設計 4.1）: `Old`（main と 1.4.0。取り消しは `deleted` を見ない）、`NewOff`（D-off で設定が無効）、`NewOn`（D-on。オーナーの答え）、変異版 `CondOnly`・`NoSettle`・`NoUnreadUndo`。ほかに、確かめのために 3 つ足した。`MarkBlind` は印を見ない版で、W-S を U* の行に当てた場合を表す。`RejectAll` は空のキーも拒む、わざと壊した条件。`SkipUndoOnLate` は、時間切れの行が 1 つでもあると取り消しを飛ばす版で、c71d06e5 の独立の読みが作った変異版 e を模型に入れたもの。#1055 のレビューで 2 つ足した。`NoUndoTimedOut` は、時間切れの行を取り消しの対象から外す版。`UndoIgnoresDeleted` は、取り消しの条件から `deleted = false` を外した版で、`279e9946` の時点の本番の `undoCondition`（`write-token = :t` だけ）に当たる。今の `undoCondition` は `deleted = false` も条件に持つ（(c)）。
- 結果: `Pending | Lost | Written | Rejected | AlreadyWritten | Taken | Unread | Failed`。`Taken` は SameEvent・OtherId・SameIdOtherSeq・Vanished をまとめたもの。`Lost` は、届いた PutItem の応答が失われ、送り直しを待つ状態。

不変条件（`safety` はこれらの論理積。CI では `--invariants` で 1 回の run にまとめた）:

| 名前 | 設計の性質 | 内容 |
|---|---|---|
| `noOverwrite` | I1 | 新しいイベントの PutItem が、キーにあった行を変えていない |
| `noLossAcked` | J1 (i)、`noLossW` の置き換え | 最初からある行と、成功を報告した呼び出しの行が、そのまま表にある（soft delete で `deleted` が真になるのは許す）。取り消しが他人の行を消さないこと（取り消しの範囲の上限）もここで見る |
| `rejectOnlyOnTaken` | I2 と `rejectOnlyOnTaken` | 拒否は、キーに同じイベントか別の id の行があるときだけ |
| `noLeftoverAfterFailedCall` | J1 (ii) | faulty でない呼び出しが失敗を報告した後、その印の生きた行（`deleted = false`）は表に無い（取り消しの範囲の下限）。faulty は呼び出し単位なので、時間切れの行が 1 つあると呼び出しのほかの行も見ない |
| `noLeftoverButLate` | J1 (ii) を行単位にしたもの、J1' の F_late | 取り消しが最後まで動いた失敗の呼び出し（F_undo・F_crash を通っていない）で、表に残るその印の生きた行は、時間切れになり、単位の終わり（取り消し）より後に届いた行だけ |
| `noPendingAfterFinish` | J1 (iii) | 報告した呼び出しに、結果の無い PutItem が無い |
| `noLaterNumberAfterReject` | F1 | faulty でない失敗の呼び出しで、最初に失敗した番号より上の行が残らない |
| `noDoubleAck` | P9 | 同じ番号が 2 回確定しない（最初からある行と成功の報告、または 2 つの成功の報告） |
| `softDeletedStays` | 取り消しの条件の `deleted = false` | soft delete で `deleted = true` になった呼び出しの行を、取り消しが消さない。NewOn だけの性質（NewOff は上書きの後に取り消すので破れる。Old は取り消しの条件に `deleted` が無いので、上書きが無くても破れる） |

`noLeftoverAfterFailedCall`・`noLeftoverButLate`・`noLaterNumberAfterReject` の 3 つが見るのは、生きた行だけにした。soft delete で `deleted = true` になった行は replay に出ず、残すのが正しい動き（`softDeletedStays`）だからだ。`deleted = true` で印のある行を作る動作は `softDeleteInPlace` だけなので、ほかの版の取り残しを見逃すことは無い（(a) の表で確かめた）。

## (a) 恒真でない

版ごとに、不変条件を 1 つずつ `--invariant` で流した（3000 本 × 40 歩、seed 0x7）。X は反例が出たもの、. は出なかったもの。

| 版 | noOverwrite | noLossAcked | rejectOnlyOnTaken | noLeftover… | noPending… | noLaterNumber… | noDoubleAck | noLeftoverButLate | softDeletedStays |
|---|---|---|---|---|---|---|---|---|---|
| NewOn | . | . | . | . | . | . | . | . | . |
| Old | X | X | . | X | X | X | X | X | X |
| NewOff | X | X | . | . | . | . | X | . | X |
| CondOnly | . | . | . | X | X | X | . | X | . |
| NoSettle | . | . | . | X | X | X | . | X | . |
| NoUnreadUndo | . | . | . | X | . | X | . | X | . |
| MarkBlind | . | X | . | . | . | . | X | . | . |
| RejectAll | . | . | X | . | . | . | . | . | . |
| SkipUndoOnLate | . | . | . | . | . | . | . | X | . |
| NoUndoTimedOut | . | . | . | . | . | . | . | X | . |
| UndoIgnoresDeleted | . | . | . | . | . | . | . | . | X |
| Old と NewOn の混在（片方が必ず Old） | X | X | . | X | X | X | X | X | X |

どの不変条件も、少なくとも 1 つの版で破れる。`noLeftoverButLate` は `noLeftoverAfterFailedCall` を含み、時間切れを含む呼び出しの残りの行も見る。`SkipUndoOnLate` と `NoUndoTimedOut` を捕まえるのは `noLeftoverButLate` だけだった。`NoUndoTimedOut` は、#1055 の前の `noLeftoverButLate`（残ってよい行を「時間切れの行」とした版）では、3000 本で反例が出なかった。今の形（単位の終わりより後に届いた行だけ）にして捕まえた。`UndoIgnoresDeleted` を捕まえるのは `softDeletedStays` だけだった。`Old` と `NewOff` も破る。seed 0x7 の最初の反例を開くと、どちらも soft delete 済みの行を `sameRowOrNone` の PutItem が生きた行で上書きし（`Old` は自分の送り直し、`NewOff` は別のノードの呼び出し）、その呼び出しの取り消しが消していた。`Old` は上書きが無くても破る。main の取り消しの条件は id・番号・`message` だけで（(c)）、soft delete は `message` を変えないので、取り消しの前に soft delete した自分の行も消す。#1055 の 3 回目のレビューの前は、模型の `Old` の取り消しが `deleted = false` を持ち、この経路を隠していた。今は `softDeleteBeforeUndoOldTest` が、上書きの無い筋書きで固定する。soft delete の動作と、`noLeftover…` を生きた行に絞った直しの後も、前の表の X はすべて X のまま残った。混在の行は、Old のノード 1 つで Old の行と同じものが破れることを示す。`softDeletedStays` も、`Old` の取り消しを直してから X になった（前は 20000 本でも反例が出なかった）。反例は上書きを通らない。B（Old）が q@4 に拒まれる 1 つの AtomicWrite で p@3 を書き、p@3 が soft delete された後、B の取り消しが p@3 を消す。変異版は、外した部分に当たる不変条件だけを破り、ほかの不変条件は守る（たとえば `MarkBlind` は上書きも取り残しもせず、確定の二重と、確定した行の消失だけを起こす）。`rejectOnlyOnTaken` を破るのは、わざと壊した `RejectAll` だけだった。模型ではキーと番号が同じなので、「同じ id・別の番号の行で拒む」（SameIdOtherSeq）の側は起きない。その側は PBT の P7b と Q4 に任せる（(d)）。

3 つの不変条件は、ほかの不変条件から導かれる。恒真ではないが、独立した守りでもない。

- `noLeftoverAfterFailedCall` は `noLeftoverButLate` に含まれる（時間切れの行が無ければ同じことを言う）。前の版の名前として残した。
- `noLaterNumberAfterReject` は、`noLeftoverAfterFailedCall` と前件が同じで、結論が弱い（失敗した呼び出しの行が 1 つも残らなければ、上の番号の行も残らない）。設計 4.4 の `partialCall` の名前に合わせて残した。
- `noDoubleAck` は、`noLossAcked` が成り立てば破れない（成功した呼び出しの行はどれも、その印でキーにある）。表でも、この 2 つの列は全部の行で一致する。P9 の名前として残した。

読み取れること:

- `CondOnly` は `noPendingAfterFinish` も破る。AtomicWrite ごとの書き込みは `Future.traverse` でまとめられ、最初に失敗した書き込みの時点で呼び出しが完了するため、ほかの AtomicWrite の PutItem が飛んだまま残る。scala-library 2.13.18 だけを使う短い Java で確かめた。1 つ目の Promise を完了させずに 2 つ目を失敗させると、`zipWith` も `Future.sequence` も、その時点で失敗として完了した。(a-3) は F1 だけでなく J1 (iii) にも要る。
- `NewOff` は `noLeftoverAfterFailedCall` を守るが、`noLossAcked` を破る。上書きした行が失敗の取り消しで消え、もとのイベントが失われる（設計 P15 (iv) のとおり）。

破れる理由は、決まった筋書きで症状まで固定した（下の表の「期待」）。たとえば `rejectAndFailedNoSettleTest` は、`noLeftoverAfterFailedCall` が破れることに加え、残るのが呼び出し 1 の p@3 であることと、`noOverwrite`・`noLossAcked`・`rejectOnlyOnTaken`・`noDoubleAck` は成り立つことを確かめる。(a-3b) が無いこと以外の理由では破れていない。

CI の violation の行（3〜14 行目）は、上の表から、版ごとに 1 つずつ選んだ。init が版ごとに違い、違反のある run は最初の違反で止まるので、1 行に 1 つの不変条件にした。

## (b) 遷移に届く

アクションごとに、実行されたことを記録する ghost の `fired` を置き、witness にした。不変条件の前件が実際に満たされたかも witness にした。1 行目の run（NewOn、1000 本 × 40 歩、seed 0x7）で、witness が見えた trace の数は次のとおり。

| witness | 本数 | witness | 本数 |
|---|---|---|---|
| wBeginCall | 761 | wFinishUndid | 119 |
| wBeginCallMany | 913 | wUndoFails | 113 |
| wWriteLanded | 794 | wCrashBeforeUndo | 961 |
| wWriteRejected | 702 | wCatchUp | 1000 |
| wWriteLandedButFailed | 353 | wExpireStuck | 513 |
| wWriteFailed | 559 | wStaleRefused | 324 |
| wWriteTimedOut | 555 | wUndidNonFaulty | 68 |
| wLateLand | 555 | wSucceededAfterResend | 37 |
| wLateLandAfterFinish | 106 | wUnreadUndone | 4 |
| wResponseLost | 353 | wConcurrentSameSeq | 196 |
| wRetryRejected | 176 | wSeenThenUndone | 20 |
| wLostGivesUp | 202 | wCallSucceeded | 388 |
| wClassifyTaken | 534 | wRefusedBySoftDeleted | 69 |
| wClassifyAlreadyWritten | 118 | wRefusedByOtherId | 251 |
| wClassifyFails | 357 | wTimedOutCallUndid | 38 |
| wFinishOk | 388 | wSoftDeleteInPlace | 1000 |
| wFinishFail | 79 | wUndoKeptSoftDeleted | 8 |
|  |  | wLeftoverLate | 9 |

前件の witness の意味:

- `wRefusedBySoftDeleted`、`wRefusedByOtherId`: 新しいイベントが、soft delete 済みの行（P1）と、別の id の行（I3、#1009）で拒まれた。
- `wStaleRefused`: 古い最高番号で書いた行が、最初からある行で拒まれた（2026-11-28 の再現を NewOn で動かした形）。
- `wUndidNonFaulty`: faulty でない呼び出しが、取り消しで行を消して失敗した。`noLeftoverAfterFailedCall` の前件。
- `wSucceededAfterResend`: `AlreadyWritten` の行を含む呼び出しが成功した（P10a）。
- `wUnreadUndone`: 失敗した呼び出しの取り消しが、その呼び出しの `Unread` の行を消した（RR1）。#1055 の 3 回目のレビューの前は、`Unread` の行を含む呼び出しが失敗しただけで成り立ち、最初からある行に拒まれて GetItem が失敗した呼び出し（取り消しは何も消さない）でも満たせた。その筋書き（`unreadOnStartRowNewOnTest`）で今は成り立たないこと、`lostResponseUnreadNewOnTest` で成り立つことを確かめた。1 行目では 1000 本中 4 本で、CI に載せる決まり（4 本以上）の下限にある。seed 0x1・0x2・0x3・0x1026 では 5〜10 本だった。
- `wConcurrentSameSeq`: 別のノードの 2 つの呼び出しが同時に実行中で（一方が始めた時に他方が実行中、ghost の `overlaps`）、同じ番号で、一方の行が `Written`、他方の PutItem がその行で拒まれて `Taken` になった（P9）。#1055 のレビューの前は、同時かどうかも番号の一致も見ていなかった。A が報告した後に B が古い番号で拒まれる筋書き（`sequentialSameSeqNewOnTest`）と、B の別の番号が q の行で拒まれる筋書き（`concurrentOtherSeqNewOnTest`）で、今は成り立たないことを確かめた。
- `wSeenThenUndone`: 後で取り消される行を、別のノードの復旧が見た（F_window、P9w）。守りではなく、起き得ることの記録。
- （模型の外。witness は無い）書き込み C の行を C の取り消しの前に `update`（UpdateItem で `message`・`ordering`・`tags` を書き換え、印は残す）が書き換えると、C の取り消しがその行を消す。F_window と同じ「決まる前の行にほかの誰かが手を出した」場合として受け入れる。C は失敗を報告するのでその行は保存されていないことになり、`update` した側の成功は無い行への更新になる。取り消しの `deleted = false` では防げない（P9u、#1055）。`JournalRowStoreSpec` の "the undo of a failed write deletes its new event that an update rewrote before the undo (recorded, accepted)" が記録する。
- `wTimedOutCallUndid`: 時間切れの行を含む失敗の呼び出しが、時間切れでない行を取り消した（ghost の `undone`）。`noLeftoverButLate` の前件。#1055 のレビューの前は、取り消しが時間切れの行そのものを消しただけでも成り立った（`lateOnlyRowNewOnTest`）。
- `wSoftDeleteInPlace`: soft delete が行をその場で書き換えた。`wUndoKeptSoftDeleted`: 取り消しが、soft delete で `deleted = true` になった自分の行を、消さずに残した。`softDeletedStays` の前件。
- `wLeftoverLate`: 時間切れの行を含む失敗の呼び出しの行が、表に残った（遅れて届いた行）。前は 1000 本中 5 本で CI に載せていなかった。#1055 の直しの後は 9 本になり、4 本以上の決まりに合うので載せた。`lateWithWrittenLandsNewOnTest` もこの状態に届く。

c71d06e5 の版との違い: 止まった呼び出しに取り消しが動かないよう guard を足したので、`wFinishFail`（501 → 89）、`wUndoFails`（592 → 106）、`wSeenThenUndone`（309 → 32）などが減った。安全性の結論は変わらない。

`retryWrite` の成功（`Old` と `NewOff` で自分の行を上書きして通る）は NewOn では起きないので、1 行目の witness に入れていない。`lostResponseRetryOldTest` が通ることで確かめた。`NewOff` の 2 行目でも、取り消しの witness を 3 つ確かめる（`wTimedOutCallUndid` は 1000 本中 38 本）。`wUnreadUndone` は外した。`sameRowOrNone` では p の PutItem を拒むのは q の行だけで、取り消しは q の行を消さないので、`NewOff` では成り立たない（前の 17 本は、取り消しの無い `Unread` だった）。

#1055 のレビューの直しで、`wTimedOutCallUndid`（54 → 38）と `wConcurrentSameSeq`（207 → 196）は条件を強めたので減った。soft delete の動作が 1 本に 1 回入るので、ほかの数もずれた。3 回目のレビューの直しで `wUnreadUndone` は 44 → 4 になった。ほかの witness の数は変わっていない（NewOn の遷移は変えていない）。

## (c) 本番のコードとの対応

`Old` の行は main の `7e30ab5a` の行に当てた（`DynamoDBJournal`、`JournalRowStore`、`WriteJournalDaoImpl`、2 つの driver は、今の main の `fdd58a89` でも同じ）。`NewOn` の行は、この枝の `95088ffd` の行に当てた。`settle` と `write-token` は ff6e9e3a と 61984a98 から入り、#1055 のレビューの直し（同期の例外、取り消しの `deleted = false`、印の列名の拒否、印の大きさ、抑えた原因）もこの枝に入っている。`NewOff`（D-off）は実装していない。オーナーの答えが D-on なので、`MarkBlind` と同じく採らない分岐の版にあたる。

| 模型 | 本番 | 注 |
|---|---|---|
| `beginCallAt` の最高番号の読み（`views`） | `95088ffd`: `DynamoDBJournal.asyncReadHighestSequenceNr` 287〜317 → `JournalAggregateStore.highestSequenceNr` 35〜48 → `JournalRowStore.highestSequenceNr` 130〜156（GSI を `limit 1`、逆順）。中身は `7e30ab5a` から変えていない | `idxHist` は GSI の遅れ、`stuck` は DAX の query cache。どちらもコードの外 |
| `active(n) == 0`（同じノードは前の呼び出しを待つ） | `95088ffd`: `DynamoDBJournal` の `writeInProgress` 100、219、299〜304、`WriteFinished` 221 と 333〜334 | 別のノードは待たない（F_window） |
| 呼び出しと単位（`unitOf`）、`OneAW` と `oneUnit` の版 | `95088ffd`: `asyncWriteMessages` 109〜230、`executeInParallel` 141〜177。直列化できた AtomicWrite の行をまとめて 1 回の `putMessages`（164〜165）に渡す。`serializeAll` 128 の `Future.traverse` は直列化だけをまとめる | 1 回の呼び出し = 1 単位（設計 (a-3)）。直列化の失敗はその AtomicWrite の `Failure` のまま（(d) の外したもの） |
| 呼び出しと単位（`PerRow`、`Old` と `CondOnly`） | `7e30ab5a`: `executeInParallel` 137〜164 の `Future.traverse` 153。AtomicWrite ごとに `putMessages` | |
| 単位の中の書き込み | `95088ffd`: `WriteJournalDaoImpl.putMessages` 192 → `putJournalRows` 195 → `V2JournalRowWriteDriver.multiPutJournalRowsFlow` 373〜376（1 行なら `singlePutJournalRowFlow` 363〜366）→ `JournalRowStore.write` 176〜190 → `writeRows` 293〜375。V1 も同じ `store.write` を通る（`V1JournalRowWriteDriver.singlePutJournalRowFlow` 98〜101、`multiPutJournalRowsFlow` 103〜106） | 1 単位 = 1 回の `writeRows`。`write` は、古いキーを持つ id の soft delete だけを `softDeleteInPlace` に分ける |
| `passes`（`Old`、`NewOff`） | `7e30ab5a`: `writeRows` 223 の `Some(sameRowOrNone(...))`、`sameRowOrNone` 347〜348 | `95088ffd` では、soft delete の書き直し（`deleted = true`）だけが `sameRowOrNone` 598〜599 を使う |
| `passes`（`NewOn` と変異版） | `95088ffd`: `writeCondition` 448〜449 の `Condition.AttributeNotExists(schema.partitionKey)`（設計 (a-1)） | |
| `writeLanded`（`Written` / `Rejected`） | `95088ffd`: `writeRows` 325〜343。`OperationResult.Written` は `RowOutcome.Written`、`ConditionRejected` は `RowOutcome.Rejected`（333〜334）。行の結果は `fold` 344 で全部集める | `7e30ab5a` では 219〜228。`ConditionRejected` は `Left`、それ以外は `expectWritten` 792〜796 |
| `writeLandedButFailed`、`writeFailed`、`lostGivesUp` | `95088ffd`: `writeRows` 341 の `recover` で `RowOutcome.Failed`。要求を作る時の失敗（`rowCodec.encode` など）も、送る前に 313〜323 で `Failed` にする。`run` 1047〜1054（`write-backoff` 無効なら adapter の失敗がそのまま、有効なら `RestartSource` が `maxRestarts` で失敗）。`adapter.run` の同期の例外も、`run` 1049 の factory の中の `Try` で 1 回の失敗になり、`writeFailed`（届いたかもしれないと見れば `writeLandedButFailed`）に当たる。分類では `classifyFails`、取り消しでは `undoFails` に当たる（#1055） | `Old`・`NoSettle` の即時の完了は、`7e30ab5a` の `flatMapMerge` 219 の失敗が `fold` 231 に届かないこと |
| `responseLost`、`retryWrite` | `run` 1047〜1054 の `RestartSource` と SDK の再試行（同じ `Operation` を送り直す）。印は `WriteEntry` を作る時（`writeRows` 297〜303）に 1 回だけ作るので、送り直しも同じ印を持つ | 設計 F_resend |
| `writeTimedOut`、`lateLand` | SDK の client 側の時間切れ（`api-call-timeout` など）。対応するコードの行は無い | 設計 F_late |
| `classify`、`classifyFails` | `95088ffd`: `writeRows` 346〜351 で `Rejected` の行ごとに `classifyRejected` 457〜484（強い整合性の GetItem）。自分の印の生きた行は `AlreadyWritten`、同じ id・番号のほかの行は `SameEvent`、別の id や行の無いキーは `KeyConflict`。読めなければ 484 の `recover` で `readFailure` を持つ `KeyConflict`（模型の `Unread`） | `7e30ab5a` の `conflict` 358〜366 は相手の id を読むだけだった |
| `finishUnit`（`Old`、`NoSettle`） | `7e30ab5a`: `writeRows` 231〜249（`fold` → `collectFirst` → `undoWrites` → `KeyConflict`）、`undoWrites` 259〜275 | `Old` の印は `message` のバイト列（条件 264〜271。id・番号・`message` を比べ、`deleted` は見ない）。模型の token はこれと同じく呼び出しごとに一意 |
| `finishUnit`（`NewOn` など） | `95088ffd`: `settle` 389〜432（設計 (a-3b) の S1〜S3。取り消しの対象は 422〜429 の `Written`・`AlreadyWritten`・`Failed`・`Unread` の生きた行）、`writeRows` 363〜371 で `undoWrites` 500〜514、条件付きの DeleteItem（`undoCondition` 522〜526、W-T は `write-token = :t AND deleted = false`）。取り消しの失敗は `addSuppressedDistinct` 438〜441 で書き込みの失敗に抑えて付ける | 取り消しの DeleteItem も値として全部集めるので、1 つの失敗がほかを止めない（J1 (iii)） |
| `undoRows` の `deleted = false` | `95088ffd`: `undoCondition` 522〜526 の 2 つ目の比較。`JournalRowStoreSpec` の "the undo of a failed write keeps its new event that a soft delete through the 1.3.0 key path rewrote in place" と、PutItem の経路の "… through the PutItem path rewrote"（P9s）が固定する | `279e9946` の `undoCondition`（`write-token = :t` だけ）は `UndoIgnoresDeleted` に当たった。`Old` も `deleted` を見ない（上の `finishUnit`（`Old`）の行） |
| `softDeleteInPlace` | `95088ffd`: `JournalRowStore.softDeleteInPlace` 198〜220（今のキーと古いキーへの UpdateItem `SET deleted = true`。条件は id と番号だけで、印は残る） | PutItem で書き直す経路（`deleteMessages` → `writeRows`、印が落ちる）は入れていない |
| `freedBy`（`active` を解く） | `DynamoDBJournal` の `writeInProgress`。呼び出しの Future の完了で次の書き込みに進む | 報告した後の呼び出しに届く結果は、次の呼び出しを終わらせない |
| `afterFinish`（最初に失敗した単位で呼び出しが失敗） | `Old`: `7e30ab5a` の `Future.traverse` 153。`NewOn`: 単位が 1 つなので、その単位の結果が呼び出しの結果 | 動きは Java で確かめた（(a)） |
| `undoFails`、`crashBeforeUndo` | 取り消しの DeleteItem の最終的な失敗（`undoWrites` 509〜512 の `recover`）、ノードの停止 | 設計 F_undo、F_crash。`undoFails` は全部か無しかで、一部の DeleteItem だけが失敗する場合は PBT の P8c に任せる |
| 行 `Row` と印 `token` | `JournalRow` と `JournalRowCodec.encode` 39〜51。印は `columns-def.write-token-column-name`（既定 `write-token`）の 16 バイトで、`newWriteToken` 248〜254 が `WriteEntry` 226 ごとに作る。soft delete の書き直しには付けない | 本番の印は行ごとに一意で、模型は呼び出しごとに一意。どちらも、ほかの呼び出しの行と同じ印にならないことだけを使う。`JournalSchema.requireWriteTokenOfItsOwn` 137〜163 が、ほかの列と同じ名前と空の名前を拒む |
| `MarkBlind` | W-S（(a-4-S')）で U* の行。採らない分岐 | 変異版 |
| `NewOff` | D-off。採らない分岐 | 実装していない |
| `CondOnly`、`NoSettle`、`NoUnreadUndo`、`RejectAll`、`SkipUndoOnLate`、`NoUndoTimedOut`、`UndoIgnoresDeleted` | 実在しない（`UndoIgnoresDeleted` は `279e9946` の時点の本番） | 証拠のための版 |

## (d) 模型の範囲

入れたもの:

- 1 つの persistence id p と、p@4 のキーにある別の id q の行（#1009）。番号は 1〜5。
- 最初の表は 3 通り: p@1 と p@2、p@2 が soft delete 済み、q の行を足したもの。索引は追いついているか、p@1 までしか見せない。DAX の cache はあるか無いか。
- ノード 2 つ、呼び出しは全部で 3 回まで、1 回の呼び出しは 1〜3 行、`PerRow` と `OneAW`。
- 故障: F_put（`writeFailed`、`writeLandedButFailed`、`lostGivesUp`）、F_resend（`responseLost` と `retryWrite`）、F_get（`classifyFails`）、F_undo、F_crash、F_late（単位の終わりの前に届くものと後に届くもの）、F_window（2 つのノードの並行）。
- 行をその場で書き換える soft delete（`softDeleteInPlace`、印を残して `deleted = true`）。取り消しより前に書き換えた行は、取り消しの条件の `deleted = false` で外れ、消されずに残る。`Old` と `UndoIgnoresDeleted` では消える。模型の外では、PBT の P9s が、この経路と PutItem の経路の両方で同じことを `JournalRowStoreSpec` に固定している（(c) の `undoRows` の行）。

外したものと理由:

- JournalHead が有効の経路（`executeSequentially`、`putJournalRowsWithHeadFlow`）。設計で変えない（P13）。
- soft delete の PutItem での書き直し（`deleteMessages` → `writeRows`）。項目を印の無い `deleted = true` の行で置き換えるので、取り消しの条件に合わず、その場の書き換えと同じく行が残る。PBT の P5b と、P9s の PutItem の経路（"the undo of a failed write keeps its new event that a soft delete through the PutItem path rewrote"）に任せた。
- hard delete、古いキー（集合 L、P12）、キー移行のツール。`keyMigrationWriters.qnt` が扱う。`noDuplicateW` と `copiesBound` は古いキーが無いと起きないので置いていない。
- resolver の単射。キー = 番号と置いた（P7b で確かめる）。そのため SameIdOtherSeq は起きない。
- 直列化の失敗（Pekko の reject）、400 KB 超え、`queue-enable`、`batchWriteLimit` の並行度。成否と表の結果を変えない。
- 例外の種類と優先順位（S3）。純粋な関数の PBT に任せた。
- W-S の判定そのもの。印は呼び出しごとに一意とし、U* は `MarkBlind` で表した。
- circuit breaker の `call-timeout`。別のノードの復旧の入口としては、2 つのノードの並行で表した。同じノードの待ちが時間を超える `ReplayMessagesFailure` は入れていない。
- replay の読み落とし（設計 1.4 の範囲外）。

設計 4.3 の性質で、名前を変えたものと置かなかったもの:

- `noLossW` は `noLossAcked` にした。移行の模型から離したので、「最初からある行と成功を報告した行」で書き直した。
- `leftoverIsOwn`（J1'）は別の不変条件にしなかった。J1' は故障の種類ごとに、次の形で確かめる。
  - 前からあった行が変わらないこと: faulty の呼び出しを除かずに成り立つ `noOverwrite` と `noLossAcked`。
  - F_late だけのとき、残るのは時間切れの行だけ: `noLeftoverButLate`。c71d06e5 では、faulty を呼び出し単位で除いていたので、これを確かめていなかった。変異版 e（`SkipUndoOnLate`）は、その版の 3 つの確かめ（1000 本、20000 本、筋書き 72 本）をすべて通り抜けた。今は `noLeftoverButLate` と `lateWithWritten…Test` が捕まえる。
  - F_undo のとき、残るのは DeleteItem が最終的に失敗した行だけ: 模型の `undoFails` は全部か無しかなので、模型では確かめていない。PBT の P8c に任せる。
  - F_crash のとき、すべての行が残り得る: `crashNewOnTest` と `crashNoUndoAfterTest`。
- 進行の `quint verify` は使わなかった。witness の `wCallSucceeded` と `nextNumberNewOnTest` で代えた。

検査の大きさ: CI は 1000 本 × 40 歩。呼び出しが 3 回で尽きると動ける遷移が無くなるので、trace は最長でも 33 歩ほどで終わる。これは模型の終わりで、行き詰まりではない。`quint run` は標本の検査なので、反例が無いことは「見た標本の中に無かった」という意味にとどまる。

quint の気になる動き: quint 0.32.0 の Rust の評価器で、`to()` で作った集合を要素に持つ集合が、同じ中身のリテラルの集合を `contains` しなかった（`==` も偽、`exists(x => x == u)` は真）。`to()` を通さずにリテラルを渡した比較は真だった。原因は調べていない。単位を集合ではなく番号で持つことで避けた。

## quint-modeling の見直しの手順（review.md）の結果

構造:

- 動作は guard と代入だけか: warn。`writeLanded` と `retryWrite` は、条件の成否で 2 つに分かれる `if` を中に持つ。拒否も同じ PutItem の結果なので 1 つの動作にまとめた。分ける場合は、`passes` を guard にした 2 つの動作になる。
- 文字列でなく列挙か: warn。版・結果・報告は sum type にした。ghost の `fired` は動作の名前を文字列で持つ（witness の記録。`softDeleteInPlace` を 1 本に 1 回に限る guard にも使う）。
- 状態をまとめているか: pass。呼び出しは `Call` の record、ノードごとの値は map にした。
- 動作ごとの witness: pass。CI の 1 行目に載せた 35 個すべてが、1000 本中 4 本以上で見えた（いちばん少ないのは `wUnreadUndone` の 4 本）。`retryWrite` の成功だけは NewOn で起きないので、筋書きで確かめた。
- 抽象の高さ: pass。キーは番号、印は呼び出しの番号にした。直列化や再試行の配管は入れていない。
- 恒真でない不変条件: pass。(a) の表のとおり、どれも少なくとも 1 つの版で破れる。

実行時:

- init がすべての変数を決めるか: pass（`initWith` が 15 個すべてに値を入れる。#1055 で足した ghost は呼び出しの record の中にあり、変数は増やしていない）。
- 各動作がすべての変数を決めるか: pass（typecheck と run が通り、決め忘れは run の失敗になる）。
- `step` があり、すべての動作を含むか: pass。
- init で不変条件が成り立つか: pass。
- 動作の後に反例が出ないか: NewOn では、1000 本 × 40 歩と 20000 本 × 60 歩で反例なし。

## 筋書きと red の対応

設計 4.4 の表に沿って置いた。列が最後まで動いたことを `…RunsVTest` で、性質を `…VTest` で確かめる。

| 筋書き | 版 | 期待 | 示すこと |
|---|---|---|---|
| staleRead | NewOn | `safety`、表は最初のまま | 2026-11-28 の再現で、p@2 が拒まれ、A のイベントが残る |
| staleRead | Old、NewOff | `noOverwrite` と `noLossAcked` が破れ、p@2 が B の行になる | (a-1) が要る |
| partialCall | NewOn / Old / CondOnly | 表は最初のまま / 上書き / p@3 が残る | (a-1) と (a-3) が要る |
| rejectAndFailed | NewOn / NoSettle | 表は最初のまま / p@3 が残る（ほかの不変条件は成り立つ） | (a-3b) が要る |
| landedButFailed | NewOn、NewOff / NoSettle | 表は最初のまま / p@3 と p@4 が残る | (a-3b) が要る |
| landedButFailedLate | NoSettle | 完了の時点で p@3 が `Pending`、後から届いて残る | J1 (iii) |
| landedButFailedOneAW | Old | p@3 と p@4 が残る | main の 1 回の `writeRows` の中でも (a-3b) が要る |
| lostResponseUnread | NewOn / NoUnreadUndo | 取り消しが p@3 と p@4 を消し、表は最初のまま（`wUnreadUndone`） / p@3 が残る | `Unread` の取り消しが要る |
| unreadOnStartRow | NewOn | 最初からある p@2 に拒まれて `Unread` になっても、取り消しは何も消さず、`wUnreadUndone` は成り立たない | witness が `Unread` の行の取り消しを見ること |
| markBlind、markBlindUndo | MarkBlind | 二重の確定 / 最初からある p@2 を取り消しで消す | W-T が要る |
| concurrent | NewOn / Old | 一方だけが成功 / 両方が成功 | P9 |
| mixedNodes | Old と NewOn | B（Old）が上書き | ローリングアップグレードの注意 |
| stuckView | NewOn / Old | cache の間は 2 回とも失敗、期限の後に p@3 が成功 / 上書き | DAX |
| rejectAll | RejectAll | `rejectOnlyOnTaken` が破れる | 不変条件が恒真でない |
| softDeleted | NewOn、MarkBlind / Old | 拒まれ、soft delete 済みの行が残る / 生きたイベントで上書き | P1 |
| window | NewOn | `safety` が成り立ち、p@3 が消えて B の p@4 が残る | F_window の記録 |
| lateWithWritten | NewOn / SkipUndoOnLate | p@3 が消え、`lateLand` の後は時間切れの p@4 だけが残る / p@3 が残る（`noLeftoverAfterFailedCall` は見逃す） | J1 (ii) を行単位で見る |
| lateBeforeFinish | NewOn / NoUndoTimedOut | 単位の終わりの前に届いた p@4 も、取り消しで p@3 と一緒に消える / p@4 が残る（#1055 の前の `noLeftoverButLate` は見逃した） | 時間切れの行も取り消しに入れる |
| lateOnlyRow | NewOn | 1 行の呼び出しで、時間切れの行が届いてから取り消しで消える。`wTimedOutCallUndid` は成り立たない | witness がほかの行の取り消しを見ること |
| nextCallPut、nextCallTimedOut / nextCallFinish | NoSettle / CondOnly | 報告した呼び出し 1 に後から結果が届いても、ノード A の呼び出し 2 は実行中のまま。A は 3 つ目を始められない | `active` を解くのは自分の結果だけ |
| sequentialSameSeq、concurrentOtherSeq | NewOn | `wConcurrentSameSeq` が成り立たない（同時でない / 番号が違う） | witness が同時と番号の一致を見ること |
| softDeleteBeforeUndo | NewOn / UndoIgnoresDeleted、Old | 取り消しの前に soft delete した p@3 が `deleted = true` で残る / 消える（ほかの不変条件は成り立つ。Old は q@4 に拒まれる 1 つの AtomicWrite） | 取り消しの条件の `deleted = false` が要る。main にも無い |
| softDeleteStart | NewOn | 最初からある p@2 を soft delete しても `safety` が成り立つ | `noLossAcked` の緩め方が `deleted` だけ |
| crashNoUndoAfter | NewOn | 止まった呼び出しに `finishUnit` が動かない | F_crash の後に取り消しは無い |
| lostResponseRetry、failedOnly、lateLand、nextNumber、otherId、undoFails、crash | NewOn（lostResponseRetry は Old も） | `safety` と残る行 | 回帰 |

テストの担当に渡す red の一覧（ブランチ `ppd-1026-red-tests` の `0efd97dd` にある分類と soft delete のテストは除く。あのコミットは settle と失敗した要求の取り消しを範囲外としている）:

1. staleRead（ActorSystem 2 つ）: 最高番号の読みだけを古くする wrapper（`journal-row-driver-wrapper-class-name`）で、B が p@2 を書き直す。期待は `DuplicateJournalEventsException` で、行は A のまま。main は成功して上書きする（2026-11-28 の再現）。
2. partialCall: 1 回の `WriteMessages` に AtomicWrite を 2 つ入れ、先が既存の番号、後が空いたキー。期待は呼び出しの失敗と、後の行が残らないこと。main は先を上書きして成功する。(a-1) だけを入れた段階でも、後の行が残るので赤のまま（`CondOnly`）。
3. rejectAndFailed: `JournalRowStore.write` に、拒まれる行、書ける行、条件以外で失敗する行を 1 つずつ。期待は失敗と、表が呼び出しの前と同じこと。main は上書きし、書けた行も残す。(a-1) と (a-3) を入れても、(a-3b) が無ければ赤（`NoSettle`）。
4. landedButFailed: 空いたキーに 2 行。2 行目は届いたのに失敗を返す。期待は失敗と、2 行とも消えること。main でも赤（`landedButFailedOneAWOldTest`）。D によらない。
5. landedButFailedLate: 2 行目が先に失敗を返したとき、1 行目の PutItem の結果を待ってから Future が完了すること。偽の adapter で 1 行目の応答を止めて確かめる。main は先に完了し、後から届いた 1 行目が残る。
6. lostResponseUnread: 1 行目の応答を失い、送り直しが自分の行で拒まれ、GetItem も失敗する。2 行目は書ける。期待は失敗と、2 行とも消えること。main は送り直しが上書きで通り、成功する。`Unread` を取り消さない実装なら赤（`NoUnreadUndo`）。
7. concurrent: 2 つの writer が同じ番号を書く。期待は一方だけが成功し、他方の行が残らないこと。main は両方が成功する。
8. markBlind（W-T）: writerUuid を含まない直列化と固定した `ordering` で、もとからある行と同じバイト列を書く。期待は `DuplicateJournalEventsException` で、もとの行が残ること。`0efd97dd` の 2 つ目の性質は W-S と W-T の両方で成り立つ部分だけを見ているので、W-T に決まった分をここで足す。
9. stuckView（DAX、1 と合わせてもよい）: 古い最高番号を返し続ける wrapper で、復旧のたびに失敗し表が変わらないこと。main は上書きする。

10. lateWithWritten（P8c）: 同じ呼び出しに、書ける行と、client 側で時間切れになる行を入れる。期待は、書けた行が取り消しで消え、遅れて届いた時間切れの行だけが残ること。時間切れのときに取り消しを飛ばす実装で赤（`SkipUndoOnLate`）。
11. undo の一部の失敗（P8c）: 取り消しの DeleteItem の一部だけを最終的に失敗させる。期待は、残るのが DeleteItem の失敗した行だけで、ほかの行は消えること。模型の `undoFails` は全部か無しかなので、PBT で確かめる。
12. 正当な再送を成功と数える（I4、P10a）: Quint では筋書き 1 本（`lostResponseRetryNewOnTest`）だけ。`0efd97dd` には固定例 2 つ（"count as written when the write backoff sends it again" ほか）と、応答の喪失を混ぜる性質がある。足すのは、その性質が P10a（再送の結果が返る）と P10b（再送が尽きる）を分けて期待を書いているかを読んで、無ければその分。
13. lateBeforeFinish（P8c、#1055）: 時間切れの行の PutItem が、呼び出しの取り消しより前に表に届く。期待は、取り消しがその行も消すこと。時間切れの行を取り消しから外す実装で赤（`NoUndoTimedOut`）。
14. softDeleteBeforeUndo（#1055）: 書き込みの行を、取り消しの前に古いキーの経路の soft delete がその場で `deleted = true` に書き換える。期待は、その行が残ること。`279e9946` の `JournalRowStoreSpec` の "the undo of a failed write keeps its new event that a soft delete through the 1.3.0 key path rewrote in place" が固定している（`UndoIgnoresDeleted`）。

red に入れないもの: lostResponseRetry、failedOnly、lateLand、nextNumber、otherId、undoFails、crash（回帰）、window（記録）、mixedNodes（ローリングアップグレードは 1 つのビルドで試せないので、文書の注意だけ）。
