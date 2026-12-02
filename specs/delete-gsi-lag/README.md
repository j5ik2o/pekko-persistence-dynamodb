# `delete-gsi-lag` Quint 仕様（PPD #1070）

## 概要

[j5ik2o/pekko-persistence-dynamodb#1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070)（「`deleteMessages` が、索引（GSI）にまだ出ていない行を消し残したまま成功を返す」）に対する修正設計の状態機械仕様である。設計の正本は `docs/design/ppd-1070-delete-gsi-lag.md` に置く。

## ファイル構成

| ファイル | 役割 |
| :--- | :--- |
| `delete_gsi_lag.qnt` | Head、末尾、中間穴、先頭の探索を検査する状態機械。修正版 `Fixed`、現行不具合と設計ミュータント、不変条件 9 `val`、witness 19 `val` を持つ |
| `delete_gsi_lag_test.qnt` | 上記モデルの決定論的シナリオ 17 本。Head 不在の fallback と失敗、中間穴ミュータント、先頭探索の非干渉を含む |
| `delete_gsi_lag_batch.qnt` | 現在キーとレガシーキーの物理コピー、有界 `BatchGetItem`、GSI 観測範囲に比例する確認枠と独立した探索・再試行予算を検査する状態機械。不変条件 10 `val`、witness 10 `val` を持つ |
| `delete_gsi_lag_batch_test.qnt` | 物理コピーとバッチ読み取りの決定論的シナリオ 19 本。二重コピー、未処理キー、Unknown、可視範囲と各予算の独立性、最高行を `Absent` にする負の対照を含む |
| `ci-runs.txt` | `tools/quint-check-specs.sh` が実行する `quint run` 一覧。固定シード、サンプル数、不変条件、witness、負の対照を指定する |

## 実物との対応

| Quint 要素 | 実物（Scala）の対応 |
| :--- | :--- |
| `st: int -> RowSt` | 番号ごとのベーステーブル状態（`Live` / `Soft` / `Tombstone` / `Absent`） |
| `store.current` / `store.legacy` | `JournalRowStore` が導出する現在キーとレガシーキーの物理行 |
| `visible` / `visibility` | `GetJournalRowsIndex` への結果整合伝播の有無 |
| `gsiQuery` | Soft: `getJournalRows` + `highestSequenceNrUpTo` / Hard: `getJournalRowsWithKeys` |
| `readHeadOk` / `readHeadMissing` / `readHeadFail` | `head.enabled = true` 時の `store.headSequenceNr(pid)`。Head 不在時は 64 以下の末尾を全件読み、64 を超える場合は変更前に失敗する |
| `probeStatic` / `probeForward` | `DeleteStrongRowReads.readRowForDeleteStrongly(pid, seqNr)` による番号ごとの強い読み取り |
| `batchRead` | `DeleteStrongRowBatchReads.readRowsForDeleteStrongly` による全導出キーの強いバッチ読み取り |
| `retryUnknown` / `batchReadWith` の再試行 | `Unknown` と未処理キーに対する上限付き再試行 |
| `failOnUnknownCap` / 各予算超過 action | 上限到達時にベーステーブルを変更せず失敗する経路 |
| `executeDelete` | Soft: `putJournalRows(allLive.map(_.withDeleted), withHead = false)` / Hard: `HardDeleteExecution.stream` |

## モデルの検査範囲と上限

- 基本モデルは `N = 5`、`LONG_FINITE = 8`、`UNBOUNDED = 99`、`TAIL_EXHAUSTIVE_LIMIT = 3`、`CONSECUTIVE_ABSENT_STOP = 2`、`MAX_STRONG_READS = 6`、`MAX_UNKNOWN_RETRIES = 2` を使う。`UNBOUNDED` は `Long.MaxValue` を表す。
- 物理コピーモデルは `N = 3`、1 バッチ最大 2 番号とする。本実装の 50 番号・100 物理キーを縮小したもので、現在キーとレガシーキー、キーごとの GSI 可視性、Unknown、未処理キーを生成する。
- GSI で観測した番号への初回読み取りは `visibleRangeAttempts` で数え、観測番号数を上限とする。未観測番号の探索と全再試行は従来の `sequenceAttempts` 上限を共有し、物理 request・番号ごとの Unknown・総バッチ再試行の上限も独立に維持する。処理済みキーは、観測番号の導出キー集合と固定の探索用上限に分けて検査する。
- `HighestRowAbsent` は全コピーを `Absent` にして成功する負の対照である。`tombstoneAtTrueHighest` は各コピーの適格性を `initialStore` で判定するため、最高行の誤削除を拒否し、初期状態が body 付き `Soft` のコピーは適格性検査の対象外にする。
- 基本モデルの `initFixedGuaranteed` は、有効な Head または末尾差が exhaustive limit 以下の完全探索を対象にする。Head 不在の fallback と、範囲外で変更せず失敗する経路も含む。
- `headEnabled == false` かつ末尾差が exhaustive limit を超える場合は、連続 2 件以上の `Absent` の先にある遅延行を残し得る。`noLaggingLiveMissedDense` と `tombstoneAtTrueHighestDense` は、この停止条件を除いた範囲を検査する。
- `NoInteriorHoleProbe` は中間穴だけを無効にし、先頭探索を維持する。決定論テストで、中間穴の再現と先頭探索への非干渉を分けて確認する。

## モデル化しないもの

- `TransactWriteItems` の競合再試行は `specs/hard-delete-highest/` が検査する。
- SDK の request rendering、item encoding、V1/V2 の応答変換は Scala テストが検査する。
- 64 を超える大規模プレフィックスの早期停止は Scala テストが検査する。基本モデルの `N = 5` ではこの領域を表せない。
- 実行中の別ノードからの並行書き込みは対象外である。Pekko Persistence は同一 `persistenceId` の書き込みと削除を直列化する。
- 異なる `PartitionKeyResolver` または `SortKeyResolver` の混在で導出できないキーは対象外である。

## 検証コマンド

```bash
bash tools/quint-check-specs.sh
```

## 更新ルール

`WriteJournalDaoImpl`、`DeleteDiscovery`、`JournalRowStore`、`DeleteStrongRowReads` の削除探索ロジック・上限・停止条件・失敗条件を変更する場合は、先にこの仕様を更新して `bash tools/quint-check-specs.sh` で全不変条件・witness・負の対照を再確認する。
