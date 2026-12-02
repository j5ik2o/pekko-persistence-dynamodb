# PPD #1009・#1020 2.x オプトイン非衝突 Resolver と移行案内 設計

対象は [j5ik2o/pekko-persistence-dynamodb#1009](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1009)（区切り文字を 2 つ以上含む `persistenceId` での保存キー衝突）および [j5ik2o/pekko-persistence-dynamodb#1020](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1020)（`state/state-base/.../PersistenceIdOps.scala:23-25` の正規表現メタ文字セパレータ不具合）である。

一次確認の基準コミットは `origin/main` の `14416afdc9426d6f6c028bd48b7dafdae435a037`（v2.0.0 公開後、`build.sbt` の `mimaPreviousVersion = "2.0.0"`）とする。

## 1. 目標と必須制約

本設計は PO 裁定の 4 制約を満たす 2.x 系向け実装計画を定める。

1. **既存保存データ互換・2.0.0 MiMa バイナリ互換を壊さない**: 既定の `PartitionKeyResolver`・`SortKeyResolver`・`TableNameResolver` の出力形式は 2.x で変えない。全 13 公開モジュールで対 2.0.0 の MiMa 非互換を 0 件に保つ。
2. **Journal・Snapshot・State 横断でオプトイン非衝突 Resolver を揃える**: 1.4.0 で Journal と Snapshot に導入済みの `PlainText*` Resolver 群と整合するオプトイン Resolver を State にも追加し、3 プラグイン横断の非衝突性と移行案内を整備する。
3. **`#1020` を既存正常入力の出力不変を保って解消する**: `state/state-base/.../PersistenceIdOps.scala:23-25` で正規表現メタ文字（`.` や `+` 等）をセパレータに設定した場合の例外失敗を解消しつつ、2.0.0 までに書き込み成功していた既存 State 行のキーを 1 バイトも変えない。
4. **3.0 向け既定切替の切り出し要件を明記する**: `#1009` を閉じる前に起票する 3.0 向け別 issue の対象範囲とゲート条件を定義する。

## 2. 現状の一次確認（`origin/main` `14416afd`）

| モジュール | 既定 Resolver | 既存のオプトイン `PlainText*` | 既存ギャップ |
| :--- | :--- | :--- | :--- |
| `journal-base` | `PartitionKeyResolver$PersistenceIdBased` / `SortKeyResolver$PersistenceIdWithSeqNr` | 導入済み（`PlainTextPersistenceIdBased` / `PlainTextPersistenceIdWithSeqNr`、`legacy-keys-enabled` 対応） | 1.4.0 から「実験的」表記のまま。ScalaCheck による任意入力 PBT が未導入 |
| `snapshot-base` | `PartitionKeyResolver$PersistenceIdBased` / `SortKeyResolver$PersistenceIdWithSeqNr` | 導入済み（`PlainTextPersistenceIdBased` / `PlainTextPersistenceIdWithSeqNr`、`legacy-keys-enabled` 対応） | 同上 |
| `state-base` | `PartitionKeyResolver$PersistenceIdBased` / `SortKeyResolver$PersistenceIdBased` / `TableNameResolver$Config`（および `TableNameResolver$Prefix`） | **未導入** | `state/.../PersistenceIdOps.scala:23-25` が `value.split(separator)` の正規表現分割のまま。`PlainTextPersistenceIdBased` と `PlainTextPrefix` が不在。`state/reference.conf` と `customize.md` に `persistence-id-separator` と移行案内の記載がなく、`customize.md:1049` に `journal.PartitionKeyResolver.PersistenceIdBased` の誤記がある |

確認済みの重要事実:

- `base/base/.../model/PersistenceIdKeyParts.scala` はリテラル先頭分割 `split(persistenceId, separator)`、2,048 UTF-8 バイト上限付き `partitionKey(prefix, shard)`、1,024 UTF-8 バイト上限付き `sortKey(body, sequenceNumber)` を既に提供している。
- `state/state-base/.../schema/StateTableSpec.scala:65` の通り、State テーブルにはセカンダリインデックスが存在しない（`indexes = Vector.empty`）。`StateStore.get` は `(pkey, skey)` への直接 `GetItem` で読み取るため、`pkey` が 1 バイトでも変わると既存行は読めなくなる。
- `state/state-base/.../SortKeyResolver.scala` の既定 `SortKeyResolver$PersistenceIdBased` は `SortKey(persistenceId.asString)` を返し、`separator` を参照しないため既に全 `persistenceId` で単射である。

## 3. 対象変更ファイル・新規クラス・設定キー・公開 API 互換

### 3.1 新規クラスと設定キー

新しい設定キーは追加しない。既存の `persistence-id-separator`（既定 `"-"`）・`partition-key-resolver-class-name`・`sort-key-resolver-class-name`・`table-name-resolver-class-name`（State のみ）・`legacy-keys-enabled`（Journal・Snapshot のみ）をそのまま使う。

| モジュール | 新規公開クラス（FQCN） | 役割 |
| :--- | :--- | :--- |
| `state-base` | `com.github.j5ik2o.pekko.persistence.dynamodb.state.PartitionKeyResolver$PlainTextPersistenceIdBased` | `PersistenceIdKeyParts.split` で先頭区切り文字の直前を `prefix` として抽出し、`PersistenceIdKeyParts.partitionKey(prefix, shard)` で 2,048 UTF-8 バイト以内の `pkey` を生成する |
| `state-base` | `com.github.j5ik2o.pekko.persistence.dynamodb.state.TableNameResolver$PlainTextPrefix` | `PersistenceIdKeyParts.split` で抽出した非空 `prefix` をテーブル名として返し、区切り文字なしまたは空 `prefix` の場合は `pluginConfig.tableName` へフォールバックする |

State の `SortKeyResolver` には新規クラスを追加しない。既定の `state.SortKeyResolver$PersistenceIdBased`（`skey = persistenceId.asString`）は区切り文字に依存せず単射であり、既存行の `skey` と完全一致するためである。なお DynamoDB のソートキー上限（1,024 UTF-8 バイト）を超える `persistenceId` の扱いは既知制約として文書化し、3.0 向け論点へ送る（State の `skey` は数字終端でないため、`#h1#...#` ハッシュ化では既存短 ID との非衝突と無変更互換を同時に満たせないため）。

`state.PartitionKeyResolver` 内部には `journal`・`snapshot` と同じ `private[state]` ヘルパ（`shardOf`・`persistenceIdBased`・`legacyPersistenceIdBased`）を置き、シャード計算とハッシュ化を 3 プラグインで統一する。

### 3.2 対象変更ファイル一覧（実装フェーズ）

本番ソース・設定:

- `state/state-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/state/PersistenceIdOps.scala`
- `state/state-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/state/PartitionKeyResolver.scala`
- `state/state-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/state/TableNameResolver.scala`
- `state/state-base/src/main/resources/reference.conf`
- `journal/journal-base/src/main/resources/reference.conf`
- `snapshot/snapshot-base/src/main/resources/reference.conf`

ビルド・公開 API ベースライン:

- `build.sbt`（`base`・`journal-base`・`snapshot-base`・`state-base` の `% Test` 依存に `scalacheck-1-17` を追加。公開 POM への影響なし）
- `schema-check/public-api-baseline.txt`（`ApiBaseline` で再生成。純粋な追加のみ、削除 0 件）

テスト:

- `base/base/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/model/PersistenceIdKeyPartsPropertySpec.scala`（新規）
- `journal/journal-base/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/PlainTextKeyResolverPropertySpec.scala`（新規）
- `snapshot/snapshot-base/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/snapshot/PlainTextKeyResolverPropertySpec.scala`（新規）
- `state/state-base/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/state/StateKeyResolverPropertySpec.scala`（新規）
- `state/state-v1`・`state/state-v2` の既存結合スイート（`DynamoDBStateV1SyncSpec` / `DynamoDBStateV2SyncSpec` 等）または新規統合テストで DynamoDB Local 上の `.`・`+`・`|` セパレータおよび `PlainTextPersistenceIdBased` 読み書きを確認（新規 Docker スイートを増やす場合は `AGENTS.md` の Docker cost 表も同期更新する）

ドキュメント:

- `docs/src/sphinx/customize.md`（State のオプトイン Resolver・`persistence-id-separator`・新規利用と既存テーブル移行案内の追記、1049 行の `journal.` 誤記修正）
- `docs/src/sphinx/release-notes.md`（次期 2.x 節への追記案）

### 3.3 公開 API 互換（MiMa 対 2.0.0 で 0 非互換）

- 変更する既存公開クラスは `state.PersistenceIdOps`・`state.PartitionKeyResolver`（companion object）・`state.TableNameResolver`（companion object）の 3 箇所のみである。
- 既存クラス名・コンストラクタ・public メソッド（`hasHyphen`・`prefix`・`body`・`resolve`）のシグネチャは一切変えない。
- 新規クラスは companion object 内への `final class` 追加のみとする。
- `journal/journal-base/.../PersistenceIdOps.scala` および `snapshot/snapshot-base/.../PersistenceIdOps.scala` は変更しない（`KeyMigration` と `legacy-keys-enabled` が 1.3.0 失敗ケースを `None` として扱う契約を保つため）。
- 検証コマンド: `MISE_JAVA_VERSION=temurin-17 sbt -batch mimaReportBinaryIssues` および `MISE_JAVA_VERSION=temurin-17 sbt -batch "++3.6.4; mimaReportBinaryIssues"` がフィルタ追加なしで 0 非互換となること、および `schema-check/test`（`ApiCompatibilitySpec`・`FactoryClassReferenceSpec`・`DocsConfigDriftSpec`）が通ることを確認する。

## 4. `#1020` の修正詳細と既存入力の後方互換

### 4.1 単純な `Pattern.quote` 置換が 2.x で既存データを壊す根拠

`state/state-base/.../PersistenceIdOps.scala:23-25` は現在次の実装になっている。

```scala
private def splits: Option[Seq[String]] = if (hasHyphen) Some(value.split(separator)) else None
def prefix: Option[String]              = splits.map(_(0))
def body: Option[String]                = splits.map(_(1))
```

これを無条件に `value.split(Pattern.quote(separator))` へ書き換えると、現行 `value.split(separator)` が例外を投げずに値を返していたセパレータで既存 State 行の `pkey` が変わる。

| `persistence-id-separator` | 例となる `persistenceId` | 2.0.0 の `prefix` | 無条件 `Pattern.quote` の `prefix` | 既存 State 行への影響 |
| :--- | :--- | :--- | :--- | :--- |
| `\|`（Pekko Typed 既定） | `UserAccount\|01ABC` | `Some("U")` | `Some("UserAccount")` | `pkey` が変わり `GetItem` で既存行が読めなくなる |
| `$` | `Order$1` | `Some("Order$1")` | `Some("Order")` | 同上 |
| `^` | `Order^1` | `Some("Order^1")` | `Some("Order")` | 同上 |
| `-+` / `a.` 等の複数文字正規表現 | `Xa.1ab2` | 正規表現マッチ結果 | リテラル先頭分割結果 | 該当 ID の `pkey` が変わり読めなくなる |

State にはセカンダリインデックスが無いため、`pkey` 変化は既存データの不可視化（事実上のデータ喪失）につながる。

### 4.2 採用する修正: 例外発生時限定のリテラル分割フォールバック

`state/state-base/.../PersistenceIdOps.scala` では、現行 `value.split(separator)` が例外なく要素を返せる入力の出力を 1 バイトも変えず、例外を送出していた入力に限定して `PersistenceIdKeyParts.split(self, separator)` へフォールバックする。

```scala
final class PersistenceIdOps(self: PersistenceId, separator: String) {
  private def value      = self.asString
  def hasHyphen: Boolean = value.contains(separator)

  private def legacyElement(index: Int): Option[String] =
    try Some(value.split(separator)(index))
    catch {
      case _: PatternSyntaxException | _: ArrayIndexOutOfBoundsException => None
    }

  def prefix: Option[String] =
    if (!hasHyphen) None
    else legacyElement(0).orElse(PersistenceIdKeyParts.split(self, separator).map(_._1))

  def body: Option[String] =
    if (!hasHyphen) None
    else legacyElement(1).orElse(PersistenceIdKeyParts.split(self, separator).map(_._2))
}
```

この方式で保証される性質:

1. **既存正常入力の 100% 出力不変**: `"-"`・`"_"`・`"::"`・`"|"`・`"$"`・`"^"`・`""` 等を含め、2.0.0 で `prefix` または `body` が例外なく返っていた全入力は `legacyElement` が `Some(...)` を返すため、出力が 1 バイトも変わらない。
2. **`#1020` の全例外ケースの解消**: `"."`（`ArrayIndexOutOfBoundsException`）、`"+"`・`"*"`・`"?"`・`"("`・`")"`・`"["`・`"{"`・`"\\"`（`PatternSyntaxException`）、および `"-"` のみの ID や `"A-"` に対する `body` 参照が例外を出さず、`PersistenceIdKeyParts.split` によるリテラル分割結果を返す。これらはいずれも 2.0.0 で書き込みに失敗していたため、既存行が存在しない。
3. **空セパレータ `""` の境界動作**: `"a"` に対する `body` のみ従来 `ArrayIndexOutOfBoundsException` だったが、`PersistenceIdKeyParts.split(self, "")` は `None` を返し例外を出さない。
4. **`|` 等の綺麗な分割はオプトイン Resolver で提供**: `|`・`$`・`^` 等を含めて全入力をリテラル先頭分割したい利用者は `state.PartitionKeyResolver$PlainTextPersistenceIdBased` および `state.TableNameResolver$PlainTextPrefix` を選択する。

なお `TableNameResolver$Prefix` は `persistenceId.prefix.getOrElse(pluginConfig.tableName)` を呼ぶため、`.` や `+` の例外ケースは自動的に解消され、`|` 等で既に動いていたテーブル名は変わらない。

## 5. 不変条件と PBT（ScalaCheck）性質（除外なし）

全性質で `persistenceId` と `separator` の適用範囲を狭めない。

### 5.1 入力ドメイン（除外なし）

- `persistenceId`: `PersistenceId` の全許容域（長さ 1〜2,048 文字）。区切り文字 0 個・1 個・2 個以上、連続区切り、先頭/末尾区切り、マルチバイト UTF-8、`#h1#` や `#` を含むリテラル文字列、正規表現メタ文字を含む文字列をすべて生成器に含める。
- `separator`: 任意の `String`（空文字 `""`、`"-"`, `"|"`, `"."`, `"+"`, `"*"`, `"?"`, `"("`, `")"`, `"["`, `"]"`, `"{"`, `"}"`, `"\\"`, `"$"`, `"^"`, `"::"`, `"-+"`, `"a."`, マルチバイト文字列、ランダム文字列）。
- `sequenceNumber`: `SequenceNumber` の全許容域（`0L`〜`Long.MaxValue`）。
- `shardCount`: 正の整数（`1`〜`1024`、既定 `64` を含む）。

### 5.2 検証する不変条件

| ID | 対象 | 性質（不変条件） |
| :--- | :--- | :--- |
| P1 | Journal `PlainText*` | 任意の `separator`・`shardCount` 固定下で、`(pid1, seq1) != (pid2, seq2)` ならば `(pkey1, skey1) != (pkey2, skey2)`（単射性） |
| P2 | Snapshot `PlainText*` | 任意の `separator`・`shardCount` 固定下で、`(pid1, seq1) != (pid2, seq2)` ならば `(pkey1, skey1) != (pkey2, skey2)`（単射性） |
| P3 | State `PlainTextPersistenceIdBased` + 既定 `SortKeyResolver$PersistenceIdBased` | 任意の `separator`・`shardCount` で例外を送出せず、`pid1 != pid2` ならば `(pkey1, skey1) != (pkey2, skey2)`（単射性） |
| P4 | State `TableNameResolver$PlainTextPrefix` | 任意の `pid`・`separator` と非空 `tableName` に対し例外を送出せず非空の `TableName` を返す。さらに抽出された `prefix`（またはフォールバック先の `tableName`）が DynamoDB テーブル名規約（`^[a-zA-Z0-9_.-]{3,255}$`）を満たすドメイン内では、返却される `TableName` も同規約を満たす（規約外の文字や 3 文字未満・255 文字超の `prefix` を与える場合は `TableNameResolver$Prefix` と同じく呼び出し側責任） |
| P5 | DynamoDB キー長上限 | Journal・Snapshot の `PlainText*` は常に `utf8Bytes(pkey) <= 2048` かつ `utf8Bytes(skey) <= 1024`。State の `PlainTextPersistenceIdBased` は常に `utf8Bytes(pkey) <= 2048` |
| P6 | 3 プラグイン横断 `pkey` 一致 | 同一の `(pid, separator, shardCount)` に対し、Journal・Snapshot・State の `PlainTextPersistenceIdBased` が返す `pkey.asString` は完全一致する |
| P7 | 同一 ID 内の整合性 | Journal・Snapshot の `PlainText*` で、同一 `pid` の任意の `seq1, seq2` に対し `pkey` が一致し、`skey` のハッシュ形式有無（`#h1#` 接頭辞）も一致する |
| P8 | `#1020` 後方互換（`state.PersistenceIdOps`） | 任意の `(pid, separator)` に対し、`hasHyphen = value.contains(separator)` ガードを含む旧 `prefix`（または `body`）メソッド全体が例外なく値を返した全入力（`hasHyphen == false` で `None` を返す入力、および `separator = ""` で `contains("") == true` かつ要素 `0`/`1` が存在する入力を含む）で新実装の出力が完全一致し、旧実装が例外を送出した全入力（`separator = ""` かつ 1 文字 ID の `body` を含む）で新実装が例外なく `PersistenceIdKeyParts.split` と一致する値を返す |
| P9 | 非衝突既存 ID のバイト不変性 | 正規表現メタ文字を含まない `separator` かつ区切り文字 0 個、または区切り文字 1 個（末尾除く）かつ上限長以内の `pid` について、Journal・Snapshot・State の `PlainText*` は既定 Resolver と 1 バイトも変わらないキーを返す |

単射性（P1・P2）が成り立つ構造的根拠:

- 区切り文字を含む ID の `pkey` は常に `"-"` を含む（`${prefix}-${shard}` または `#h1#${sha256}-${shard}#`）。区切り文字を含まない ID の `pkey` は 40 桁数字の `${shard}` のみで `"-"` を含まないため、両集合は `pkey` だけで完全に分離される。
- ハッシュ化キーは常に `"#"` で終わり、平文キーは常に数字（40 桁シャードまたは 19 桁シーケンス番号）で終わるため、平文 ID が `#h1#...` を含んでもハッシュ化キーと衝突しない。
- 区切り文字を含む ID では `prefix + separator + body == persistenceId` かつ `prefix` が `separator` を含まないため、`(prefix, body)` の組から `persistenceId` が一意に復元される（2,048 B / 1,024 B 超過時は SHA-256 による暗号学的単射）。

## 6. 既存保存データからの移行案内

### 6.1 新規利用（空テーブルから開始する場合）

3 プラグインすべてで最初からオプトイン `PlainText*` Resolver を選択し、Journal と Snapshot では `legacy-keys-enabled = false` を設定する（旧キー行が存在しないため、削除・更新時の余分な条件付きリクエストを抑止できる）。

```hocon
j5ik2o {
  dynamo-db-journal {
    # Pekko Typed を使う場合は "|" に統一する（テーブル作成後に変更しない）
    persistence-id-separator = "-"
    partition-key-resolver-class-name = "com.github.j5ik2o.pekko.persistence.dynamodb.journal.PartitionKeyResolver$PlainTextPersistenceIdBased"
    sort-key-resolver-class-name = "com.github.j5ik2o.pekko.persistence.dynamodb.journal.SortKeyResolver$PlainTextPersistenceIdWithSeqNr"
    legacy-keys-enabled = false
  }
  dynamo-db-snapshot {
    persistence-id-separator = "-"
    partition-key-resolver-class-name = "com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.PartitionKeyResolver$PlainTextPersistenceIdBased"
    sort-key-resolver-class-name = "com.github.j5ik2o.pekko.persistence.dynamodb.snapshot.SortKeyResolver$PlainTextPersistenceIdWithSeqNr"
    legacy-keys-enabled = false
  }
  dynamo-db-state {
    persistence-id-separator = "-"
    partition-key-resolver-class-name = "com.github.j5ik2o.pekko.persistence.dynamodb.state.PartitionKeyResolver$PlainTextPersistenceIdBased"
    # TableNameResolver$Prefix を使う場合のみ以下を指定する
    # table-name-resolver-class-name = "com.github.j5ik2o.pekko.persistence.dynamodb.state.TableNameResolver$PlainTextPrefix"
  }
}
```

### 6.2 既存テーブルからの移行

#### Journal・Snapshot

Journal と Snapshot の既定 Resolver（`PersistenceIdBased`・`PersistenceIdWithSeqNr`）は 1.3.0 互換契約（`KeyMigration` および `legacy-keys-enabled`）を保つため変更していない。そのため、`.`・`+`・`*`・`[`・`(`・`\` 等の正規表現メタ文字を `persistence-id-separator` に設定した場合、既定 Resolver では引き続き例外が発生する。正規表現メタ文字のセパレータや区切り文字 2 個以上の `persistenceId` を安全に使うには、以下の手順で `PlainTextPersistenceIdBased`・`PlainTextPersistenceIdWithSeqNr` へオプトインする。

1. PITR 等でテーブルのバックアップを取得する。
2. 対象テーブルへ書き込む全アプリケーションノードを停止する。
3. 設定を `PlainTextPersistenceIdBased`・`PlainTextPersistenceIdWithSeqNr` へ切り替え、`legacy-keys-enabled = true`（既定）のままとする。
4. `JournalKeyMigration`（`journal-v2`）と `SnapshotKeyMigration`（`snapshot-v2`）を dry-run で実行し、移動対象行と衝突有無を確認する。移動対象が 0 件であれば移行実行は不要である。
5. 移動対象がある場合は `--execute --writers-stopped` を実行し、続いて `--verify` が時間をおいて 2 回一致することを確認する（GSI 反映遅れ対策。DAX 併用時はキャッシュを破棄する）。
6. アプリケーションを再開する。
7. `--verify` で旧キー行が 0 件であることを確認した後、`legacy-keys-enabled = false` へ切り替える。

#### State

State テーブルには `persistence-id` セカンダリインデックスがなく、`KeyMigration` ツールも用意していない。既存テーブルの条件に応じて次の 3 ケースに分かれる。

1. **非正規表現セパレータ（既定 `"-"`・`"_"`・`"::"` 等）のみを使用していたテーブル**: 区切り文字が 2 個以上ある `persistenceId` でも `prefix`（先頭区切り文字の直前）は変わらないため、`prefix` が 2,007 UTF-8 バイトを超える ID が無ければ `pkey`・`skey` は 1 バイトも変わらない。データ移行なしで `state.PartitionKeyResolver$PlainTextPersistenceIdBased` へ切り替えられる。
2. **`.`・`+`・`(` 等の例外発生セパレータを設定していたテーブル**: 改行文字を含まない ID で区切り文字を含むものはこれまで書き込みに失敗していたため既存行が存在せず、本修正の適用または `PlainTextPersistenceIdBased` への切替をそのまま行える。ただしセパレータが `.` の場合、正規表現の `.` は改行文字（`\n`・`\r`・`\u0085`・`\u2028`・`\u2029`）に一致しないため、改行文字を含む ID（例: `"\nA.foo"`）では旧実装でも行が書き込まれている（旧 prefix `"\n"` に対して新 prefix `"\nA"`）。改行文字を含む ID が存在するテーブルでは、下のケース 3 と同様にオフライン移行が必要になる。
3. **`|`・`$`・`^`・`-+`・`a.` 等、2.0.0 で正規表現分割により別 `prefix` が書き込まれていたテーブル**: `PlainTextPersistenceIdBased` へ切り替えると既存行の `pkey` が変わり、`GetItem` で読めなくなる。State は `skey = persistenceId.asString` のためキー衝突は起きない。既存テーブルをそのまま維持する場合は既定の `PartitionKeyResolver$PersistenceIdBased`（および `TableNameResolver$Prefix`）を継続利用する。`PlainTextPersistenceIdBased` へ移行する場合は、アプリケーション停止後にテーブル全件 Scan で旧 `pkey` 行を新 `pkey` へ移し替えるオフライン移行または新テーブルへの切替を行う。さらに `TableNameResolver$Prefix` から `TableNameResolver$PlainTextPrefix` へも切り替える場合、移行先のテーブル名自体が変わるケースがある（例: セパレータ `-+`、ID `north-store-+1` では旧テーブル `north`・新テーブル `north-store`）。この場合は旧テーブル内の `pkey` 移行だけでなく、移行先テーブルの作成およびテーブル間の行移動が必要になる。

## 7. 3.0 向け別 issue に切り出す内容案

`#1009` を閉じる前に、次の要件を含む 3.0 向け issue を切り出す。

1. **既定 Resolver の切替**: Journal・Snapshot・State の既定設定を `PlainText*` 系（リテラル先頭分割・バイト長上限付き）へ切り替える。
2. **レガシー互換実装と設定の整理**: 1.3.0 / 2.x 既定の正規表現分割 Resolver と `PersistenceIdOps` の正規表現 `String.split` パスを廃止または明示的なレガシークラスへ分離し、`legacy-keys-enabled` の既定値見直し（`false` 化または廃止）を行う。
3. **AWS 実測ゲートと State 移行ツールの要否決定**: DynamoDB Local のみで検証済みの `JournalKeyMigration`・`SnapshotKeyMigration` を AWS 実環境の DynamoDB / DAX で実測する。`|` 等の既定 Resolver 利用者向けに `StateKeyMigration` を 3.0 前に提供するか、オフライン手順のみとするかを決定する。
4. **State `SortKeyResolver` の 1,024 UTF-8 バイト上限対応の検討**: 3.0 の破壊的変更枠で、1,024 UTF-8 バイトを超える `persistenceId` を安全に格納できるエンコード方式（既存短 ID との非衝突を含む）を導入するかを判断する。
5. **段階アップグレード手順の明文化**: 2.x で `PlainText*` 移行と `--verify` を完了してから 3.0.0 へ上げる手順と、3.0.0 リリースノートの破壊的変更一覧を整備する。

## 8. 破壊的変更リスクに関する明示事項（PO 裁定 #4）

- **既存データ破壊の回避**: `#1020` で `state/.../PersistenceIdOps.scala` を単純に `Pattern.quote` へ置き換えると、`|`・`$`・`^`・`-+`・`a.` 等を使っていた既存 State 行が読めなくなる。4.2 節の例外時限定フォールバックと 3.1 節のオプトイン `PlainText*` Resolver の組み合わせにより、既存データ破壊を 0 件に抑えて解消する。
- **公開 API 破壊の回避**: 新規クラス追加と既存メソッド内部実装の安全なフォールバックに閉じるため、対 2.0.0 の MiMa 非互換は 0 件で実現できる。
