# PPD 2.0.0（Pekko 2.0 移行）残り工程の棚卸し・小段分割実行計画

- 作成日: 2026-12-01
- 対象リポジトリ: `j5ik2o/pekko-persistence-dynamodb`
- 基準コミット: `origin/main` `8e53c363`（[j5ik2o/pekko-persistence-dynamodb#1077](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1077) マージ済み）
- 参照した一次資料:
  - 現行 `origin/main` ソース・ビルド・CI・テスト・`docs/known-gaps.md`
  - 既マージ済みの先行段 PR 群（[j5ik2o/pekko-persistence-dynamodb#1066](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1066)〜[#1077](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1077)）および本計画書に転記した小段 2a〜5c の受け入れ条件・固定例

## 1. 目標と完了条件（Done means）

項目 652（PPD 2.0.0：Pekko 2.0 だけに上げる）の完了条件:

> PPD 2.0.0（Pekko 2.0、Scala 2.13/3、Java 17 以上）が新しい TCK の必須 4 つ・区切ったリプレイの試験・MiMa（互換が切れることを本文に）を通っていつもの経路で公開された。

制約:
- 既存の保存データ形式（行属性・キー・proto・シリアライザ）を変えない。
- 1.5.0 で告知済みの約束（`queue-overflow-strategy = "dropnew"` は 2.0.0 でも同じ意味で設定変更不要、文案 A）を守る。
- すべての必須小段は相対規模 8 以下（基準: [j5ik2o/pekko-persistence-dynamodb#1049](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1049) = 1、目盛り `1・2・3・5・8`）とし、各小段が独立に PR として CI を通せる構成とする。
- テスト・設計・文書は Antigravity が担当し、製品コード・ビルド・CI 実装は OpenCode が担当する。

---

## 2. 現在地の棚卸し（`origin/main` `8e53c363` 時点）

### 2.1 完了済みの段・関連 PR

| 段 / 件名 | PR / コミット | `origin/main` での実物確認 |
|:--|:--|:--|
| MiMa 1.5.0 基準化 | [j5ik2o/pekko-persistence-dynamodb#1066](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1066) (`9b747b76`) | `build.sbt:87` `mimaPreviousVersion = "1.5.0"` |
| `check:aislop` 必須化 | [j5ik2o/pekko-persistence-dynamodb#1067](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1067) (`7853ab1b`) | `.github/workflows/ci.yml` `aislop` ジョブ＋`required` 検証済み |
| 段 1（`dropnew` 型移行・負の `queue-buffer-size` 拒否・PBT） | [j5ik2o/pekko-persistence-dynamodb#1068](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1068) (`7f9c56b3`) | `QueueOverflowStrategy`（`DropNew.pekkoDropNew` 隔離済み）、`WriteJournalDaoImpl.OfferQueue`、`build.sbt:211-248` の `journal-base` MiMa filter 6 件、`WriteJournalDaoQueueModelSpec`、`QueueBufferSizeConfigSpec` |
| 段 4（`replay-batch-refresh-interval` 回復停止修正 `Gall`） | [j5ik2o/pekko-persistence-dynamodb#1069](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069) (`b12970e2`) | `DaoSupport`、`StrongRowReads`、`ReplayLoopSpec`、`ReplayRefreshRecoverySpec`、`ReplayRefreshRecoveryV1Spec`、`DynamoDBJournalV2SyncRefreshSpec`、`specs/windowed-replay/` |
| 段 4b-1（物理削除墓石の下ごしらえ・空範囲成功・WARN） | [j5ik2o/pekko-persistence-dynamodb#1073](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1073) (`d216e6e3`) | `HardDeleteTombstone`、`HardDeleteExecution`、`WriteJournalDaoImpl` |
| Quint 定期・手動実行 | [j5ik2o/pekko-persistence-dynamodb#1074](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1074) (`511f94a1`) | `.github/workflows/quint-scheduled.yml` |
| 段 4b-2（物理削除・最高番号保持・one-attempt lower delete・hard delete TCK 4 本） | [j5ik2o/pekko-persistence-dynamodb#1077](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1077) (`8e53c363`) | `DynamoDBJournalV1HardDelete{Sync,Async}Spec`、`DynamoDBJournalV2HardDelete{Sync,Async}Spec`、`specs/hard-delete-highest/`、`AGENTS.md` Docker cost 45 スイート |

### 2.2 OPEN 中の PR と依存関係

| PR / ブランチ | 内容 | 残り小段への影響とマージ要否 |
|:--|:--|:--|
| [j5ik2o/pekko-persistence-dynamodb#1078](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1078) (`origin/chore/ppd-aislop-check-v8`) | `aislop-check-v8` への追従（`.github/workflows/ci.yml` `aislop` ジョブ +1 行、`.github/workflows/tools-tests.yml` `expected=366→367`、`scripts/aislop-check-*`、`tools/tests/test_aislop_*.py`） | **小段 2a のハード依存ではない**。ただし小段 2a でも `ci.yml` と `tools-tests.yml`（`expected` 件数）を触るため、#1078 を先にマージすると `tools-tests.yml` の 1 行競合を避けられる。 |
| [j5ik2o/pekko-persistence-dynamodb#1079](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1079) (`origin/feat/ppd-200-custom-sdk-factory`) | 独自 SDK builder / HTTP customizer SPI 6 キー追加（`base/base`, `base-v1`, `base-v2`, `reference.conf`, `customize.md`, `release-notes.md`, 試験）。新設ヘルパは `private[dynamodb]` で `schema-check/public-api-baseline.txt` と MiMa への影響は 0 件 | **小段 2a・2b・3 のハード依存ではない**（先にマージされれば小段 2a/2b の JDK 17/21/25・Pekko 2.0 CI で SPI 試験も自動検証される）。**小段 5b（2.0.0 文書・リリースノート）は #1079 マージ必須**（`customize.md` と `release-notes.md` の「2.0 hard-delete compatibility under review」節を共有するため）。 |

### 2.3 一次コードで確認した未完了事項（`origin/main` `8e53c363`）

1. **ビルド・Scala 2.12・Java 17+（P2, P4）**:
   - `build.sbt:24-28` に `Versions.scala212Version` が残存、`build.sbt:42,49` が `-Xtarget:8` / `-target:jvm-1.8`、`build.sbt:114-123,139-148,169-178` に `scalaMajor == 12` 向け `scalaCollectionCompat` 分岐が残存。
   - `project/Dependencies.scala:6,10,82` に `scala212Version` / `scalaCollectionCompat` が残存。
   - `base/base/src/main/scala-2.11/org/apache/pekko/stream/scaladsl/SourceUtils.scala` と `scala-2.12/.../SourceUtils.scala` が残存（`schema-check/public-api-baseline.txt:4-7` にも記載）。
2. **CI マトリクスと版宣言（P5, P6 の一部）**:
   - `.github/workflows/ci.yml`: `lint` (`java-version: '11'`)、`mima` (`java-version: '11'`, `scala: ["2.12", "2.13", "3.6"]`)、`test` (`jdk: [11, 17, 19]`, `scala: ["2.12", "2.13", "3.6"]`)、`required` の jq 式（同 9+3 本）。
   - `README.md:26`・`docs/src/sphinx/overview.md:23` が `Java 11, 17, or 19. Scala 2.12.x, 2.13.x, or 3.x.x.`。
   - `AGENTS.md:106,127-137,169` に `2.12.21`・Java `11`/`19`・`9` 本記述が残存。
3. **Pekko 2.0.0・SLF4J 2.0.x・`dropnew` 後半（P1, P7 後半, P13, P15, P16, 9.11）**:
   - `project/Dependencies.scala:12,15`: `pekkoVersion = "1.7.1"`, `slf4jVersion = "1.7.36"`（Pekko 2.0.0 は `slf4j 2.0.20` 要求）。
   - `QueueOverflowStrategy.scala:43-44`: `pekkoDropNew` が `OverflowStrategy.dropNew` を参照（Pekko 2.0 で削除済み）。
   - `QueueOverflowStrategySetting.scala:23-33`: `DropNewNotice` と `Option[String]` が残存、`JournalPluginConfig.scala:172-180` が WARN を出力。
   - `WriteJournalDaoImpl.scala:70-83`: `DropNew` が `Source.queue(queueBufferSize, pekkoDropNew)` を使用中。`Source.queue[A](if (queueBufferSize == 0) 1 else queueBufferSize)`（`BoundedSourceQueue`）への切替、停止時 `QueueOfferResult.Failure(t)` → `JournalWriteQueueClosedException(t)` マッピング、他 5 戦略への `@nowarn("cat=deprecation")`、`queue-buffer-size = 0` + `dropnew` の 2.0.0 文面が未適用。
4. **新 TCK 必須 4 件・区切ったリプレイ試験（P9, P10）**:
   - 既存 9 個の `JournalSpec` クラス（v1/v2 × sync/async × soft/hard 8 本 + `DynamoDBJournalV2SyncRefreshSpec` 1 本）はいずれも `supportsReplayWindowSpanningDeletedPrefix` 未設定。Pekko 2.0.0 へ上げると必須 4 件は自動実行される。
   - `WindowedReplayRecoverySpec`（5.3 の固定例＋ScalaCheck 性質テスト＋typed / `JournalHead` / snapshot / soft↔hard 切替）は未追加。
5. **Quint 積み残し・2.0.0 文書・リリースノート・公開後 MiMa（段 5）**:
   - `docs/known-gaps.md:20-21` に `specs/windowed-replay/` の Quint モデル同期 2 件（`GallMem` 複数 Live 行記憶、`CAP` 待機上限分離）が「2.0.0 の段 5 でまとめて」と記録済み。
   - `docs/src/sphinx/release-notes.md` の `## 2.0.0` 節（`## 2.0 hard-delete compatibility under review` の最終反映・MiMa 非互換一覧・`dropnew` 文案 A・`replay-batch-refresh-interval` 2 要点・#1009 案内・SLF4J 2.0.x）、`docs/src/sphinx/customize.md`（`## Towards Pekko 2.0` の現行化）、`docs/src/sphinx/getting-started.md:5`（`2.12.x` 削除）、`docs/src/sphinx/overview.md:25-27`（`Akka 2.6+` → `Pekko 2.0.x`）、`journal-base/.../reference.conf` コメント、`docs/known-gaps.md`（D7・#1009 snapshot 自前 resolver・L24 追記）が未整備。
   - 公開後に `build.sbt` の `mimaPreviousVersion` を `"2.0.0"` へ更新し旧 filter を削除する工程が残存。

---

## 3. Java 11 / Scala 2.12 / Pekko 1.x / MiMa 1.x を固定検証しているテストの棚卸し

既存テストを全件走査した結果と、各テストを **どの小段で先に red 更新・固定すべきか** の一覧:

| テストファイル | 現行の固定検証内容 | red 固定する小段 | 更新内容 |
|:--|:--|:--|:--|
| `tools/tests/test_pr_ci_required.py` | `SCALA_LINES = ("2.12", "2.13", "3.6")`、`MATRIX` に JDK `(11, 17, 19)`、`MIMA[2]` 参照、`PR CI Required` jq 照合 | **小段 2a（今回固定済み）** | `SCALA_LINES = ("2.13", "3.6")`、JDK `(17, 21, 25)`（6 本 + MiMa 2 本）、`MIMA[2]`→`MIMA[-1]`、`lint`/`mima` JDK `'17'` 検証を追加 |
| `schema-check/src/test/.../VersionAlignmentSpec.scala` & `VersionDeclarations.scala` | `.tool-versions`==`build.properties`、`README.md`・`overview.md` の Java 行==`ci.yml` `jdk` | **小段 2a（今回固定済み）** | 既存検査を維持しつつ、(1) `build.sbt`/`Dependencies.scala` の Java 17+ (`-release:17`)・Scala 2.12 削除・`scala-2.11`/`2.12` 削除・`public-api-baseline.txt` の 2.11/2.12 削除、(2) `README.md`/`overview.md`/`AGENTS.md` の Scala 2.13/3・Java 17/21/25 整合を独立テストケースとして追加 |
| `schema-check/src/test/.../ApiCompatibilitySpec.scala` + `schema-check/public-api-baseline.txt` | `scala-2.11`/`scala-2.12` の `SourceUtils` 4 行が baseline に含まれる | **小段 2a** | テスト自体は変更不要。`scala-2.11`/`2.12` 削除後に OpenCode が `ApiBaseline` で `public-api-baseline.txt` を再生成して緑化 |
| `tools/tests/test_mima_retry.py`, `test_test_fetch_retry.py`, `test_verify_sbt_runtime.py` | `test_mima_retry` / `test_test_fetch_retry` は `3.6.4` サンプルのみ、`test_verify_sbt_runtime` は偽 JDK 11 fixture で CLI 引数を単体検査 | **変更不要** | リポジトリの JDK/Scala マトリクスや `ci.yml` の 2.12 に依存していないことを一次コードで確認済み |
| `journal/journal-base/src/test/.../config/QueueOverflowStrategySettingSpec.scala` | T1・T3 で `dropnew` が `Some(DropNewNotice)` を返すことを固定 | **小段 2b** | `parse` の戻りから `Option[String]` を外し `Either[String, QueueOverflowStrategy]` へ変更（`design.md` §4.7）、T3 で通知がないことを固定 |
| `journal/journal-v2/src/test/.../config/QueueOverflowStrategyConfigSpec.scala` | T4 で `dropnew` が `DropNewNotice` WARN を 1 件出すことを固定 | **小段 2b** | T4 を「`dropnew` を含む全 6 値で WARN 0 件」へ更新（appender 動作確認は明示ログで独立検証） |
| `journal/journal-v2/src/test/.../dao/WriteJournalDaoQueueSpec.scala` | `bufferSize = 0` は 1.5.0/2.0.0 両文面を許容、最悪バースト試験は未追加 | **小段 2b** | (1) `queue-buffer-size = 0` + `dropnew` の 2.0.0 固有文面（`which pekko-persistence-dynamodb 2.0.0 reads as 1`）を厳格化、(2) 元帥条件（1 スレッド materializer dispatcher を latch で止めた最悪バーストで受理数 == `max(n, 1)`、`n = 1, 8`, `write-parallelism = 16`）を追加 |
| `journal/journal-v2/src/test/.../ReplayBatchSizeRecoverySpec.scala` | `-1`・`0` のログに PPD 固有の拒否文面全文を要求 | **小段 2b** | Pekko 2.0 `AsyncWriteJournal` の `require` が先に止めるため、原因連鎖に `IllegalArgumentException` があり `replay-batch-size must be greater than 0` と数値を含むことを検証へ更新（`design.md` §2.3, §10.1） |
| `journal/journal-v2/src/test/.../dao/WriteJournalDaoQueueModelSpec.scala` | `dropnew` の順次/並行モデル PBT（段 1 で 1.7.1 緑） | **小段 2b（無改変で維持）** | **変更しない**（`git diff 7f9c56b3..HEAD -- ...` 空を確認）。壊した版 3 種で落ちることを Pekko 2.0.0 上で再検証（`design.md` §4.5） |
| `journal-v1`/`journal-v2` の全 Journal TCK 9 クラス | Pekko 1.7.1 の `JournalSpec` を実行（`supportsReplayWindowSpanningDeletedPrefix` 未指定） | **小段 2b（必須 4 件自動有効）→ 小段 3（任意フラグ on）** | 小段 2b で Pekko 2.0.0 の必須 4 件が全 9 クラスで自動実行・緑化。小段 3 で `supportsReplayWindowSpanningDeletedPrefix = CapabilityFlag.on()` を全 9 クラスへ固定 |
| `schema-check/src/test/.../DockerSuiteReferenceSpec.scala` | `AGENTS.md` の Docker cost 表（45 クラス）と実テストの一致を検査 | **小段 3** | テスト自体は変更不要。小段 3 で `WindowedReplayRecoverySpec` を追加する際に `AGENTS.md` の表と件数（45→46）を同時更新 |

---

## 4. 小段分割の全体像（PR 単位・実行順）

原設計（`design.md` §3）の段 2（ビルド・CI・2.12 削除・Java 17+ と Pekko 2.0.0 本体切替を 1 PR に統合）を **小段 2a** と **小段 2b** に分割する。

**分割理由**:
1. JDK 21・JDK 25 での全 45 Docker スイート完走は `design.md` §12 で未確認であり、Pekko 2.0.0 切替と同時に行うと JDK 25 起因の不具合と Pekko 2.0 起因の不具合が混ざる。小段 2a を先にマージすることで、Pekko 1.7.1 のまま JDK 17/21/25 × Scala 2.13/3.6 の 6 本マトリクスと Branch Protection 差し替えを単独で確定できる。
2. 小段 2a の red テストは Python（`tools/tests/test_pr_ci_required.py`）と非 Docker の `schema-check`（`VersionAlignmentSpec`）のみで数秒で検証でき、コンパイルを壊さずに red 固定→実装→緑化を綺麗に回せる。
3. 小段 5 も Quint モデル同期（`docs/known-gaps.md` L20–L21）を **小段 5a**、2.0.0 文書・リリースノートを **小段 5b**、公開後 MiMa 2.0.0 基準切替を **小段 5c** に分離し、各 PR の責務と CI トリガ（`quint` / `scala` / docs）を最小化する。

### 必須小段一覧（相対規模合計: 13、すべて 8 以下）

| 順 | 小段 | PR 概要 | 相対規模 | 前提・依存関係 | 独立 CI 通過 |
|:--|:--|:--|:--|:--|:--|
| 1 | **小段 2a** | Scala 2.12 削除・Java 17+ ビルド・CI 6 本マトリクス（JDK 17/21/25 × Scala 2.13/3.6） | **3** | **今すぐ独立着手可能**（#1078 先行マージ推奨だが必須ではない、#1079 独立）。マージ時に中将が Branch Protection を 9→6 本へ差し替え | 可（Pekko 1.7.1 上で全 CI 緑） |
| 2 | **小段 2b** | Pekko 2.0.0・SLF4J 2.0.x 依存切替＋`dropnew` `BoundedSourceQueue`＋新 TCK 必須 4 件＋窓×refresh 回復試験＋MiMa 1.5.0 照合 | **3** | **小段 2a マージ必須**（#1078/#1079 独立、#1079 マージ済みなら SPI 試験も Pekko 2.0 で同時検証） | 可（Pekko 2.0.0 上で全 CI 緑） |
| 3 | **小段 3** | 区切ったリプレイ包括回復＋性質テスト（`WindowedReplayRecoverySpec`）＋全 Journal TCK `supportsReplayWindowSpanningDeletedPrefix = on` | **2** | **小段 2b マージ必須**（#1078/#1079 独立） | 可（全 46 Docker スイート緑） |
| 4 | **小段 5a** | `specs/windowed-replay/` Quint モデル同期（`docs/known-gaps.md` の `GallMem`・`CAP` 2 件を解消） | **2** | 独立（小段 2a〜3 と並行可能、**2.0.0 タグ前**に完了） | 可（`quint` + `quint_seed` 緑） |
| 5 | **小段 5b** | 2.0.0 文書・リリースノート・MiMa 非互換一覧・hard delete 2.0 判断反映・`docs/known-gaps.md` 更新・公開前照合 | **2** | **小段 2b・3・5a および [j5ik2o/pekko-persistence-dynamodb#1079](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1079) マージ必須**、加えて hard delete 2.0 互換判断（元帥/オーナー）確定後 | 可（`schema-check` + Sphinx `-W` 緑） |
| — | **公開作業** | オーナー承認 → `v2.0.0` タグ・GitHub Release 作成 → `publish.yml` による Maven Central 公開確認 | — | **小段 5b マージ必須** | Maven Central 反映確認 |
| 6 | **小段 5c** | 公開後 `mimaPreviousVersion = "2.0.0"` 切替・`build.sbt` の旧 `mimaBinaryIssueFilters` 削除 | **1** | **`v2.0.0` Maven Central 解決確認必須** | 可（`mima (2.13)`, `mima (3.6)` 0 件） |

### 任意小段（2.0.0 必須外・別件）

| 小段 | 内容 | 相対規模 | 備考 |
|:--|:--|:--|:--|
| 小段 6a（任意） | P11: Durable State TCK（`DurableStateStoreSpec` を `state-v1`/`state-v2` へ導入） | **2** | 2.0.0 公開後で可 |
| 小段 6b（任意） | P14: `scala-java8-compat` 削除・`scala.jdk.*` 整理 | **1** | 2.0.0 公開後で可 |
| 対象外 | P12: 残り 5 戦略の `Source.queue(n, strategy)` 移し替え | — | `design.md` §6 の決定通り対象外（Pekko 側の削除予告時に別 issue 化） |

---

## 5. 各小段の詳細設計

### 5.1 小段 2a: Scala 2.12 削除・Java 17+ ビルド・CI 6 本マトリクス（相対規模: 3）

#### 目的
Pekko 2.0.0 切替に先立ち、Scala 2.12 と Java 11/19 をビルド・CI・公開 API ベースライン・版宣言から外し、JDK 17/21/25 × Scala 2.13/3.6 の 6 本マトリクスと `-release:17` ビルドを現行 Pekko 1.7.1 上で緑化する。

#### 変更ファイル一覧（担当分離）

**テスト・設計・文書（Antigravity 担当）**:
1. `docs/design/ppd-200-pekko2-migration-plan.md`（本計画書・今回コミット済み）
2. `tools/tests/test_pr_ci_required.py`（今回 red 固定済み）
   - `SCALA_LINES = ("2.13", "3.6")`、`MATRIX` JDK `(17, 21, 25)`、`MIMA[2]`→`MIMA[-1]`、`lint`/`mima` の `java-version == "17"` と 2.12 非存在の検証を追加（計 29 テスト、+1 件）。
3. `schema-check/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/schemacheck/VersionAlignmentSpec.scala` & `VersionDeclarations.scala`（今回 red 固定済み）
   - ビルド側契約（`-release:17`、2.12/`scalaCollectionCompat` 削除、`scala-2.11`/`2.12` 削除、`public-api-baseline.txt` からの 2.11/2.12 削除）と文書側契約（`README.md`・`overview.md`・`AGENTS.md` の Scala 2.13/3・Java 17/21/25 整合）を独立テストとして固定。
4. 後続の文書更新コミット（小段 2a PR 内で OpenCode 実装と合わせて適用）:
   - `README.md:26`: `Java 17, 21, or 25. Scala 2.13.x or 3.x.x.`
   - `docs/src/sphinx/overview.md:23`: `Java 17, 21, or 25. Scala 2.13.x or 3.x.x.`
   - `AGENTS.md`: `## Keep binary compatibility`（2.12 記述除去）、`## Build matrix`（Scala `2.13.18` (default) / `3.6.4`、lint/mima JDK `17`、test JDK `17, 21, 25`、6 本、古い `Java 1.8+` 文言の更新）、`## Verification commands`（`++2.12.21` 行削除）。

**本番・ビルド・CI 実装（OpenCode 担当 — テストと文書は編集しない）**:
1. `build.sbt`:
   - `ThisBuild / crossScalaVersions`: `Versions.scala212Version` を削除（`2.13.18` と `3.6.4` の 2 本）。
   - `extraFlags`: Scala 3 の `-Xtarget:8` と Scala 2 の `-target:jvm-1.8` をどちらも `-release:17` へ変更。
   - `test`・`schema-check`・`base` の `case Some((2L, scalaMajor)) if scalaMajor == 12 => Seq(scalaLangModules.scalaCollectionCompat)` ブロック 3 か所を削除。
2. `project/Dependencies.scala`:
   - `scala212Version`、`scalaCollectionCompatVersion`、`scalaLangModules`（`scalaCollectionCompat`）を削除。
   - `pekkoVersion = "1.7.1"` と `slf4jVersion = "1.7.36"` は小段 2a では維持。
3. 削除ファイル:
   - `base/base/src/main/scala-2.11/org/apache/pekko/stream/scaladsl/SourceUtils.scala`
   - `base/base/src/main/scala-2.12/org/apache/pekko/stream/scaladsl/SourceUtils.scala`
   - （`base/base/src/main/scala-2.13/org/apache/pekko/stream/scaladsl/SourceUtils.scala` は残す。）
4. `schema-check/public-api-baseline.txt`:
   - `sbt "schema-check/runMain com.github.j5ik2o.pekko.persistence.dynamodb.schemacheck.ApiBaseline $(pwd) schema-check/public-api-baseline.txt"` で再生成（`scala-2.11`/`scala-2.12` の 4 行のみ消えること）。
5. `.github/workflows/ci.yml`:
   - `lint`: `java-version: '11'` → `'17'`
   - `mima`: `java-version: '11'` → `'17'`、`scala: [ "2.13", "3.6" ]`、`2.12` include 削除
   - `test`: `jdk: [ 17, 21, 25 ]`、`scala: [ "2.13", "3.6" ]`、`2.12` include 削除（359 行目のコメントも現行化）
   - `required` (`PR CI Required` jq): `["17", "21", "25"]`・`["2.13", "3.6"]` へ更新（`test`・`mima` 両方）
6. `.github/workflows/tools-tests.yml`:
   - `expected=366` → 増分 +1 に合わせて更新（#1078 未マージなら `367`、#1078 マージ済みなら `368`）。

**GitHub 保護設定（中将担当・小段 2a マージ直前）**:
- `main` の Branch Protection の必須チェック 9 本 `test (11/17/19, 2.12/2.13/3.6)` を新しい 6 本 `test (17/21/25, 2.13/3.6)` へ 1 回の PATCH で差し替え（`strict`・`Check unresolved comments`・`PR CI Required` は維持、前後差分を保存し元帥へ報告）。

#### 不変条件・壊し得る入力・互換性・守りへの影響
- **不変条件**:
  1. すべての公開モジュールのクラスファイルは Java 17 バイトコード（version 61）で生成され、Java 17・21・25 上でテストが完走する。
  2. `PR CI Required` は 6 本の `test` と 2 本の `mima` と `lint`・`aislop`（＋対象時 `tools`・`quint`）のいずれか 1 つでも失敗・欠落・スキップすれば必ず exit 1 する。
  3. Scala 2.13 / 3.6 の公開 API と MiMa（対 1.5.0）の互換結果は既存 6 filter の範囲から増えない。
- **壊し得る入力・リスク**:
  - JDK 25 上で Docker テスト群（特に `ReleasedRowsMigrationSpec` や Netty/AWS SDK）が失敗する可能性。発生時は OpenCode がテストや設定を勝手に弱めず依頼元へ戻し、`design.md` §8 の方針通り `[17, 21]` の 4 本へ縮めるか JDK 25 対策を判断する。
  - `test_pr_ci_required.py` のテスト数増加に対する `tools-tests.yml` の `expected` 不一致（CI の `Check the test counts` で即検出）。
- **互換性・守りへの影響**:
  - Java 8/11・Scala 2.12 のサポート終了（PPD 2.0.0 の既定方針。1.5.x 利用者は `release-1.5.x` 系統に残る）。
  - 保存データ・実行時プロトコル・認証/認可・秘密管理への変更なし。
- **Quint 適用要否**: ビルド・CI・版宣言のみであり状態遷移を持たないため不要。

#### 受け入れ条件・検証コマンド
```bash
# 1. Python ツールテスト（全件・skip 0）
python3 -m unittest discover -s tools/tests -v

# 2. 非 Docker 高速ゲート（JDK 17 で実行）
sbt -batch "schema-check/test"
sbt -batch "++2.13.18 compile; Test/compile"
sbt -batch "++3.6.4 compile; Test/compile"
sbt -batch lint
sbt -batch "++2.13.18 mimaReportBinaryIssues"
sbt -batch "++3.6.4 mimaReportBinaryIssues"
```
- CI 上で `lint`, `mima (2.13)`, `mima (3.6)`, `test (17/21/25, 2.13/3.6)` 全 6 本、`tools / tools-tests`, `aislop`, `PR CI Required` がすべて緑。

---

### 5.2 小段 2b: Pekko 2.0.0・SLF4J 2.0.x 依存切替＋`dropnew` `BoundedSourceQueue`＋新 TCK 必須 4 件＋窓×refresh 回復試験（相対規模: 3）

#### 目的
`pekkoVersion` を `"2.0.0"`、`slf4jVersion` を `"2.0.20"`（Pekko 2.0.0 要求の 2.0.x）へ切り替え、`dropnew` を `Source.queue[A](if (queueBufferSize == 0) 1 else queueBufferSize)`（`BoundedSourceQueue`）へ移行し、新 TCK 必須 4 件・区切ったリプレイ×`refresh` 4 場面・`WriteJournalDaoQueueModelSpec`（無改変＋壊した版 3 種検証）・MiMa 1.5.0 照合を全通させる。

#### 変更ファイル一覧（担当分離）

**テスト（Antigravity 担当 — 先行 red 固定）**:
1. `journal/journal-base/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/QueueOverflowStrategySettingSpec.scala`:
   - `parse` の戻り型 `Either[String, QueueOverflowStrategy]` に合わせ、T3 を「`dropnew` を含む全 6 値で通知なし」に更新。
2. `journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/QueueOverflowStrategyConfigSpec.scala`:
   - T4 を「`dropnew` を含む全 6 値で WARN 0 件」に更新（appender 自体の捕捉確認はテスト内 logger WARN 発火で独立検証）。
3. `journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/dao/WriteJournalDaoQueueSpec.scala`:
   - `queue-buffer-size = 0` + `dropnew` のエラー文面が `queue-buffer-size = 0, which pekko-persistence-dynamodb 2.0.0 reads as 1 with queue-overflow-strategy = "dropnew"` を含むことを厳格検証（`design.md` §4.4）。
   - **元帥条件（`design.md` §4.3・§10.1）**: 1 スレッドの `pekko.stream.materializer.dispatcher` を latch で止めた間に別スレッドから `k = n + write-parallelism + 10` 件（`n = 1, 8`, `write-parallelism = 16`）を同時投入し、受理数がちょうど `max(n, 1)`、残りが `JournalWriteQueueFullException`、latch 解除後に受理済み全件が完了することを固定。
4. `journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/ReplayBatchSizeRecoverySpec.scala`:
   - `-1`・`0` のログ検査を「原因連鎖内の `IllegalArgumentException` が `replay-batch-size must be greater than 0` と数値 `n` を含むこと」へ更新（Pekko 2.0 `AsyncWriteJournal` の `require` と PPD `ReplayBatchSizeSetting` の両方を許容）。
5. `journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/ReplayRefreshRecoverySpec.scala`:
   - `design.md` §3.1・§10.1（L11）に従い、`WindowedReplayTrialSpec` の `refresh` 4 場面（`replay-batch-size = 3`, `replay-batch-refresh-interval = 100ms` で先頭 4/10 削除 soft/hard、削除なし 10 件、全削除 10 件 soft/hard）を既存 Docker スイート内に追加（コンテナ数 45 を維持）。
6. 無改変確認対象:
   - `journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/dao/WriteJournalDaoQueueModelSpec.scala`（`git diff 7f9c56b3..HEAD -- ...` が空であること）。

**本番・ビルド実装（OpenCode 担当）**:
1. `project/Dependencies.scala`:
   - `pekkoVersion = "2.0.0"`、`slf4jVersion = "2.0.20"`（テスト互換上 logback 1.5.34 との整合も確認）。
2. `journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/QueueOverflowStrategy.scala`:
   - `DropNew.pekkoDropNew` を削除、`scala.annotation.nowarn` 不要 import を削除。
3. `journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/QueueOverflowStrategySetting.scala`:
   - `DropNewNotice` を削除し `def parse(value: String): Either[String, QueueOverflowStrategy]` へ簡素化。
4. `journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/config/JournalPluginConfig.scala`:
   - `QueueOverflowStrategySetting.parse` の呼び出しを `Right(strategy)` に合わせ、`notice.foreach(logger.warn)` を削除。
5. `journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/dao/WriteJournalDaoImpl.scala`:
   - `DropNew` 時は `Source.queue[A](if (queueBufferSize == 0) 1 else queueBufferSize)` で `BoundedSourceQueue[A]` を生成し、`OfferQueue` ラッパで `Future.fromTry(Try(q.offer(a)))` を返し、`QueueOfferResult.Failure(t)` を `Future.failed(new JournalWriteQueueClosedException(t))` に変換（元の例外 `t` を cause として保持、`design.md` §4.2）。
   - 他 5 戦略は `@nowarn("cat=deprecation")` 付き `Source.queue[A](queueBufferSize, strategy)` を維持。
   - `queueBufferSize == 0` かつ `DropNew` で `QueueOfferResult.Dropped` が返った場合、2.0.0 文面を持つ `JournalWriteQueueFullException` を返す。
6. `journal/journal-base/src/main/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/dao/JournalWriteQueueException.scala`:
   - 公開コンストラクタ `(val bufferSize: Int, cause: Throwable = null)` のバイナリ互換を保ちつつ、`queue-buffer-size = 0` + `dropnew` 用の内部ファクトリ／メッセージを提供（`mimaReportBinaryIssues` と `ApiCompatibilitySpec` で 0 件増加を確認）。
7. `build.sbt` / `schema-check/public-api-baseline.txt`:
   - `mimaPreviousVersion = "1.5.0"` を維持。新たな MiMa 指摘が出た場合のみ理由・PR 番号コメント付き filter を追加（見込み 0 件追加、既存 6 件のまま）。`public-api-baseline.txt` に差分があれば再生成。

#### 不変条件・性質テスト・壊し得る入力・互換性への影響
- **不変条件**:
  - `WriteJournalDaoQueueModelSpec` の D1〜D6（順次実行モデル一致、並行バースト受理数 `[min(k, max(n,1)), min(k, max(n,1) + write-parallelism - 1)]`、全受理完了、拒否時 `JournalWriteQueueFullException`、`dispose()` 後 `JournalWriteQueueClosedException`）が Pekko 2.0.0 で無改変のまま成立する。
  - `design.md` §4.5 の「壊した版 3 種」（(1) `DropNew` 停止時 `Failure` を素の `Exception` にする、(2) `Source.queue[T](n + 1)`、(3) 2 件ごとに捨てる）を Pekko 2.0.0 上で実行し、各々 D5 / D6 / D4 が落ちることを記録する（P7 に Quint を書かない元帥了承条件）。
  - Pekko 2.0.0 `JournalSpec` の新規必須 TCK 4 件が既存 9 つの Journal TCK スイート（v1/v2 × sync/async × soft/hard + v2 sync refresh）すべてで通過する。
  - `ReleasedRowsMigrationSpec`（1.0.59 / 1.3.0 / 1.4.0 公開 JAR との相互読み書き）が Pekko 2.0.0 + JDK 17/21/25 で通過する（P16）。
  - P15（`Stream{Read,Write}Client` の Java DSL ワイルドカード化、`JournalProtocolAccess` の `WriteMessages` 変化）が Scala 2.13.18・3.6.4 両方でコンパイル通過する。
- **壊し得る入力**:
  - `queue-buffer-size = 0` × `dropnew`（`BoundedSourceQueue` は 0 を拒むため `if (n == 0) 1 else n` 必須）
  - `replay-batch-size <= 0`（Pekko 2.0 `AsyncWriteJournal` の `require` が PPD より先に失敗する）
  - `dispose()` 後の `BoundedSourceQueue.offer`（`QueueOfferResult.Failure(StageWasCompleted)` が返るため変換漏れすると `JournalWriteQueueClosedException` を失う）
- **依存関係**: 小段 2a マージ必須。#1078・#1079 とは独立。

#### 受け入れ条件・検証コマンド
```bash
sbt -batch "schema-check/test"
sbt -batch "++2.13.18 clean; compile; Test/compile"
sbt -batch "++3.6.4 clean; compile; Test/compile"
sbt -batch lint
sbt -batch "++2.13.18 mimaReportBinaryIssues"
sbt -batch "++3.6.4 mimaReportBinaryIssues"
sbt -batch "journal-base/testOnly *QueueOverflowStrategySettingSpec"
sbt -batch "journal-v2/testOnly *QueueOverflowStrategyConfigSpec *WriteJournalDaoQueueSpec *WriteJournalDaoQueueModelSpec *WriteJournalDaoQueueDropStrategySpec"
# Docker 起動後（並列最大 4 本、load average < 50）
sbt -batch "journal-v2/testOnly *ReplayBatchSizeRecoverySpec *ReplayRefreshRecoverySpec *ReleasedRowsMigrationSpec *DynamoDBJournalV2SyncSpec *DynamoDBJournalV2AsyncSpec *DynamoDBJournalV2HardDeleteSyncSpec *DynamoDBJournalV2HardDeleteAsyncSpec *DynamoDBJournalV2SyncRefreshSpec"
sbt -batch "journal-v1/testOnly *DynamoDBJournalV1SyncSpec *DynamoDBJournalV1AsyncSpec *DynamoDBJournalV1HardDeleteSyncSpec *DynamoDBJournalV1HardDeleteAsyncSpec"
sbt -batch "snapshot-v1/testOnly *DynamoDBSnapshotStoreV1SyncSpec"
sbt -batch "snapshot-v2/testOnly *DynamoDBSnapshotStoreV2SyncSpec"
sbt -batch "state-v1/testOnly *DynamoDBStateV1SyncSpec"
sbt -batch "state-v2/testOnly *DynamoDBStateV2SyncSpec"
```
- `git diff 7f9c56b3..HEAD -- journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/dao/WriteJournalDaoQueueModelSpec.scala` が空であること。
- 壊した版 3 種の失敗結果を PR 本文または記録ファイルに残すこと。

---

### 5.3 小段 3: 区切ったリプレイ包括試験＋TCK `supportsReplayWindowSpanningDeletedPrefix = on`（相対規模: 2）

#### 目的
Pekko 2.0 の `ReplayMessagesWithBatching`（TCK が直接通らないアクター回復経路）を固定例・性質ベーステスト・typed / `JournalHead` / snapshot 組み合わせで網羅検証し、全 9 Journal TCK スイートで `supportsReplayWindowSpanningDeletedPrefix = CapabilityFlag.on()` を有効化する（P9・P10）。

#### 変更ファイル一覧（担当分離）

**テスト・文書（Antigravity 担当 — 本小段は本番コード変更なし）**:
1. 新規 `journal/journal-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/journal/WindowedReplayRecoverySpec.scala`:
   - 固定例（以下の各入力と期待結果をすべて検証する）:
     - 10 件書込み、窓 `W ∈ {1, 3, 4, 10, 512}` で回復し `1..10`（`lastSequenceNr = 10`）、続けて 1 件書込み後の再回復で `1..11`（`lastSequenceNr = 11`）。
     - 10 件書込み後に先頭 4 件を soft / hard delete、窓 `W ∈ {1, 3, 4, 10, 512}` で回復し `5..10`（`lastSequenceNr = 10`）。
     - 窓 3、`replayMax = 5` で `1..5`、`toSequenceNr = 7` で `1..7`。
     - 窓 3、hard delete で先頭 4 件削除後、`replayMax = 2` で `5, 6`、`toSequenceNr = 4` で空、`toSequenceNr = 8` かつ `replayMax = 1` で `5`（`replayMax` が窓途中で尽きる場合を含む）。
     - 窓 3、全 10 件の `write-token` を除去した既存行でも `1..10` で回復。
     - 窓 3・`replay-batch-refresh-interval = 100ms` で、(a) 先頭 4 件削除（soft / hard）が 10 秒以内に `5..10`、(b) 削除なし 10 件が `1..10`、(c) 全 10 件削除（soft / hard）が空、(d) 表から 7・8 行を直接削除した途中の穴が `1..6, 9, 10` で回復。
     - スナップショットからの回復×窓、`JournalHead` 有効×窓×refresh、soft delete と hard delete を途中で切り替えた表での回復。
   - ScalaCheck 性質テスト：`N ∈ 0..30`, `W ∈ 1..8`, 削除先頭 `k ∈ 0..N`（soft/hard）、途中の穴（書かれなかった番号）、スナップショット開始 `from`、`replayMax`、`toSequenceNr` をランダム生成し、回復列が live 行の `[from, to]` の先頭 `replayMax` 件と一致し、回復後の新規書込みが最大番号 + 1 になることを検証。
   - typed `EventSourcedBehavior` での窓付き回復検証（`journal-v2` に `pekko-persistence-typed % Test` を追加せずに済むなら `example` モジュールに置くか、`build.sbt` で `journal-v2` テスト依存に追加するかを小段 3 着手時に確定；依存追加が要る場合は `build.sbt` の 1 行だけ OpenCode が担当）。
2. 全 Journal TCK 7 ファイル（9 コンクリートクラス）に `override protected def supportsReplayWindowSpanningDeletedPrefix: CapabilityFlag = CapabilityFlag.on()` を追加:
   - `journal/journal-v1/src/test/scala/.../DynamoDBJournalV1SyncSpec.scala`
   - `journal/journal-v1/src/test/scala/.../DynamoDBJournalV1AsyncSpec.scala`
   - `journal/journal-v1/src/test/scala/.../DynamoDBJournalV1HardDeleteTck.scala`（Sync・Async 両方）
   - `journal/journal-v2/src/test/scala/.../DynamoDBJournalV2SyncSpec.scala`
   - `journal/journal-v2/src/test/scala/.../DynamoDBJournalV2AsyncSpec.scala`
   - `journal/journal-v2/src/test/scala/.../DynamoDBJournalV2HardDeleteTck.scala`（Sync・Async 両方）
   - `journal/journal-v2/src/test/scala/.../DynamoDBJournalV2SyncRefreshSpec.scala`
3. `AGENTS.md`:
   - `## Docker cost` 表に `WindowedReplayRecoverySpec` を追加し、総数 `45` → `46` を更新（`DockerSuiteReferenceSpec` 対応）。
4. `project/module-boundaries.allowlist`:
   - `WindowedReplayRecoverySpec` が `write-token` 除去や穴注入のため v1 クライアントを import する場合、理由コメント付きで 1 行追加（`ModuleBoundaryCheckSpec` 対応）。

**本番コード（OpenCode 担当）**: なし（ただしテストで不具合が露出した場合、または `pekko-persistence-typed % Test` を `build.sbt` へ足す場合のみ OpenCode が担当）。

#### 不変条件・性質・依存関係
- **不変条件**:
  - 任意の窓幅 `W`、削除方式（soft/hard）、穴、スナップショット位置、`replayMax`、`toSequenceNr` に対して、回復結果が単一範囲リプレイの仕様と一致し、削除済み行を届けず、回復が停止せず、回復後の次番号が最大番号 + 1 となる。
- **依存関係**: **小段 2b マージ必須**（`supportsReplayWindowSpanningDeletedPrefix` は Pekko 2.0.0 TCK のメソッド）。#1078・#1079 とは独立。

#### 受け入れ条件・検証コマンド
```bash
sbt -batch "schema-check/test"
sbt -batch lint
# Docker 起動後
sbt -batch "journal-v2/testOnly *WindowedReplayRecoverySpec *DynamoDBJournalV2SyncSpec *DynamoDBJournalV2AsyncSpec *DynamoDBJournalV2HardDeleteSyncSpec *DynamoDBJournalV2HardDeleteAsyncSpec *DynamoDBJournalV2SyncRefreshSpec"
sbt -batch "journal-v1/testOnly *DynamoDBJournalV1SyncSpec *DynamoDBJournalV1AsyncSpec *DynamoDBJournalV1HardDeleteSyncSpec *DynamoDBJournalV1HardDeleteAsyncSpec"
```

---

### 5.4 小段 5a: `specs/windowed-replay/` Quint モデル同期（相対規模: 2）

#### 目的
`docs/known-gaps.md:20-21` に「2.0.0 の段 5 でまとめて」と記録された 2 件のモデル・実装乖離を解消し、`quint` および `quint_seed` CI を通す。

1. `GallMem` が強い読みで見つかった複数 Live 行をすべて記憶し、最大行が消えた後も残存 Live 行を覚えたまま待つ実装経路を検査可能にする。
2. 待機上限 `CAP` を、索引進捗から測る `recovery-event-timeout` 相当の待機上限と、`Unknown` 再読上限（`4 × batchSize` 相当）に分離する。

#### 変更ファイル一覧（担当分離）
- **Quint 仕様・テスト・台帳（Antigravity 担当）**:
  - `specs/windowed-replay/windowedReplay.qnt`
  - `specs/windowed-replay/windowedReplay_test.qnt`
  - `specs/windowed-replay/ci-runs.txt`（固定シード実行回数・witness 割合・期待違反行の更新）
  - `docs/known-gaps.md`（20–21 行目の 2 件を削除）
- **本番コード（OpenCode 担当）**: なし（モデル検査で実装の反例が出た場合のみ別修正として起票・委任）。

#### 受け入れ条件・検証コマンド
- `bash tools/quint-check-specs.sh` が全行期待通り通過し、壊した版で各不変条件が反例を捉え、全アクション・witness に到達すること。
- 依存関係: 独立（小段 2a〜3 と並行可能、2.0.0 タグ前に完了）。

---

### 5.5 小段 5b: 2.0.0 利用者文書・リリースノート・MiMa 非互換明記・公開準備（相対規模: 2）

#### 目的
Done means の「MiMa（互換が切れることを本文に）」および `design.md` §9・§10.2・PR #1077/#1079 の 2.0 互換判断をすべて利用者向け文書とリリースノートへ反映し、Sphinx ビルド（`-W`）と `schema-check/test` を通して `v2.0.0` 公開可能状態にする。

#### 変更ファイル一覧（担当分離）
- **文書（Antigravity 担当 — 本番コード変更なし）**:
  1. `docs/src/sphinx/release-notes.md`:
     - `## 2.0.0` セクションを新設し、`## 2.0 hard-delete compatibility under review` を確定版の互換記述へ統合。
     - 必須記載事項（`design.md` §9・§10.2・#1079）:
       1. 依存要件: Pekko 2.0.x（`fail-mixed-versions` 注意）、Java 17 以上、Scala 2.13.18 以上 / Scala 3（3.6 以上）、Scala 2.12・Java 8/11 終了（1.5.x に留まる案内）、SLF4J 2.0.x への引き上げ。
       2. 保存データ互換: 形式不変（`ReleasedRowsMigrationSpec` 検証済み）、ただし Pekko 2.0 の `FilteredPayload`（ID 34）利用時は 1.x ロールバック不可。
       3. `queue-overflow-strategy = "dropnew"`（元帥決定・文案 A）: 同じ意味で設定変更不要、ただし `write-parallelism` 超の同時投入時は受理数が下がり得る点と余裕が要る場合の調整、`queue-buffer-size = 0` の 1 読み替えと停止時挙動、負値拒否、1.5.x 通知 WARN 削除。
       4. **MiMa バイナリ非互換の全件明記**: `JournalPluginConfig.queueOverflowStrategy` の型変更（`OverflowStrategy` → `QueueOverflowStrategy`、`apply`/`copy`/コンストラクタ/`copy$default$30`/`_30`）および小段 2b 時点で `build.sbt` に残る全 `mimaBinaryIssueFilters` 項目。
       5. `replay-batch-size`: Pekko 2.0 窓幅との二重意味、既定 512、0 以下は Pekko `require` で起動拒否。
       6. `replay-batch-refresh-interval`: 元帥必須 2 点（「上限 `recovery-event-timeout` / `4 × replay-batch-size` 超過で回復失敗」「書込み時と key resolver を変えた表は保証外」）＋ wrapper 併用時 WARN・自前 driver factory 併用時起動停止。
       7. Pekko 2.0 の振る舞い変化（窓リプレイ、`RecoveryCompleted` 例外でのアクター停止、`replay-dispatcher` 既定変更、残り 5 戦略が非推奨 API 上で動作）。
       8. hard delete（G1 修正・墓石・one-attempt lower delete・IAM `ConditionCheckItem`・#1079 の SDK Builder / HTTP Customizer SPI・残存制約と未検証境界の最終判断・1.5.1 以降を経由するアップグレード順序・ロールバック注意・Streams `MODIFY`）。
       9. `#1009` 衝突条件と回避設定（`PlainTextPersistenceIdBased` / `PlainTextPersistenceIdWithSeqNr`・移行ツールへのリンク、既定キーは 2.0.0 でも不変）。
  2. `docs/src/sphinx/customize.md`:
     - `## Towards Pekko 2.0` を 2.0.0 現行仕様へ書き直し。
     - `replay-batch-refresh-interval` の 2 要点・wrapper 委譲前提、`JournalKeyMigration` の Conflict 再実行手順（L22）を反映。
  3. `docs/src/sphinx/getting-started.md`: `2.12.x` を削除（`2.13.x, 3.x.x`）。
  4. `docs/src/sphinx/overview.md`: `### Akka Support` (`Akka 2.6+`) を `### Pekko Support` (`Apache Pekko 2.0.x`) へ修正。
  5. `journal/journal-base/src/main/resources/reference.conf`: `queue-overflow-strategy`・`replay-batch-size`・`replay-batch-refresh-interval`・`journal-row-driver-wrapper-class-name` のコメントを 2.0.0 現行化（コメントのみ変更のため OpenCode 不要、念のため `SchemaDriftSpec`・`DocsConfigDriftSpec` で確認）。
  6. `docs/known-gaps.md`: D7（停止時キュー内未完了）、#1009 snapshot 自前 sort key resolver の番号未照合、L24（resolver 異なるノードの同時書込み）を 1 行ずつ追記。
  7. `AGENTS.md`: 2.0.0 公開時点の記述不整合がないか最終確認。

#### 依存関係
- **小段 2b・小段 3・小段 5a および [j5ik2o/pekko-persistence-dynamodb#1079](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1079) のマージが必須**。
- `release-notes.md` の「2.0 hard-delete compatibility under review」に残る未解決境界について、元帥／オーナーの 2.0 互換判断が確定していること。

#### 受け入れ条件・検証コマンド
```bash
sbt -batch "schema-check/test"
python3 -m venv target/docs-venv
target/docs-venv/bin/pip install -q -r docs/requirements.txt
target/docs-venv/bin/sphinx-build -W -b html docs/src/sphinx target/docs-build
```

---

### 5.6 公開作業と小段 5c: `v2.0.0` 公開後の MiMa 基準切替（相対規模: 1）

#### 公開手順（不可逆操作 — オーナー承認必須）
1. 小段 2a〜5b がすべて `main` に入り CI 全緑であることを確認後、副元帥経由でオーナーへ `v2.0.0` 公開承認を仰ぐ（対象コミット SHA・MiMa 非互換一覧・TCK/リプレイ結果・hard delete 互換判断の確定内容を添付）。
2. 承認後、`docs/src/sphinx/release-notes.md` の `Manual releases` 手順に従い `git ls-remote` 確認の上、`gh release create v2.0.0 --target <SHA> --generate-notes` を実行。
3. `.github/workflows/publish.yml` の成功と、全 13 公開モジュール（`_2.13` および `_3`）の Maven Central 解決を確認。

#### 小段 5c の変更ファイル（OpenCode 担当）
- `build.sbt`:
  - `val mimaPreviousVersion = "2.0.0"` へ更新。
  - `journal-base` の `mimaBinaryIssueFilters` から `2.0.0` に含まれた `#1068`（および小段 2b で追加があればその分）のエントリを削除。

#### 受け入れ条件・検証コマンド
```bash
sbt -batch "++2.13.18 mimaReportBinaryIssues"
sbt -batch "++3.6.4 mimaReportBinaryIssues"
sbt -batch lint
```

---

## 6. 最初に着手する小段（小段 2a）の red 固定と引き継ぎ仕様

### 6.1 今回ローカルコミットで固定した red テスト（テストファイルのみ）

1. `tools/tests/test_pr_ci_required.py`:
   - `SCALA_LINES = ("2.13", "3.6")`、`MATRIX` = JDK `(17, 21, 25)` × Scala `("2.13", "3.6")`（6 本）、`MIMA` = `mima (2.13)`, `mima (3.6)`（2 本）。
   - `test_fails_when_a_mima_job_failed` の `MIMA[2]` を `MIMA[-1]` へ修正（2 要素化による `IndexError` 防止）。
   - `CiJobNameTests.test_lint_and_mima_run_on_java_17_and_drop_scala_212` を追加（`lint` / `mima` の `java-version == "17"`、`test` JDK `[17, 21, 25]`、`test`/`mima` の Scala `["2.13", "3.6"]` を直接検証）。
2. `schema-check/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/schemacheck/VersionAlignmentSpec.scala` & `VersionDeclarations.scala`:
   - 既存テスト `"the sbt declarations and the documented Java versions agree with the build and CI"` は維持。
   - 追加テスト 1（OpenCode 実装スコープ）: `"the build targets Java 17+ and drops Scala 2.12 and legacy Scala 2.11/2.12 sources"` — `build.sbt`（`scala212Version` 不在、`-release:17` 2 か所、`-target:jvm-1.8`/`-Xtarget:8` 不在、`scalaCollectionCompat` 不在）、`project/Dependencies.scala`（`scala212Version`/`scalaCollectionCompat` 不在）、`base/base/src/main/scala-2.11`・`scala-2.12` ディレクトリ不在、`schema-check/public-api-baseline.txt` に `scala-2.11`/`scala-2.12` エントリ不在を検証。
   - 追加テスト 2（Antigravity 文書スコープ）: `"the documented Scala versions and AGENTS.md build matrix agree with CI and drop Scala 2.12 and Java 11/19"` — `README.md`・`docs/src/sphinx/overview.md` の Java（17 以上で CI と一致）・Scala（`2.13`, `3` のみ、`2.12` 不在）、`AGENTS.md` の `## Keep binary compatibility`・`## Build matrix`・`## Verification commands` に `2.12` / `++2.12.21` / Java `11` / `19` が残っていないことと `ci.yml` の全 JDK 言及を検証。

#### 現行 `origin/main` (`8e53c363`) での red 検証結果（JDK 17.0.21.1）
- `python3 -m unittest tools/tests/test_pr_ci_required.py -v`: **Ran 29 tests, FAILED (failures=18, errors=0)** — `CiJobNameTests` 2 件（`lint`/`mima` が Java `'11'`、`test`/`mima` マトリクスに `2.12` と JDK `11`/`19` が残存）および `PR CI Required` jq 検証 16 件が意図通り FAIL。
- `sbt -batch "schema-check/Test/scalafmtCheck" "schema-check/Test/scalafix --check" "++2.12.21 schema-check/Test/compile" "++3.6.4 schema-check/Test/compile" checkModuleBoundaries`: **すべて PASS**。
- `sbt -batch "++2.13.18 schema-check/testOnly *VersionAlignmentSpec"`: **3 tests: succeeded 1, failed 2**（既存 1 件 PASS；ビルド契約テストは `build-cross-scala-212`, `build-java8-target`, `build-release17-missing`, `build-scala-collection-compat`, `dependencies-scala-212`, `legacy-source-dir:base/base/src/main/scala-2.11`, `legacy-source-dir:base/base/src/main/scala-2.12`, `public-api-baseline-legacy-scala` の 8 件で意図通り FAIL；文書整合テストは `ci-jdk-below-17`, `scala-212-claimed:README.md`, `scala-212-claimed:docs/src/sphinx/overview.md`, `agents-scala-212` 3 節, `agents-build-matrix-legacy-java` の 7 件で意図通り FAIL）。

### 6.2 次の独立照合・OpenCode 実装担当への引き継ぎチェックリスト

1. **設計独立レビュー担当**:
   - 本計画書（`docs/design/ppd-200-pekko2-migration-plan.md`）の小段分割（特に段 2 → 2a / 2b 分割、#1078・#1079 依存、red テスト網羅性、JDK 25 フォールバック方針）を照合。
2. **OpenCode 本番・ビルド・CI 実装担当（小段 2a）**:
   - 編集許可ファイル: `build.sbt`、`project/Dependencies.scala`、`base/base/src/main/scala-2.11/...`（削除）、`base/base/src/main/scala-2.12/...`（削除）、`schema-check/public-api-baseline.txt`（`ApiBaseline` 再生成）、`.github/workflows/ci.yml`、`.github/workflows/tools-tests.yml`（`expected` を +1）。
   - 編集禁止ファイル: `tools/tests/*`、`schema-check/src/test/*`、`README.md`、`docs/*`、`AGENTS.md`。
   - OpenCode 完了確認コマンド（JDK 17 環境で実行）:
     - `python3 -m unittest tools/tests/test_pr_ci_required.py -v`（29/29 緑）
     - `python3 -m unittest discover -s tools/tests -v`（全件緑、skip 0、総数が `tools-tests.yml` の `expected` と一致）
     - `sbt -batch "schema-check/testOnly *ApiCompatibilitySpec *VersionAlignmentSpec"`（`ApiCompatibilitySpec` と `VersionAlignmentSpec` のビルド契約テストが緑；文書整合テスト 2 件は Antigravity の 3 文書更新で緑化）
     - `sbt -batch "++2.13.18 compile; Test/compile"`、`sbt -batch "++3.6.4 compile; Test/compile"`
     - `sbt -batch lint`
     - `sbt -batch "++2.13.18 mimaReportBinaryIssues"`、`sbt -batch "++3.6.4 mimaReportBinaryIssues"`
3. **Antigravity 文書担当（小段 2a の最終仕上げコミット）**:
   - OpenCode の実装コミット上に `README.md:26`、`docs/src/sphinx/overview.md:23`、`AGENTS.md`（106, 127–137, 169 行付近）を更新し、`sbt -batch "schema-check/test"` 全件緑を確認。
4. **中将（PR 作成・Branch Protection 差し替え・マージ）**:
   - 小段 2a の PR を作成し、CI の 6 本マトリクスと `PR CI Required` の緑を確認後、Branch Protection の必須チェック 9 本 → 6 本を差し替えてマージし、小段 2b へ進む。
