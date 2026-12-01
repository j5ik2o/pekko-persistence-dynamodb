# 見つけた穴の台帳

点検やレビューで見つけた中と軽の穴を、issue にせずにここへ1行1件で書く。秘密が漏れる、データを失う、許可の範囲の外に届く、守りを素通りする、のどれかに当たる重い穴は、ここに書かずに issue にする。
各行には、場所、重さ（中か軽）、中身、見つけた所へのリンク、直す時を書く。直す時が来たら、その箇所を触る PR の中で直し、同じ PR でこの行を消す。

| 場所 | 重さ | 中身 | 見つけた所 | 直す時 |
| :-- | :-- | :-- | :-- | :-- |
| `package.json` の `test:aislop` | 軽 | 検査の起動役のテスト（`aislop-check-bootstrap.mjs test`）を、このリポジトリの CI は流さない。正本のテストは j5ik2o/ci で流す、と元帥が決めた（2026-11-29） | 67e8e88a（`check:aislop` を PR CI Required に入れるテスト） | このリポジトリでは流さない（決め）。代わりに `check:aislop` を、枝 `ppd-aislop-ci` の PR で PR CI Required に入れる |
| `.github/workflows/ci.yml` の `on.push.paths` | 中 | `package.json`、`package-lock.json`、`scripts/**` が無い。これらだけを変えた main への push では CI が走らず、quint も、これから足す aislop のジョブも走らない。PR では必ず走る | 67e8e88a のテストの担当の報告 | `ci.yml` の `on.push.paths` を次に触るとき |
| `ci.yml` の `quint_seed` の要約（`the scheduled check covers this` と `weekly scheduled check` の文） | 軽 | 定期の検査は U5 まで入っていないのに、「定期の検査が補う」と案内している | [#1060 r4729957683](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957683) | U5 で定期の workflow を入れるとき |
| workflow の `actions/checkout` | 中 | `persist-credentials: false` が無く、読み取りのトークンが後の段（`npm ci` など）に残る。`ci.yml` では `lint`、`mima`、`test`、`quint`、`quint_seed` の5か所。`claude.yml`、`publish.yml`、`tools-tests.yml` も同じ | [#1060 r4729957686](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957686) | リポジトリ全体でそろえる PR で。ジョブごとには直さない |
| `ci.yml` の `quint_seed` の `classify` と `pr-summary` | 軽 | checkout が作業ツリーを作る前に落ちると、段のスクリプトを読めず、診断の成果物（`broken.json`）が残らない。判定は `not-checked` のまま | [#1060 r4729957690](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957690) | `quint_seed` を次に触るとき |
| `ci.yml` の `quint_seed` の `pr-summary` | 軽 | `changes` が手元でマージを作ったとき、最初の checkout は基準のコミットになる。そこで bundle の取得に落ちると、要約の `Test merge` に、確かめていない基準のコミットの SHA が出うる | [#1060 r4729957693](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957693) | `quint_seed` を次に触るとき |
| `ci.yml` の `quint_seed` の `Verdict` | 中 | `steps.specs.outcome` が `failure` の場合を扱わない。段が時間切れで止まり、`status=0` が残ると、`ok` を出しうる | [#1060 r4729957698](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957698) | U6 で `quint_seed` を必須にする前 |
| `tools/tests/test_quint_job.py` の docstring | 軽 | R-12 の根拠として `docs/design/quint-scheduled.md` を挙げているが、その文書は無い | [#1060 r4729957707](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957707) | `test_quint_job.py` を次に触るとき |
| `tools/tests/test_quint_seed_job.py` の時間の上限のテスト | 軽 | 段の上限の和をジョブの上限と比べるだけで、後の段（分類、成果物の保存、`Verdict`）とランナーの余裕を入れていない | [#1060 r4729957711](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1060#discussion_r4729957711) | `quint_seed` の時間の上限を次に変えるとき |
| `replay-batch-refresh-interval` を設定した回復 | 中 | 範囲の末尾が削除済み行（`deleted = true`）で、その手前の未削除行がまだ索引に見えないと、回復はその行を届けずに成功することがある。その番号は以前の `deleteMessagesTo` の対象で、削除が途中で止まった場合や、削除時の索引の遅れで行を消し残した場合に起きる | [レビュー #1069](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069)、[削除時の索引の遅れ #1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070) | 削除時の消し残しを直すときに、回復の保証を再確認する |
| refresh を設定した回復の強い読み | 軽 | 強い読みが応答しないと、アクターは `recovery-event-timeout` で止まるが、ジャーナルのリクエストはクライアントのタイムアウトまで続く。ジャーナルが回復の待ち時間を判定するのは、読みが戻り、索引を待つと決めたとき | [レビュー #1069](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069)（設計の第5回レビュー L11） | 強い読みのタイムアウトの設計を次に変えるとき |
| 公開 API ベースラインの生成器 `PublicApiSurface.scan` | 軽 | 型の本体内で深くネストした宣言も記録するため、`DynamoDBJournal` の初期化中だけで使う `factoryKey` の改名でも、公開 API を削除したと判定され、ベースラインの再生成が必要になる | [#1069 の生成器への指摘](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069#discussion_r4732424738) | 生成器を直す別件で、宣言を記録する深さを見直すとき |
