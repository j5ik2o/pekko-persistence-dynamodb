# `delete-gsi-lag` Quint 仕様（PPD #1070）

## 概要

[j5ik2o/pekko-persistence-dynamodb#1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070)（「`deleteMessages` が、索引（GSI）にまだ出ていない行を消し残したまま成功を返す」）に対する修正設計の状態機械仕様である。設計の正本は `docs/design/ppd-1070-delete-gsi-lag.md` に置く。

## ファイル構成

| ファイル | 役割 |
| :--- | :--- |
| `delete_gsi_lag.qnt` | 状態機械本体（修正版 `Fixed`、現行不具合再現 `CurrentGsiOnly` + 設計ミュータント 7 種の計 8 ミュータント、不変条件 9 `val`、witness 17 `val`、SoftMode の分割 GSI 読み取り・中間追いつきモデルを含む） |
| `delete_gsi_lag_test.qnt` | 決定論的シナリオテスト 11 本（Shape A 末尾ラグ、Shape B 中間穴ラグ、hard delete tombstone、soft 行保護、`JournalHead` 上限、forward probe、head 読み失敗、現行不具合再現、範囲外不変、分割 GSI 読み取りアンカー捕捉、未確認アンカー見落としミュータント再現） |
| `ci-runs.txt` | `tools/quint-check-specs.sh` が実行する `quint run` 一覧（固定シード・サンプル数・不変条件・witness・負の対照 9 本） |

## 実物との対応

| Quint 要素 | 実物（Scala）の対応 |
| :--- | :--- |
| `st: int -> RowSt` | DynamoDB ベーステーブルの strongly consistent な真の状態（`Live` / `Soft` / `Tombstone` / `Absent`） |
| `visible: int -> bool` | `GetJournalRowsIndex`（GSI）への結果整合伝播の有無 |
| `gsiQuery` | Soft: `getJournalRows(pid, toSequenceNr, deleted = false)` + `highestSequenceNrUpTo(pid, toSequenceNr)` / Hard: `getJournalRowsWithKeys(pid, toSequenceNr)` |
| `readHeadOk` / `readHeadFail` | `head.enabled = true` 時の `store.headSequenceNr(pid)`（`JournalHead` への `ConsistentRead = true` GetItem） |
| `probeStatic` / `probeForward` | `DeleteStrongRowReads.readRowForDeleteStrongly(pid, seqNr)`（ベーステーブルへの `ConsistentRead = true` GetItem） |
| `retryUnknown` | `Unknown` を返した番号に対する上限付き再試行（`MAX_UNKNOWN_RETRIES`） |
| `failOnUnknownCap` / `failOnBudgetCap` | 上限到達時にベーステーブルを変更せず失敗終了（`DeleteMessagesFailure`） |
| `executeDelete` | Soft: `putJournalRows(allLive.map(_.withDeleted), withHead = false)` / Hard: `HardDeleteExecution.stream`（真の最大番号へ tombstone を残し下位を削除） |

## モデルの検査範囲・上限とモデル化しないもの

- **検査ドメイン**: `N = 5`（シーケンス番号 `1..5`）、`LONG_FINITE = 8`（`N` を超える有限 `toSeq`）、`UNBOUNDED = 99`（`Long.MaxValue` 相当）、`TAIL_EXHAUSTIVE_LIMIT = 3`、`CONSECUTIVE_ABSENT_STOP = 2`、`MAX_STRONG_READS = 6`、`MAX_UNKNOWN_RETRIES = 2`。
- **モデル化しないもの**:
  - 物理キーの複数コピー（current key + legacy key）と `TransactWriteItems` の競合再試行（`specs/hard-delete-highest/` で検証済み）。
  - `PREFIX_EXHAUSTIVE_LIMIT`（=64）を超える大規模プレフィックスに対する `Soft`/`Tombstone`・連続 `Absent` 即停止最適化（`N = 5 < 64` のため本モデルでは先頭プレフィックスを全件確認する。大規模プレフィックス即停止は Scala の単体テストで検証する）。
  - 実行中に別ノードから並行書き込みが発生するケース（Pekko Persistence は同一 `persistenceId` の書き込みと削除を直列化する）。
  - 異なる `PartitionKeyResolver` / `SortKeyResolver` 混在による導出不能キー（`docs/known-gaps.md` L24 と同じ前提外）。
- **`headEnabled == false` かつ `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT` の境界**:
  - `initFixedGuaranteed`（`headEnabled == true` または `toSeq - gsiMax <= TAIL_EXHAUSTIVE_LIMIT`）では、全 7 不変条件（`noLaggingLiveMissed`・`tombstoneAtTrueHighest` を含む）が**除外なし**で成立する。
  - `headEnabled == false` かつ `toSeq - gsiMax > TAIL_EXHAUSTIVE_LIMIT`（`Long.MaxValue` に限らず、`toSeq - gsiMax > 64` となる有限 `toSeq` を含む）の場合のみ、`gsiMax` より後に `CONSECUTIVE_ABSENT_STOP` 個以上の連続 `Absent`（シリアライズ拒否等の欠番）を挟んだ先の遅延行は forward probe が手前で停止し得る（`noLaggingLiveMissedDense`・`tombstoneAtTrueHighestDense` で境界を明示し全域検査する）。

## 検証コマンド

```bash
bash tools/quint-check-specs.sh
```

## 更新ルール

`WriteJournalDaoImpl`、`DeleteDiscovery`、`JournalRowStore`、`DeleteStrongRowReads` の削除探索ロジック・上限・停止条件・失敗条件を変更する場合は、先にこの仕様を更新して `bash tools/quint-check-specs.sh` で全不変条件・witness・負の対照を再確認する。
