# 見つけた穴の台帳

点検やレビューで見つけた中と軽の穴を、issue にせずにここへ1行1件で書く。秘密が漏れる、データを失う、許可の範囲の外に届く、守りを素通りする、のどれかに当たる重い穴は、ここに書かずに issue にする。
各行には、場所、重さ（中か軽）、中身、見つけた所へのリンク、直す時を書く。直す時が来たら、その箇所を触る PR の中で直し、同じ PR でこの行を消す。

| 場所 | 重さ | 中身 | 見つけた所 | 直す時 |
| :-- | :-- | :-- | :-- | :-- |
| `replay-batch-refresh-interval` を設定した回復 | 中 | 範囲の末尾が削除済み行（`deleted = true`）で、その手前の未削除行がまだ索引に見えないと、回復はその行を届けずに成功することがある。その番号は以前の `deleteMessagesTo` の対象で、削除が途中で止まった場合や、削除時の索引の遅れで行を消し残した場合に起きる | [レビュー #1069](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069)、[削除時の索引の遅れ #1070](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1070) | 削除時の消し残しを直すときに、回復の保証を再確認する |
| refresh を設定した回復の強い読み | 軽 | 強い読みが応答しないと、アクターは `recovery-event-timeout` で止まるが、ジャーナルのリクエストはクライアントのタイムアウトまで続く。ジャーナルが回復の待ち時間を判定するのは、読みが戻り、索引を待つと決めたとき | [レビュー #1069](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069)（設計の第5回レビュー L11） | 強い読みのタイムアウトの設計を次に変えるとき |
| 公開 API ベースラインの生成器 `PublicApiSurface.scan` | 軽 | 型の本体内で深くネストした宣言も記録するため、`DynamoDBJournal` の初期化中だけで使う `factoryKey` の改名でも、公開 API を削除したと判定され、ベースラインの再生成が必要になる | [#1069 の生成器への指摘](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069#discussion_r4732424738) | 生成器を直す別件で、宣言を記録する深さを見直すとき |
| 窓付きリプレイの Quint モデル `GallMem` | 中 | 強い読みで複数の Live 行が見つかると、実装は全番号を覚えるが、モデルが覚えるのは最大の番号だけ。最大の行が消えた後、残りの番号を覚えたまま待つ実装の経路を検査できない | [#1069 の Live 行の記憶への指摘](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069#discussion_r4732424742) | Quint のモデルを実装に合わせる（2.0.0 の段5 でまとめて） |
| 窓付きリプレイの Quint モデルの待機上限 `CAP` | 中 | モデルは待った回数を固定値で制限する。実装が索引の進捗から測る `recovery-event-timeout` と、Unknown の読み直し回数の上限 `4 × batchSize` を別々に検査できない | [#1069 の待機上限への指摘](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1069#discussion_r4732424743) | Quint のモデルを実装に合わせる（2.0.0 の段5 でまとめて） |
