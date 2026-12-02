# PPD #1070 修正設計：`deleteMessages` の GSI 結果整合ラグによる消し残し防止

- 対象 Issue: [j5ik2o/pekko-persistence-dynamodb#1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070)
- 対象バージョン系: `2.0.x`（MiMa ベースライン `2.0.0`、保存データ互換維持）
- 対応 Quint 仕様: [delete_gsi_lag.qnt](../../specs/delete-gsi-lag/delete_gsi_lag.qnt)（Head・3 領域探索）、[delete_gsi_lag_batch.qnt](../../specs/delete-gsi-lag/delete_gsi_lag_batch.qnt)（物理コピー・バッチ読み取り）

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

`deleteMessages` を 2 フェーズに分離する。Phase 1 の Discovery は読み取り専用とし、GSI 結果をベーステーブルの強い整合読み取りで補完する。Phase 2 の Execute は既存の削除経路を使う。強い読み取りには `ConsistentRead = true` の `GetItem` または `BatchGetItem` を使う。GSI の追いつきを待つポーリングやスリープは行わない。

### 2.1 新規内部ケイパビリティ（`journal-base` / `journal-v1` / `journal-v2`）

公開トレイト（`JournalRowReadDriver` / `JournalRowWriteDriver`）には一切メソッドを追加せず、`StrongRowReads`・`HardDeleteTombstone` と同じ `private[dynamodb]` ケイパビリティ方式を採る。

- 新規 `private[dynamodb]` 型を `journal/journal-base/.../journal/dao/DeleteStrongRowReads.scala` に置く。
  - `DeleteStrongRowResult.Absent` は、現在キーと導出可能な全レガシーキーに同一 `(persistenceId, sequenceNumber)` の行がないことを表す。他 ID の行だけがある場合も `Absent` とする。
  - `DeleteStrongRowResult.Present(rows)` は、見つかった全コピーのデコード済み `JournalRow` と物理 `RowKey` を返す。
  - `DeleteStrongRowResult.Unknown(cause)` は、例外、スロットリング、未処理キー、分類不能アイテムを表す。1 キーでも `Unknown` なら、その番号の結果も `Unknown` とする。
  - `DeleteStrongRowReads` は、番号ごとの強い読み取り、GSI 上の最高番号の取得、全物理キーが GSI で削除済みと見えた番号の取得の 3 操作を持つ。
  - `DeleteStrongRowBatchReads` は、標準 `JournalRowStore` が提供する任意ケイパビリティである。1 ラウンドは最大 50 番号、最大 100 物理キーとする。`DeleteStrongRowBatchResult` は番号ごとの結果と処理済み物理キーを返す。
- 既存の `StrongRowReads.readRowStrongly` は `deleted = true` の行を `Absent` に潰すため再利用しない。削除用途では body 付き `Soft`、空 `Tombstone`、`Absent` を区別する必要がある。特に Hard delete では、body 付き `Soft` を `Absent` にすると PR #1077 の H8 に違反する。
- `JournalRowStore.asDeleteStrongRowReads` は上記 3 操作とバッチ読み取りを `JournalRowStore` へ委譲する。`V1JournalRowWriteDriver` と `V2JournalRowWriteDriver` はこのケイパビリティを `DeleteStrongRowReads.register` で登録する。カスタムドライバは `DeleteStrongRowReads` をミックスインできる。`DeleteStrongRowReads.lookup` はミックスインを先に調べ、次に registry を調べる。ラッパー設定時もラッパーを迂回せず、設定済みドライバからケイパビリティを解決する。

### 2.2 Phase 1: Discovery アルゴリズム

`toSequenceNr <= 0` の場合は即座に `0L` を返す。`toSequenceNr >= 1` かつ `DeleteStrongRowReads` が利用可能な場合は、次の順で探索する。

1. **GSI を読む。**
   - Soft delete は `getJournalRows(pid, toSequenceNr, deleted = false)` に加え、`highestSequenceNrUpTo(pid, toSequenceNr)` で `gsiHighestAny` を取得する。`gsiMax = max(gsiLiveMax, gsiHighestAny)` とする。`gsiMin` は Live 行があればその最小番号、なければ `gsiMax` とする。
   - Hard delete は `getJournalRowsWithKeys(pid, toSequenceNr)` の結果から `gsiObserved`、`gsiMin`、`gsiMax` を得る。GSI Query を追加しない。
2. **`head.enabled = true` なら `JournalHead` を強い読み取りで確認する。**
   - `headSequenceNr(pid)` が `Some(headSeq)` を返したら、確定上限を `knownUpper = min(toSequenceNr, max(gsiMax, headSeq))` とする。全行 Absent の有効な Head は `Some(0)` を返せる。
   - Head がない場合に `toSequenceNr - gsiMax <= 64` なら、末尾を `toSequenceNr` まで全件読む。64 を超える場合は Phase 2 へ進まず失敗する。`None` を `0` に置き換えない。
   - Head の読み取りが失敗した場合も Phase 2 へ進まない。呼び出し側の例外を cause 連鎖に保持する。
3. **3 領域を強い読み取りで補完する。**
   - 領域 A は `[gsiMin, gsiMax]` の中間穴と未確認アンカーである。Soft delete は `getDeletedSequenceNumbersInRange` が全導出キーで削除済みを確認した番号だけを省略する。GSI に Live コピーが見える番号も、別キーのコピーが未確認なら読む。Hard delete は GSI の観測結果を残したまま全番号を確認し、別キーの遅延 `Live` や `Tombstone` を省略しない。
   - 領域 B は `gsiMax` より後の末尾である。有効な Head があれば `(gsiMax, knownUpper]` を全件読む。Head 不在の fallback と Head 無効の通常経路では、末尾差が 64 以下なら `(gsiMax, toSequenceNr]` を全件読む。Head 無効で末尾差が 64 を超える場合は昇順に読み、連続 2 件の `Absent` または `toSequenceNr` で停止する。
   - 領域 C は `gsiMin` より前の先頭である。`gsiMin - 1 <= 64` なら `1` まで全件読む。64 を超える場合は降順に読み、Soft delete では `Soft`、`Tombstone`、連続 2 件の `Absent` で停止する。Hard delete では body 付き `Soft` または連続 2 件の `Absent` で停止する。
4. **読み取り方式ごとに独立した上限を適用する。**
   - 番号ごとの読み取りは、`strongReads <= MAX_STRONG_READS` と `unknownRetries <= MAX_UNKNOWN_RETRIES` を共有する。`MAX_STRONG_READS = max(64, 4 * max(1, queryBatchSize))` で、既定は 2048 である。`MAX_UNKNOWN_RETRIES` の既定は 3 である。
   - 標準ストアのバッチ読み取りでは、番号試行、`BatchGetItem` 呼び出し、処理済み物理キー、バッチ再試行を別々に数える。上限は順に `4 * MAX_STRONG_READS`、`MAX_STRONG_READS * (MAX_UNKNOWN_RETRIES + 1)`、`4 * MAX_STRONG_READS`、`MAX_STRONG_READS * MAX_UNKNOWN_RETRIES` である。番号ごとの Unknown 再試行にも `MAX_UNKNOWN_RETRIES` を適用する。
   - バッチ未処理キー、部分失敗、不足・重複・順序不正な応答は `Unknown` とする。応答にも未処理キーにも現れない要求キーだけを `Absent` と確定する。GSI に現れないレガシーキーを無確認で `Absent` にしない。
   - 未解決の `Unknown` または未処理キーが残る場合と、いずれかの上限を超える場合は、Phase 2 を実行せず `IllegalStateException` で失敗する。

### 2.3 Phase 2: 削除実行（Soft / Hard 両経路）

Phase 1 が未解決の読み取りを残さず完了した場合のみ、既存の書き込み・削除経路へ合流する。有界探索が正常停止した領域の扱いは第 3 章の境界を参照する。

- **Soft delete 経路**:
  - GSI で得た `Live` 行と Phase 1 で発見した `Live` 行を `sequenceNumber` で統合（重複排除・昇順整列）し、既存の `putJournalRows(allLiveRows.map(_.withDeleted), withHead = false)` へ渡す。
  - `queue-enable = true/false`、レガシーキーの `softDeleteInPlace`、条件付き書き込みの挙動はすべて既存と同一に保たれる。
- **Hard delete 経路（`HardDeleteTombstone` 有効時）**:
  - GSI で得た `KeyedJournalRow` と Phase 1 で発見した全 `(JournalRow, RowKey)` から生成した `KeyedJournalRow` を `(key, sequenceNumber)` で統合する。
  - 既存のフィルタ `!k.deleted || !k.carriesBody` を適用して適格行集合 `rows` を作り、**統合後の `rows` から真の最大番号 `highest` を決定**し、`highestRows = allObserved.filter(_.sequenceNumber.value == highest)` として `hardDeleteBy(capability, pid, rows, highestRows)` へ渡す。
  - PR #1077 の不変条件を維持する。具体的には、tombstone 保持、body 付き Soft 行の保護、one-attempt 下位削除、物理キー決定順序を変えない。
- **カスタムドライバ・ラッパー構成**:
  - `WriteJournalDaoImpl` は `journalRowDriver` から `DeleteStrongRowReads` を解決できる場合のみ強い読み取り補完を行う。`journal-row-driver-wrapper-class-name` が設定されている場合も、設定済みドライバからケイパビリティを解決する。`startupWarning` は wrapper 設定時に警告を出さない。
  - カスタムドライバファクトリが `DeleteStrongRowReads` を実装しない場合、起動時に 1 回警告ログを出し、起動は阻害せず既存の GSI 経路を維持する（2.0.0 互換性維持）。

## 3. 不変条件

| ID | 名称 | 定義 | 適用範囲（除外方針） |
| :--- | :--- | :--- | :--- |
| I1 | `noLaggingLiveMissed` | 成功時に、完全探索の対象範囲へ `Live` 行を残さない。 | 有効な Head または末尾差 64 以下の全件探索を使う。大規模先頭の早期停止は下記の境界とする。 |
| I1-dense | `noLaggingLiveMissedDense` | Head 無効かつ末尾差が 64 を超える場合でも、末尾の連続 2 件以上の `Absent` の先に遅延行がなければ `Live` 行を残さない。 | Head 無効の広い末尾を含む。大規模先頭の早期停止は除く。 |
| I2 | `tombstoneAtTrueHighest` | Hard delete 成功時に、完全探索した適格行の真の最大番号 `H` へ `Tombstone` を残し、下位の適格行を `Absent` にする。適格行がなければ不変とする。 | I1 と同じ探索範囲。 |
| I2-dense | `tombstoneAtTrueHighestDense` | Head 無効の広い末尾でも、連続 2 件以上の `Absent` の先に適格行がなければ、真の最大番号へ `Tombstone` を残す。 | I1-dense と同じ探索範囲。 |
| I3 | `softBodyAndRangePreserved` | body 付き `Soft` 行と `sequenceNr > toSeq` の行を保持する。Soft delete は `Live` を `Absent` や `Tombstone` にしない。 | 全経路。 |
| I4 | `noUnresolvedUnknownOnSuccess` | 成功時に、探索した番号の `Unknown` と未処理キーを残さない。 | 全経路。 |
| I5 | `noMutationOnDiscoveryFailure` | Head 読み取り失敗、Head 不在の範囲外失敗、Unknown 上限、予算上限で、ベーステーブルを変更しない。 | 全経路。 |
| I6 | `boundedStrongReads` | 番号ごとの強い読み取りでは、番号試行を `MAX_STRONG_READS` 以下にする。物理 `GetItem` 数と Head 読み取りは別に数える。 | ポイント読み取り経路。 |
| I7 | `boundedUnknownRetries` | 番号ごとの読み取りでは Unknown 再試行を 3 以下にする。バッチでは番号ごとに 3 以下、総バッチ再試行を `3 * MAX_STRONG_READS` 以下にする。 | 両読み取り経路。 |
| I8 | `boundedBatchSequenceAttempts` | バッチの番号試行を `4 * MAX_STRONG_READS` 以下にする。 | 標準ストアのバッチ経路。 |
| I9 | `boundedBatchPhysicalCalls` | `BatchGetItem` 呼び出しを `MAX_STRONG_READS * (MAX_UNKNOWN_RETRIES + 1)` 以下にする。 | 標準ストアのバッチ経路。 |
| I10 | `boundedBatchProcessedKeys` | 処理済み物理キーを `4 * MAX_STRONG_READS` 以下にする。 | 標準ストアのバッチ経路。 |
| I11 | `boundedBatchRetries` | Unknown 番号のバッチ再試行を `3 * MAX_STRONG_READS` 以下にする。 | 標準ストアのバッチ経路。 |

**探索境界。** ベーステーブルは `persistenceId` の範囲検索を持たないため、Head 無効かつ末尾差が 64 を超える場合は連続 2 件の `Absent` で正常停止する。例えば 1 と 4 が Live、2 と 3 が Absent、GSI が 1 だけのとき、4 は残り得る。先頭が 64 を超える場合も、Soft、Tombstone、連続 2 件の Absent で正常停止する。例えば 1 と 66 が Live、64 と 65 が Absent、GSI が 66 だけなら、Head の有無にかかわらず 1 は残り得る。Hard delete でも、探索しなかった適格行を考慮した真の最大番号は保証しない。これらは失敗ではなく既知の正常終了境界であり、`docs/known-gaps.md` にも記録する。

## 4. PBT（性質ベーステスト）の性質と除外なし方針

ScalaCheck と決定論的テストで、フェイクドライバ経由の `WriteJournalDaoImpl.deleteMessages` を検証する。

- PBT の生成器は、空 GSI、中間穴、連続欠番、既存 `Soft`、既存 `Tombstone`、任意の GSI 可視性を対象にする。Head 不在、Unknown 注入、範囲外の空 ID、レガシーキー二重コピー、バッチ上限、例外 identity は決定論的テストで検査する。
- **性質一覧**:
  1. `P1_noLaggingLiveMissed`: 任意のベーステーブル状態（`Live`/`Soft`/`Tombstone`/`Absent` の任意配列）と任意の GSI 遅延マスク、`headEnabled ∈ {true, false}`、有界 `toSeq`（または `headEnabled = true` 時の `Long.MaxValue`）について、成功後に `1..toSeq` の `Live` 行が 0 件であること（I1）。
  2. `P2_unboundedNoHeadDenseTail`: `headEnabled = false` かつ `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT`（`Long.MaxValue` および `toSeq - gsiMax > 64` となる有限 `toSeq` の双方）で、連続 `Absent` が `CONSECUTIVE_ABSENT_STOP` 未満の任意ケースで成功後に `Live` 行が 0 件であること（I1-dense）および Hard delete で真の最大番号へ `Tombstone` が残ること（I2-dense）。また、連続 `Absent >= CONSECUTIVE_ABSENT_STOP` の境界入力では `MAX_STRONG_READS` を超えずに停止し、範囲外・Soft 行を壊さないこと（I3, I6）。
  3. `P3_hardDeleteTrueHighestTombstone`: Hard delete 成功後、真の最大適格番号に `Tombstone` が残り、下位適格行が全削除され、body 付き `Soft` 行が完全保持されること（I2, I3）。
  4. `P4_failClosedOnFaultOrBudget`: Unknown 注入、未処理キー、ポイント読み取り予算、4 種類のバッチ予算の超過時に、未確定のまま成功せず、ベーステーブルが変わらないこと（I4 から I11）。
  5. `P5_idempotency`: 同じ `toSequenceNr` で `deleteMessages` を連続 2 回実行しても、2 回目が成功し状態が収束すること。
  6. `P6_legacyKeyDualCopy`: 現在キーとレガシーキーの双方に行がある場合（片方だけ遅延、または片方の強い読み取りだけ `Unknown` の場合を含む）に、コピー取りこぼしや誤成功が起きないこと。

## 5. 壊し得る入力と対処

| 入力・状況 | 起き得る問題 | 本設計での対処 |
| :--- | :--- | :--- |
| `toSequenceNr <= 0`（`0`, `-1`, `Long.MinValue`） | 負のループや無駄なクエリ | 先頭で即座に `Source.single(0L)` を返す |
| `toSequenceNr = Long.MaxValue` | 末尾全件スキャンによる無限ループやコスト超過 | 有効な Head では確定上限まで読む。Head がなければ失敗する。Head 無効では forward probe と読み取り上限で停止する。 |
| 全行遅延（GSI が 0 件） | 何も消さずに `0L` で成功 | 有効な Head または 64 以下の末尾差なら `1` から全件読む。Head 不在で 64 を超える場合は失敗する。Head 無効の広い末尾は連続 Absent の停止条件を適用する。 |
| Shape B（中間穴ラグ: `1,2,3,5` 可視、`4` 遅延） | `4` だけ消し残り、削除済み行の下に `Live` 行が残る | 領域 A（`[gsiMin, gsiMax]` の穴）を強い読み取りで必ず確認 |
| 先頭プレフィックス遅延（`1,2` 遅延、`3..5` 可視） | `1,2` が消し残る | 領域 C（`gsiMin - 1` からの降順確認）で捕捉 |
| 過去に 1.x で 100 万件 hard delete 済み（`gsiMin = 1000001`） | 領域 C が `1..1000000` を走査して予算を使い切る | `gsiMin - 1 > 64` では停止条件までの有界読み取りにする。停止より前の Live は残り得る。 |
| 旧キーがない大規模 Soft 履歴 | 全旧キーを Absent と誤認するか、番号ごとの予算を使い切る | 標準ストアでは全導出キーを強い `BatchGetItem` で確認する。未観測キーを Absent にしない。 |
| バッチの未処理キー・部分失敗・予算超過 | 未確認のコピーを残したまま削除する | 未解決状態を Unknown として有界に再試行する。解決しなければ Phase 2 前に失敗する。 |
| Head 不在の空 ID と `toSequenceNr > 64` | 以前は未読のまま `0L` で成功した | 無変更のまま失敗する。64 以下なら全件読み、空なら `0L` を返す。 |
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
- 追加する `DeleteStrongRowReads`・`DeleteStrongRowResult`・`DeleteDiscovery`・`DeleteDiscoveryBudget` はすべて新規の内部型とし、`final class` である `V1JournalRowWriteDriver` / `V2JournalRowWriteDriver` / `JournalRowStore` / `WriteJournalDaoImpl` への追加のみに留める。

### 6.2 保存済みデータ互換性

- テーブルスキーマ、カラム定義（`columns-def`）、GSI 定義（`GetJournalRowsIndex`）、アイテム表現、シリアライズ形式、tombstone 表現、`JournalHead` 形式のいずれも **一切変更しない**。
- 1.3.0 のレガシーキー行、2.0.0 の tombstone 行、body 付き soft-deleted 行はすべてそのまま読み書き・削除できる。

### 6.3 既定設定での安全性とコスト上限

既定の `query-batch-size = 512` では `MAX_STRONG_READS = 2048` である。論理操作数、物理 API 呼び出し数、消費 RCU は別の量として扱う。

- GSI の論理 Query 数とページ request 数は一致しない。Soft delete は既存の Live 行取得に加え、最高番号取得を 1 論理 Query として実行する。中間穴がある場合は削除済み番号取得をもう 1 論理 Query として実行する。Hard delete は既存の 1 論理 Query だけを使う。
- `getDeletedSequenceNumbersInRange` は `queryPages` で全ページを読む。例えば `queryBatchSize = 512`、4 KB 未満の項目が 513 件、filter 後の返却が 0 件なら、削除済み番号取得に少なくとも 2 request が必要である。最高番号取得を加えると少なくとも 3 request である。1 MB ページ上限や SDK の再送で物理 request 数はさらに増え得る。
- ポイント読み取りの `strongReads` は番号ごとの試行を数える。現在キーとレガシーキーが異なる場合、1 試行は 2 つの `GetItem` を発行し得る。再送なしで 2048 番号を読むと、最大 4096 `GetItem` である。JournalHead の論理読み取りとその再送はこの計算に含めない。
- 標準ストアのバッチは 1 request あたり最大 50 番号、最大 100 物理キーである。2049 番号に現在キーとレガシーキーの 2 キーがある場合、再送なしでは 41 `BatchGetItem` と 4098 処理キーになる。既定の独立上限は、8192 番号試行、8192 `BatchGetItem`、8192 処理キー、6144 バッチ再試行である。
- バッチケイパビリティを持たないカスタムドライバは番号ごとの読み取りを保持する。大規模履歴が `MAX_STRONG_READS` を超える場合は、誤って成功せず Phase 2 前に失敗する。
- 強い `GetItem` の 1 RCU という見積もりは、項目が 4 KB 以下の場合に限る。`BatchGetItem` は返却項目ごとの読み取り容量の合計を使う。GSI Query は論理 Query ではなく物理ページごとに容量を消費する。

Head 不在の空 ID に対する互換性の例外がある。以前は `head.enabled = true`、Head 不在、GSI 空、末尾差 64 超でも `0L` で成功した。この変更後は無変更のまま失敗する。末尾差 64 以下の空 ID は全件を確認して `0L` を返す。`toSequenceNr <= 0` の即時 `0L` は変えない。

`docs/known-gaps.md` の対象条件には、処理中断だけでなく、大規模先頭と Head 無効の広い末尾における正常停止も残る。

## 7. Quint 仕様による検証結果

`delete_gsi_lag.qnt`、`delete_gsi_lag_test.qnt`、`delete_gsi_lag_batch.qnt`、`delete_gsi_lag_batch_test.qnt` を `bash tools/quint-check-specs.sh` で検証する。乱数を使う run は証明ではなく、`ci-runs.txt` が指定する固定シードのサンプル結果である。

- 決定論的シナリオは基本モデル 17 本、物理コピーモデル 15 本の計 32 本が PASS。Head 不在の 64 相当の境界、中間穴と先頭探索の独立性、二重コピー、未処理キー、Unknown、各予算超過を含む。
- 修正設計 `Fixed`（`initFixedGuaranteed`、10,000 サンプル）では、I1〜I7 が除外なしで PASSし、Head 不在の fallback と範囲外失敗を含む 17 witness へ到達した。
- 修正設計 `Fixed` 全域（`init`、10,000 サンプル）では、`noLaggingLiveMissedDense`、`tombstoneAtTrueHighestDense`、I3〜I7 が PASSし、forward probe の 2 witness を含む指定 7 witness へ到達した。
- 物理コピーモデル（10,000 サンプル）では、I1〜I5、I7〜I11 に対応する 10 不変条件が PASSし、指定 9 witness へ到達した。
- 負の対照 17 実行はすべて期待どおり `[violation]` と `Invariant violated` で exit 1。基本モデルの 10 実行は現行不具合、Unknown の誤扱い、Head 不在、中間穴、各上限を検査する。物理コピーモデルの 7 実行は、未観測レガシーキー、未処理キー、独立した予算と再試行上限を検査する。

対象仕様の manifest 20 実行は、positive 3 実行と expected-violation 17 実行のいずれも宣言どおりの結果だった。
