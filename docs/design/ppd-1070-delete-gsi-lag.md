# PPD #1070 修正設計：`deleteMessages` の GSI 結果整合ラグによる消し残し防止

- 対象 Issue: [j5ik2o/pekko-persistence-dynamodb#1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070)
- 対象バージョン系: `2.0.x`（MiMa ベースライン `2.0.0`、保存データ互換維持）
- 対応 Quint 仕様: [specs/delete-gsi-lag/delete_gsi_lag.qnt](../../specs/delete-gsi-lag/delete_gsi_lag.qnt)

## 1. 背景と根本原因

`DynamoDBJournal.asyncDeleteMessagesTo(persistenceId, toSequenceNr)` は `WriteJournalDaoImpl.deleteMessages` を経由し、削除対象行の集合を `GetJournalRowsIndex`（DynamoDB GSI）への `Query` 結果のみで決めている。

- Soft delete 経路（`soft-delete = true`、`WriteJournalDaoImpl.scala:250-257`）: `journalRowDriver.getJournalRows(persistenceId, toSequenceNr, deleted = false)` で読めた行だけを `deleted = true` で書き戻す。
- Hard delete 経路（`soft-delete = false`、`WriteJournalDaoImpl.scala:221-249`）: `HardDeleteTombstone.getJournalRowsWithKeys(persistenceId, toSequenceNr)` で読めた行だけから `highest` と下位行を決め、tombstone 保持と下位削除を行う。
- Legacy hard delete 経路（カスタムドライバまたはラッパー構成、`WriteJournalDaoImpl.scala:258-266`）: `getJournalRows(..., deleted = false)` の結果だけを `deleteBy` へ渡す。

DynamoDB の GSI は結果整合であり、`ConsistentRead = true` を指定できない。直前にベーステーブルへ書き込まれた行が GSI へまだ反映されていない場合、以下の不具合が発生する。

1. **Shape A（末尾ラグ）**: `1..5` が書かれ GSI に `1..3` しか見えない状態で `deleteMessages(pid, 5)` または `deleteMessages(pid, Long.MaxValue)` を呼ぶと、`4..5` が `Live` のまま残るにもかかわらず `DeleteMessagesSuccess` を返す。Hard delete ではさらに `3` を最大番号と誤認して tombstone を置き、`4..5` を残す。
2. **Shape B（中間穴ラグ）**: GSI に `1, 2, 3, 5` が見え `4` だけが遅れていると、`4` が `Live` のまま残り、削除済み行 `5` の下に未削除行 `4` が存在する状態を作る（`docs/known-gaps.md` の PR #1069 記載の前提条件そのもの）。
3. **全遅延（空 GSI）**: 書き込み直後で GSI が 0 件を返すと、何も消さずに `0L`（`DeleteMessagesSuccess`）を返す。

## 2. 変更内容

`deleteMessages` を **2 フェーズ（Phase 1: 読み取り専用 Discovery → Phase 2: 削除実行 Execute）** に分離し、GSI 結果に対してベーステーブルの強い整合読み取り（`ConsistentRead = true` の `GetItem`）で欠落・遅延行を補完する。GSI の追いつきを待つポーリングやスリープは行わない（ベーステーブルから直接行・物理キーを取得して即座に削除できるため）。

### 2.1 新規内部ケイパビリティ（`journal-base` / `journal-v1` / `journal-v2`）

公開トレイト（`JournalRowReadDriver` / `JournalRowWriteDriver`）には一切メソッドを追加せず、`StrongRowReads`・`HardDeleteTombstone` と同じ `private[dynamodb]` ケイパビリティ方式を採る。

- 新規 `private[dynamodb]` 型（`journal/journal-base/.../journal/dao/DeleteStrongRowReads.scala`）:
  - `DeleteStrongRowResult`:
    - `Absent`: 当該番号について現在キー・レガシーキーのいずれにも同一 `(persistenceId, sequenceNumber)` の行が存在しない（他 ID の行のみの場合を含む）。
    - `Present(rows: Vector[(JournalRow, RowKey)])`: 1 つ以上のキーに当該イベント行が存在する（現在キーとレガシーキーの双方にコピーがある場合は両方を返す）。
    - `Unknown(cause: Option[Throwable])`: 強い読み取りが例外・スロットリング・分類不能アイテムで確定できなかった。**複数キーのうち片方でも `Unknown` なら全体の結果を `Unknown` とする**（もう片方のコピーを見落とさないため）。
  - `DeleteStrongRowReads`:
    - `readRowForDeleteStrongly(persistenceId: PersistenceId, sequenceNumber: SequenceNumber): Source[DeleteStrongRowResult, NotUsed]`
    - `highestSequenceNrUpTo(persistenceId: PersistenceId, toSequenceNr: SequenceNumber): Source[Option[Long], NotUsed]`（GSI `sequence-nr <= toSequenceNr`, `deleted = None`, `limit = 1`, `scanForward = false` の 1 RCU クエリ）
    - `getDeletedSequenceNumbersInRange(persistenceId: PersistenceId, fromSequenceNr: SequenceNumber, toSequenceNr: SequenceNumber): Source[Set[Long], NotUsed]`（Soft delete で `[gsiMin, gsiMax]` に中間穴があるときだけ GSI 上で既に `deleted = true` になっている番号を取得し、強い読み取り予算の枯渇を防ぐ）
- `DeleteStrongRowReads` を新設し、既存の `StrongRowReads.readRowStrongly` を再利用しない理由: `StrongRowReads.readRowStrongly` は `deleted = true` の行を `Absent` に潰す（リプレイ用途では未削除行の有無だけ分かればよいため）。削除用途では body 付き `Soft` 行・空 `Tombstone`・`Absent` を厳密に区別する必要があり、特に Hard delete で body 付き `Soft` 行を `Absent` と混同すると PR #1077 の H8（soft 行保護）に違反するため、`Present(rows)` としてデコード済み `JournalRow` と物理 `RowKey` を返す専用メソッドとする。
- `JournalRowStore`（`final class`）に `private[dynamodb]` メソッドとして上記 2 操作を実装する。
- `V1JournalRowWriteDriver` および `V2JournalRowWriteDriver`（いずれも `final class`、DAX 構成を含む）が `DeleteStrongRowReads` をミックスインし、`store` へ委譲する。

### 2.2 Phase 1: Discovery アルゴリズム（`DeleteDiscovery` 純粋計画 + 実行器）

`toSequenceNr <= 0` の場合は即座に `0L` を返す。`toSequenceNr >= 1` かつ `DeleteStrongRowReads` ケイパビリティが利用可能な場合、以下を実行する。

1. **GSI 取得**:
   - Soft delete: `getJournalRows(pid, toSequenceNr, deleted = false)` に加え、`highestSequenceNrUpTo(pid, toSequenceNr)` で `gsiHighestAny`（削除済み・tombstone を含む GSI 上の最大番号、無ければ `0`）を取得する。`gsiMax = max(gsiLiveMax, gsiHighestAny)`、`gsiMin = gsiLiveRows.nonEmpty ? gsiLiveMin : gsiMax`。
   - Hard delete（`HardDeleteTombstone` 有効時）: 既存の `getJournalRowsWithKeys(pid, toSequenceNr)`（`deleted = None`）1 回から `gsiObserved`、`gsiMin`、`gsiMax` をそのまま得る（追加 GSI クエリ 0 回）。
2. **`JournalHead` 強い上限取得（`head.enabled = true` 時のみ）**:
   - `headSequenceNr(pid)`（`ConsistentRead = true`）を実行し `headSeq` を得る。読み取り失敗時は Phase 2 へ進まず即座に失敗を返す。
   - 確定上限 `knownUpper = min(toSequenceNr, max(gsiMax, headSeq.getOrElse(0L)))`。
3. **強い読み取りによる欠落補完（3 領域、単一コスト上限で共有）**:
   - すべての強い読み取りは 1 呼び出しあたり単一のカウンタ `strongReads <= MAX_STRONG_READS`（既定 `4 * queryBatchSize` = 2048、`DaoSupport` の `4 * replayBatchSize` と同系）および `unknownRetries <= MAX_UNKNOWN_RETRIES`（既定 3 ラウンド上限、かつ総読み取り上限内）を共有する。
   - **領域 A（中間穴・未確認アンカー・Hard delete の Soft-only 番号）**: `gsiMin > 0 && gsiMax >= gsiMin` のとき、`[gsiMin, gsiMax]` 内で確認済み集合に含まれない番号を強い読み取りで確認する。Soft delete ではライブ GSI クエリが空で後続の `highestSequenceNrUpTo` だけが返したアンカー番号（`gsiMin == gsiMax`）も未確認として必ず強い読み取りを行い、中間穴がある場合は `getDeletedSequenceNumbersInRange` で既に削除済みの番号を除外する。Hard delete では GSI が本文付き `Soft` コピーのみを返した番号を確認済み集合から外し、別の導出可能キー上の遅延 `Live` コピーを見落とさないようにする。
   - **領域 B（末尾ラグ、`gsiMax < toSequenceNr`）**:
     - `head.enabled = true`: `(gsiMax, knownUpper]` の全番号を強い読み取りで確認する（`JournalHead` が強い上限のため forward probe 不要）。
     - `head.enabled = false` かつ `toSequenceNr - gsiMax <= TAIL_EXHAUSTIVE_LIMIT`（既定 `min(64, MAX_STRONG_READS)`）: `(gsiMax, toSequenceNr]` の全番号を強い読み取りで確認する（欠番を挟んだ末尾ラグも捕捉）。
     - `head.enabled = false` かつ `toSequenceNr - gsiMax > TAIL_EXHAUSTIVE_LIMIT`（例: `toSequenceNr = Long.MaxValue`）: `gsiMax + 1` から昇順に forward probe し、`Present` が続く限り進め、連続 `Absent` が `CONSECUTIVE_ABSENT_STOP`（既定 `2`）に達するか `toSequenceNr` に到達したら停止する。
   - **領域 C（先頭プレフィックス、`gsiMin > 1`）**:
     - `gsiMin - 1` から降順に `1` へ向かって確認する。
     - `gsiMin - 1 <= PREFIX_EXHAUSTIVE_LIMIT`（既定 `64`）のときは `1` まで全件確認する。
     - `gsiMin - 1 > PREFIX_EXHAUSTIVE_LIMIT` のときは、Soft delete では `Soft` / `Tombstone` または連続 `CONSECUTIVE_ABSENT_STOP` 回の `Absent` で停止し、Hard delete では `Soft` または連続 `CONSECUTIVE_ABSENT_STOP` 回の `Absent` で停止する（1.x で過去に大量 hard delete 済みの履歴や大規模ソフト削除履歴を遡らないための有界コスト設計）。
4. **`Unknown` の扱いとフェイルクローズ**:
   - `Unknown` を返した番号は決して `Absent` とみなさず、上限 `MAX_UNKNOWN_RETRIES` かつ `MAX_STRONG_READS` の範囲で再試行する。
   - 再試行後も `Unknown` が残る場合、または未確認番号を残したまま `MAX_STRONG_READS` に到達した場合は、**Phase 2 を実行せず（ベーステーブルを変更せず）** `IllegalStateException` で失敗させる（`DeleteMessagesFailure`）。

### 2.3 Phase 2: 削除実行（Soft / Hard 両経路）

Phase 1 が全対象を確定して完了した場合のみ、既存の書き込み・削除経路へ合流する。

- **Soft delete 経路**:
  - GSI で得た `Live` 行と Phase 1 で発見した `Live` 行を `sequenceNumber` で統合（重複排除・昇順整列）し、既存の `putJournalRows(allLiveRows.map(_.withDeleted), withHead = false)` へ渡す。
  - `queue-enable = true/false`、レガシーキーの `softDeleteInPlace`、条件付き書き込みの挙動はすべて既存と同一に保たれる。
- **Hard delete 経路（`HardDeleteTombstone` 有効時）**:
  - GSI で得た `KeyedJournalRow` と Phase 1 で発見した全 `(JournalRow, RowKey)` から生成した `KeyedJournalRow` を `(key, sequenceNumber)` で統合する。
  - 既存のフィルタ `!k.deleted || !k.carriesBody` を適用して適格行集合 `rows` を作り、**統合後の `rows` から真の最大番号 `highest` を決定**し、`highestRows = allObserved.filter(_.sequenceNumber.value == highest)` として `hardDeleteBy(capability, pid, rows, highestRows)` へ渡す。
  - これにより、PR #1077 の全不変条件（tombstone 保持、body 付き soft 行の保護、one-attempt 下位削除、物理キー決定順序）を維持したまま遅延行を取りこぼさない。
- **カスタムドライバ・ラッパー構成**:
  - `WriteJournalDaoImpl` は `journalRowDriver` が `DeleteStrongRowReads` を提供する場合のみ強い読み取り補完を行う。`journal-row-driver-wrapper-class-name` が設定されている場合は `HardDeleteExecution.capability` と同じくラッパーを迂回せず既存経路を維持する（余分な起動時警告を出さない）。
  - カスタムドライバファクトリが `DeleteStrongRowReads` を実装しない場合、起動時に 1 回警告ログを出し、起動は阻害せず既存の GSI 経路を維持する（2.0.0 互換性維持）。

## 3. 不変条件

| ID | 名称 | 定義 | 適用範囲（除外方針） |
| :--- | :--- | :--- | :--- |
| I1 | `noLaggingLiveMissed` | `deleteMessages(pid, toSeq)` が成功したとき、`1..toSeq` のベーステーブルに `Live` 行が 1 件も残らない。 | **除外なし**: `head.enabled = true`（任意 `toSeq`）および `toSeq - gsiMax <= TAIL_EXHAUSTIVE_LIMIT`（既定 64）。※例外境界は下記注記 |
| I1-dense | `noLaggingLiveMissedDense` | `head.enabled = false` かつ `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT`（有限 `toSeq`・`Long.MaxValue` 双方を含む）でも、`gsiMax` より後に `CONSECUTIVE_ABSENT_STOP` 個以上の連続 `Absent` 欠番を挟まない限り、成功時に `Live` 行が 1 件も残らない。 | `head.enabled = false` + `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT` を含む全域 |
| I2 | `tombstoneAtTrueHighest` | Hard delete（`HardDeleteTombstone` 有効）が成功したとき、`1..toSeq` に適格行（`Live` または `Tombstone`）が存在すればその真の最大番号 `H` が `Tombstone` として残り、`H` 未満の適格行はすべて `Absent` になる。適格行が無ければテーブルは不変。 | **除外なし**（I1 と同範囲の Hard delete 全域） |
| I2-dense | `tombstoneAtTrueHighestDense` | Hard delete で `head.enabled = false` かつ `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT` でも、`gsiMax` より後に `CONSECUTIVE_ABSENT_STOP` 個以上の連続 `Absent` 欠番を挟んだ適格行がない限り、真の最大番号 `H` が `Tombstone` として残り下位適格行が全削除される。 | Hard delete 全域（`toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT` を含む） |
| I3 | `softBodyAndRangePreserved` | 既存の body 付き `Soft` 行は決して削除・tombstone 化されず、`sequenceNr > toSeq` の行は一切変更されない。Soft delete では `Live` 行が `Absent` や `Tombstone` にならない。 | **除外なし**（全経路・全入力） |
| I4 | `noUnresolvedUnknownOnSuccess` | 成功終了時に `Unknown` のまま未確定なシーケンス番号が 0 件である。 | **除外なし**（全経路・全入力） |
| I5 | `noMutationOnDiscoveryFailure` | Phase 1（Discovery）が `headReadFailed` / `unknownCap` / `budgetCap` で失敗したとき、ベーステーブルの状態は呼び出し前と完全一致する。 | **除外なし**（全経路・全入力） |
| I6 | `boundedStrongReads` | 1 回の `deleteMessages` で発行する強い読み取り回数は常に `MAX_STRONG_READS` 以下である。 | **除外なし**（全経路・全入力） |
| I7 | `boundedUnknownRetries` | 1 回の `deleteMessages` での `Unknown` 再試行回数は常に `MAX_UNKNOWN_RETRIES` 以下である。 | **除外なし**（全経路・全入力） |

**物理的境界の明示（隠さない除外）**: `head.enabled = false` かつ `toSequenceNr - gsiMax > TAIL_EXHAUSTIVE_LIMIT`（既定 64、`Long.MaxValue` に限らず有限 `toSequenceNr` も含む）の組み合わせでは、DynamoDB ベーステーブルのパーティションキーが `persistenceId` の範囲検索を持たないため、`gsiMax` より先に `CONSECUTIVE_ABSENT_STOP`（2 件）以上の連続した未書込欠番（シリアライズ拒否等）を挟んだ遅延行を点 `GetItem` だけで無限探索することはできない。また先頭側でも `gsiMin - 1 > PREFIX_EXHAUSTIVE_LIMIT`（既定 64）の場合、1.x の大量 hard delete 済み履歴や大規模ソフト削除履歴を全件遡らないため、途中の `Soft`/`Tombstone` または連続 `CONSECUTIVE_ABSENT_STOP` 回の `Absent` で探索を打ち切る有界設計としている。これらの境界では Soft delete だけでなく Hard delete でも真の最大番号へ tombstone を置けない場合があり得るため、I1-dense および I2-dense・`docs/known-gaps.md` に明示する。

## 4. PBT（性質ベーステスト）の性質と除外なし方針

実装フェーズでは ScalaCheck を用いて `DeleteDiscovery`（純粋状態機械）およびフェイクドライバ経由の `WriteJournalDaoImpl.deleteMessages` に対して以下の性質を検証する。

- **除外なし方針**: 生成器から「不都合な入力」（空 GSI、中間穴、連続欠番、既存 `Soft` 行、既存 `Tombstone` 行、`flaky` な `Unknown` 応答、レガシーキー二重コピー、`toSequenceNr = 0 / -1 / Long.MaxValue`）を原則として除外しない。
- **性質一覧**:
  1. `P1_noLaggingLiveMissed`: 任意のベーステーブル状態（`Live`/`Soft`/`Tombstone`/`Absent` の任意配列）と任意の GSI 遅延マスク、`headEnabled ∈ {true, false}`、有界 `toSeq`（または `headEnabled = true` 時の `Long.MaxValue`）について、成功後に `1..toSeq` の `Live` 行が 0 件であること（I1）。
  2. `P2_unboundedNoHeadDenseTail`: `headEnabled = false` かつ `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT`（`Long.MaxValue` および `toSeq - gsiMax > 64` となる有限 `toSeq` の双方）で、連続 `Absent` が `CONSECUTIVE_ABSENT_STOP` 未満の任意ケースで成功後に `Live` 行が 0 件であること（I1-dense）および Hard delete で真の最大番号へ `Tombstone` が残ること（I2-dense）。また、連続 `Absent >= CONSECUTIVE_ABSENT_STOP` の境界入力では `MAX_STRONG_READS` を超えずに停止し、範囲外・Soft 行を壊さないこと（I3, I6）。
  3. `P3_hardDeleteTrueHighestTombstone`: Hard delete 成功後、真の最大適格番号に `Tombstone` が残り、下位適格行が全削除され、body 付き `Soft` 行が完全保持されること（I2, I3）。
  4. `P4_failClosedOnFaultOrBudget`: `Unknown` 注入または `MAX_STRONG_READS` 超過時に、未確定のまま成功せず必ず失敗し、かつベーステーブルが 1 バイトも変更されないこと（I4, I5, I6, I7）。
  5. `P5_idempotency`: 同じ `toSequenceNr` で `deleteMessages` を連続 2 回実行しても、2 回目が成功し状態が収束すること。
  6. `P6_legacyKeyDualCopy`: 現在キーとレガシーキーの双方に行がある場合（片方だけ遅延、または片方の強い読み取りだけ `Unknown` の場合を含む）に、コピー取りこぼしや誤成功が起きないこと。

## 5. 壊し得る入力と対処

| 入力・状況 | 起き得る問題 | 本設計での対処 |
| :--- | :--- | :--- |
| `toSequenceNr <= 0`（`0`, `-1`, `Long.MinValue`） | 負のループや無駄なクエリ | 先頭で即座に `Source.single(0L)` を返す |
| `toSequenceNr = Long.MaxValue` | 末尾全件スキャンによる無限ループ・コスト爆発 | `head.enabled = true` なら `JournalHead` で有界化、`false` なら forward probe + `CONSECUTIVE_ABSENT_STOP` + `MAX_STRONG_READS` で有界化 |
| 全行遅延（GSI が 0 件） | 何も消さずに `0L` で成功 | `gsiHighestAny = 0` から `1` 起点で強い読み取りを実行し全行捕捉 |
| Shape B（中間穴ラグ: `1,2,3,5` 可視、`4` 遅延） | `4` だけ消し残り、削除済み行の下に `Live` 行が残る | 領域 A（`[gsiMin, gsiMax]` の穴）を強い読み取りで必ず確認 |
| 先頭プレフィックス遅延（`1,2` 遅延、`3..5` 可視） | `1,2` が消し残る | 領域 C（`gsiMin - 1` からの降順確認）で捕捉 |
| 過去に 1.x で 100 万件 hard delete 済み（`gsiMin = 1000001`） | 領域 C が `1..1000000` を走査して予算超過 | `gsiMin - 1 > PREFIX_EXHAUSTIVE_LIMIT` では `Soft`/`Tombstone` または連続 `CONSECUTIVE_ABSENT_STOP` 回の `Absent` で即停止（2 GetItem のみ） |
| 強い読み取りのスロットリング・通信エラー（`Unknown`） | `Absent` と誤認して消し残し成功 | `Unknown` を独立状態として扱い、上限まで再試行し解決不能ならベーステーブル未変更のまま失敗 |
| `JournalHead` の強い読み取り失敗 | 上限不明のまま部分削除 | Phase 1 で即座に失敗させベーステーブル未変更を維持 |
| 遅延行が body 付き `Soft` 行（Hard delete 時） | Hard delete が `Soft` 行を消去・上書き（PR #1077 H8 違反） | `DeleteStrongRowResult.Present` が `deleted` と `message.nonEmpty` を保持し、`KeyedJournalRow` へ変換後に既存フィルタで保護 |
| 現在キーとレガシーキーの二重コピー（片方 `Unknown`） | 片方だけ削除・もう片方を取りこぼす | 片方でも `Unknown` なら当該番号全体を `Unknown` として扱う |
| `PartitionKeyResolver` 変更後の未移行キー（導出不能キー） | 自ノードの resolver で強い読み取りキーを導出できない | `docs/known-gaps.md` L24 と同じく前提外として明記（GSI 反映後は既存 `HardDeleteTombstone` の投影キーで削除可能） |

## 6. 互換性の維持

### 6.1 MiMa 2.0.0（バイナリ互換性）

- `build.sbt` の `mimaPreviousVersion = "2.0.0"` に対し、**新規 MiMa フィルタを追加しない**。
- 公開トレイト（`JournalRowReadDriver`、`JournalRowWriteDriver`、`WriteJournalDao`）のメソッド追加・削除・シグネチャ変更を行わない。
- `JournalPluginConfig` 等の公開 `case class` にフィールドを追加しない（既定上限値は `queryBatchSize` および内部定数から導出し、コンストラクタ・`apply`・`copy` を変えない）。
- 追加する `DeleteStrongRowReads`・`DeleteStrongRowResult`・`DeleteDiscovery` はすべて新規の `private[dynamodb]` 型とし、`final class` である `V1JournalRowWriteDriver` / `V2JournalRowWriteDriver` / `JournalRowStore` / `WriteJournalDaoImpl` への追加のみに留める。

### 6.2 保存済みデータ互換性

- テーブルスキーマ、カラム定義（`columns-def`）、GSI 定義（`GetJournalRowsIndex`）、アイテム表現、シリアライズ形式、tombstone 表現、`JournalHead` 形式のいずれも **一切変更しない**。
- 1.3.0 のレガシーキー行、2.0.0 の tombstone 行、body 付き soft-deleted 行はすべてそのまま読み書き・削除できる。

### 6.3 既定設定での安全性とコスト上限

既定設定（`soft-delete = true`, `head.enabled = false`, `queue-enable = true`, `consistent-read = false`, `query-batch-size = 512`）における動作とコストは以下の通り。

| シナリオ | 追加 GSI クエリ | 追加強い `GetItem`（1 RCU/回） | 挙動 |
| :--- | :--- | :--- | :--- |
| 定常（ラグなし、`deleteMessages(snapshotSeqNr)`、`gsiMin == 1`） | 1 回（`highestSequenceNrUpTo`、`limit=1`） | **0 回** | 追加レイテンシほぼゼロ |
| 定常（ラグなし、`deleteMessages(snapshotSeqNr)`、前回削除済みあり・`gsiMin - 1 <= 64`） | 1 回（`highestSequenceNrUpTo`） | **`gsiMin - 1` 回**（先頭 `1..gsiMin-1` を全件確認。例: `1..32` が `Soft`、`33..40` が `Live`、`toSeq=40` なら 32 回） | 先頭 64 件以下を全件確認 |
| 定常（ラグなし、`deleteMessages(snapshotSeqNr)`、前回削除済みあり・`gsiMin - 1 > 64`） | 1 回（`highestSequenceNrUpTo`） | **1 回**（`gsiMin - 1` の `Soft` 確認で即停止） | 定数コストで即停止 |
| 定常（ラグなし、`deleteMessages(Long.MaxValue)`） | 1 回（`highestSequenceNrUpTo`） | **`gsiMin == 1`: 2 回** / **`gsiMin - 1 <= 64`: `2 + (gsiMin - 1)` 回**（例: `1..32` が `Soft` なら 34 回） / **`gsiMin - 1 > 64`: 3 回**（末尾 2 回 + 先頭 1 回） | `gsiMin - 1 > 64` では定数コストで即完了 |
| 末尾ラグ `k` 件（`k <= MAX_STRONG_READS`） | 1 回（`highestSequenceNrUpTo`） | **`k`〜`k + 2` 回**（+ 先頭探索分: `gsiMin == 1` なら 0 回、`gsiMin - 1 <= 64` なら `gsiMin - 1` 回、`> 64` なら 1 回） | 全 `k` 件を即座に捕捉・削除 |
| 中間穴ラグ `m` 件 | **2 回**（`highestSequenceNrUpTo` + `getDeletedSequenceNumbersInRange`。後者が空集合でも問い合わせは発生） | **`m` 回**（+ 先頭探索分: `gsiMin == 1` なら 0 回、`gsiMin - 1 <= 64` なら `gsiMin - 1` 回、`> 64` なら 1 回） | 全 `m` 件を即座に捕捉・削除 |
| 異常系（広大な欠番または継続的障害） | 1〜2 回 | **最大 `MAX_STRONG_READS`（既定 2048 回）で強制停止** | ベーステーブル未変更で `DeleteMessagesFailure` |

- `docs/known-gaps.md`（PR #1069 行）への影響: 本修正により「削除時の GSI 遅延による消し残し」は解消し、同項目に残る発生条件は「削除処理が途中で失敗・中断した場合」のみとなる（実装 PR で同項目の記述を更新する）。

## 7. Quint 仕様による検証結果

`specs/delete-gsi-lag/delete_gsi_lag.qnt` および `delete_gsi_lag_test.qnt` を `bash tools/quint-check-specs.sh` で検証する。

- 修正設計 `Fixed`（`initFixedGuaranteed`、10,000 サンプル）: 全 7 不変条件（I1, I2, I3, I4, I5, I6, I7）が除外なしで PASS、全 14 witness 到達。
- 修正設計 `Fixed` 全域（`init`、10,000 サンプル、`headEnabled = false` + `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT` の有限 `toSeq`・`UNBOUNDED` 双方を含む）: `noLaggingLiveMissedDense`・`tombstoneAtTrueHighestDense` および I3〜I7 が PASS、`wForwardProbeUsed`・`wFiniteForwardProbeUsed` を含む全 witness 到達。
- 負の対照（ミュータント 7 `Ver`・8 実行）:
  - `CurrentGsiOnly`（現行 #1070 の不具合再現）: `noLaggingLiveMissed` および `tombstoneAtTrueHighest` の双方で `[violation]` + `[State 1]` + exit 1。
  - `UnknownAsAbsent`: `noLaggingLiveMissed` で `[violation]` + `[State 1]` + exit 1。
  - `NoHeadBound`: `noLaggingLiveMissed` で `[violation]` + `[State 1]` + exit 1。
  - `NoInteriorHoleProbe`: `noLaggingLiveMissed` で `[violation]` + `[State 1]` + exit 1。
  - `NoBudgetCap`: `boundedStrongReads` で `[violation]` + `[State 1]` + exit 1。
  - `NoUnknownRetryCap`: `boundedUnknownRetries` で `[violation]` + `[State 1]` + exit 1。
  - `HardDeleteGsiHighestOnly`: `tombstoneAtTrueHighest` で `[violation]` + `[State 1]` + exit 1。
