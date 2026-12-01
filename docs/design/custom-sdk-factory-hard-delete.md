# 独自 SDK factory を使う hard delete の対応経路設計（PPD 2.0.0）

対象 issue: [j5ik2o/pekko-persistence-dynamodb#1004](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1004#issuecomment-7282682937)
関連 PR: [j5ik2o/pekko-persistence-dynamodb#1077](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1077)
基準コミット: `origin/main` = `8e53c363783e9b4c67b46814a8003d5a769fbce1`

## 0. 目的と結論の要約

PPD 2.0.0 の公開前受け入れ条件（[#1004 コメント](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1004#issuecomment-7282682937)）は、単一試行（`retry=0`）を保証できない独自 SDK factory を使い下位行の削除が必要な既存構成について、「必要な接続設定を保つ移行、または単一試行を保証する対応経路を実証すること」である。実証できない構成の互換差を残す場合は、公開前にオーナーの明示的な受け入れが要る。

一次調査の結果は次の 3 点に整理できる。

1. **独自認証と基本 HTTP 設定は現行の標準設定へそのまま移行できる**（ただし設定適用コードに 3 件の既存バグがある）。`AWSCredentialsProviderProvider`（v1）および `AwsCredentialsProviderProvider`（v2）は通常クライアントと専用単一試行クライアントの双方で呼ばれており、DynamoDB Local の 4 経路（v1 同期/非同期、v2 同期/非同期）でそのまま動作する。
2. **独自 HTTP 輸送・TLS/mTLS・v2 プロキシ・別 HTTP 実装・v1 非同期 `ExecutorFactory` などの構成は、現行の標準設定では表現できず移行不能**である。これらに対し、標準ファクトリ（`V1/V2{Sync,Async}ClientFactory$Default`）の構築パイプライン内に **PPD 所有のビルダー／HTTP 輸送カスタマイズ SPI（6 設定キー）** を追加すれば、通常クライアントと専用単一試行クライアントの双方へ同一設定を適用しつつ、専用単一試行クライアントでは **全カスタマイズ後に PPD が無条件で `retry=0` と資源所有権を強制する**対応経路が技術的に成り立つ。
3. **完成済みまたはプロキシラップ済みの SDK クライアントを返すブラックボックス `*ClientFactory`、公開ドライバコンストラクタへのクライアント直接渡し、および DAX（`v1-dax` / `v2-dax`）は、技術的に単一試行を保証できない境界として残る**。これらは従来どおり下位削除時に最初の書込み前で `UnsupportedOperationException` により拒否し、2.0.0 公開前にオーナーの明示的な受け入れを得る。

---

## 1. 現行コードベースの一次調査（`8e53c363`）

### 1.1 独自 SDK factory 判定と専用単一試行クライアントの所有構造

- **判定点**:
  - `V1JournalRowWriteDriverFactory.create`（`journal/journal-v1/.../V1JournalRowWriteDriverFactory.scala:31-56`）および `V2JournalRowWriteDriverFactory.create`（`journal/journal-v2/.../V2JournalRowWriteDriverFactory.scala:31-56`）は、`f.getClass == classOf[V1SyncClientFactory.Default]`（他 3 経路も同様、厳密なクラス一致 `==`）の場合のみ `driver.arrangeOneAttemptLowerDelete()` を呼ぶ。
  - DAX ファクトリ（`V1DaxJournalRowWriteDriverFactory`、`V2DaxJournalRowWriteDriverFactory`）および公開コンストラクタ `new V1JournalRowWriteDriver(...)` / `new V2JournalRowWriteDriver(...)` は `arrangeOneAttemptLowerDelete()` を呼ばない。
- **変更前拒否**:
  - `HardDeleteExecution.stream`（`journal/journal-base/.../HardDeleteExecution.scala:77-85`）は、`lowerGroups.nonEmpty && !capability.oneAttemptLowerDeleteSupported` のとき最初の書込み（`writeTombstone`）前に `UnsupportedOperationException` で失敗する。下位行がない要求（最高番号のみ・空範囲）と通常の `PutItem` / `Query` はそのまま通る。
- **専用単一試行クライアント生成**:
  - **v1**: `V1ClientUtils.createV1OneAttemptAdapter`（`base/base-v1/.../V1ClientUtils.scala:38-87`）が `V1ClientBuilderUtils.setup{Sync,Async}` の結果に対し `oneAttemptClientConfiguration`（`PredefinedRetryPolicies.NO_RETRY_POLICY`、`setMaxErrorRetry(0)`、`setUseThrottleRetries(false)`）を適用して `build()` する。解放は `client.shutdown()`。
  - **v2**: `V2ClientUtils.createV2OneAttemptAdapter`（`base/base-v2/.../V2ClientUtils.scala:68-214`）が `V2HttpClientBuilderUtils.setup{Sync,Async}(pluginConfig).build()` で `httpClient` を構築した直後に `buildUnwinding(httpClient)` スコープへ入り、`oneAttemptOverrideConfiguration`（`RetryPolicy.builder().numRetries(0).build()`）、認証、エンドポイント、リージョンを設定して `builder.build()` する。解放は `closePair(() => client.close(), () => httpClient.close())`。Netty の `SdkEventLoopGroup` は `eventLoopGroupBuilder` として渡されているため（`V2HttpClientBuilderUtils.scala:91`）、`httpClient.close()` がイベントループも停止する。
- **遅延確保・dispose 競合・巻き戻し**:
  - `OneAttemptLowerDelete`（`journal/journal-base/.../OneAttemptLowerDelete.scala:40-88`）は単一の `synchronized` 境界で「未確保」「確保済み」「恒久クローズ済み」を区別する。初回確保失敗時は状態を保持せず（生成関数が部分確保を巻き戻す）、dispose が先なら初回確保・再確保とも `IllegalStateException` で失敗して送信 0、確保が先なら解放関数を厳密に 1 回だけ呼ぶ。ドライバの `dispose()` は `OneAttemptLowerDelete.closeAll` で専用輸送と通常クライアントを例外耐性付きで全解放する。
- **既存実証範囲**:
  - `CounterSpec.scala:370-425` および `docs/src/sphinx/release-notes.md:63-70` は、標準ビルダーへ委譲する記録専用 factory（`RecordingV{1,2}{Sync,Async}Factory`）を外して標準設定へ切り替える 4 経路を DynamoDB Local で実証済み。独自認証や独自 HTTP 設定が必要な構成は未検証のまま残っていた。

---

## 2. (A) 既存標準設定への移行で対応できる範囲と限界

### 2.1 独自認証（Custom Credentials）

| 構成要件 | 現行標準設定での対応可否 | 対応する設定キーと一次コード根拠 | 備考・限界 |
| :--- | :--- | :--- | :--- |
| 静的アクセスキー | **そのまま移行可** | `dynamo-db-client.access-key-id`, `secret-access-key`（`V1ClientBuilderUtils.scala:49-53,93-97`, `V2ClientBuilderUtils.scala:46-50,76-80`, `V2ClientUtils.scala:92-96,169-173`） | 非 `null` 時は下の CredentialsProvider 設定より優先され、Provider は無視される。 |
| SDK デフォルト認証チェーン（環境変数 / EC2 / ECS / IRSA 等） | **そのまま移行可** | 上記 2 キーおよび `aws-credentials-provider-*` を未設定（`null`） | 通常・単一試行クライアント双方が SDK 既定チェーンを使う。 |
| 独自 `AWSCredentialsProvider` (v1) / `AwsCredentialsProvider` (v2) | **そのまま移行可** | `dynamo-db-client.{v1,v2}.aws-credentials-provider-class-name`（`AWSCredentialsProviderProvider.scala:38-45`, `AwsCredentialsProviderProvider.scala:39-53`） | `DynamicAccessor` が受け付けるコンストラクタ（無引数 / `DynamicAccess` / `PluginConfig` / `JournalPluginConfig` / `PluginContext` / `JournalPluginContext`）を持つクラスに限る。 |
| STS AssumeRole / WebIdentity / Profile / 引数付きビルダー構築の認証 | **そのまま移行可** | `dynamo-db-client.{v1,v2}.aws-credentials-provider-provider-class-name`（`AWSCredentialsProviderProvider.scala:22-36`, `AwsCredentialsProviderProvider.scala:22-37`） | Provider クラスを 1 つ書けば任意の SDK 認証プロバイダを返せる。通常・単一試行クライアント双方で呼ばれる。 |
| `SdkAutoCloseable` な認証プロバイダの所有・共有 | **条件付き可（運用注意）** | 同上 | 通常クライアントと専用単一試行クライアントで `create` が最大 2 回呼ばれる。毎回新規にバックグラウンドスレッド付きプロバイダを返す場合は利用側で共有・解放設計が必要（AWS SDK v2 は外部から渡された `AwsCredentialsProvider` を `DynamoDbClient.close()` で自動 close しない）。 |
| DI コンテナ（Guice / Spring 等）からの直接オブジェクト注入 | **直接は不可** | `DynamicAccessor.scala:27-138`（クラス名文字列からのリフレクション生成のみ） | `ActorSystem` `Extension` 等を経由する軽量 Provider クラスで橋渡しが必要。 |

### 2.2 独自 HTTP 設定・クライアント設定（v1 / v2）

#### AWS SDK v1（`client-version = "v1"`, sync / async）

| 構成要件 | 現行標準設定での対応可否 | 一次コード根拠 | 備考・限界 |
| :--- | :--- | :--- | :--- |
| 基本接続・タイムアウト（`endpoint`, `region`, `protocol`, `local-address`, `connection-timeout`, `socket-timeout`, `request-timeout`, `client-execution-timeout`） | **そのまま移行可** | `V1ClientConfigurationUtils.scala:39-86`, `V1ClientBuilderUtils.scala:59-65,106-112` | 通常・単一試行双方に反映。 |
| コネクションプール・ソケット（`max-connections`, `connection-ttl`, `connection-max-idle`, `validate-after-inactivity`, `use-reaper`, `use-tcp-keep-alive`, `use-expect-continue`, `socket-*-buffer-size-hint`, `use-gzip`） | **そのまま移行可** | `V1ClientConfigurationUtils.scala:45,87-109,121` | 通常・単一試行双方に反映。 |
| HTTP ヘッダ・UA・署名・DNS・乱数・メトリクス・監視・リクエストハンドラ | **ほぼ移行可（キー不一致 1 件あり）** | `V1ClientConfigurationUtils.scala:46-47,97,110-127`, `V1ClientBuilderUtils.scala:30-47,75-91` | **不具合**: `reference.conf:194` は `request-handlers-class-name = null` だが `DynamoDBClientV1Config.scala:36` は `request-handler-class-names`（`Vector[String]`）を読む。`request-handlers-provider-class-name` を使えば回避可能。 |
| HTTP プロキシ（`proxy-host`, `proxy-port`, `proxy-username`, `proxy-password`, `proxy-domain`, `proxy-workstation`, `non-proxy-hosts`, `proxy-authentication-methods`, `disable-socket-proxy`） | **一部バグあり** | `V1ClientConfigurationUtils.scala:52-65` | **不具合（要修正）**: `V1ClientConfigurationUtils.scala:52` が `proxyProtocol.foreach { v => result.setProtocol(Protocol.valueOf(v)) }` となっており、`setProxyProtocol` ではなくエンドポイント側の `setProtocol` を上書きしてしまう。`proxy-protocol` 未指定なら HTTP プロキシは動作する。 |
| TLS / mTLS / カスタム `SSLContext` / `ConnectionSocketFactory`（`withTlsKeyManagersProvider`, `getApacheHttpClientConfig.withSslSocketFactory`） | **移行不能** | `V1ClientConfigurationUtils.scala:128`（コメントアウトのみ、設定キーなし） | (B) の対応経路が必要。 |
| プロキシ Preemptive Basic 認証（`withPreemptiveBasicProxyAuth`） | **移行不能** | `V1ClientConfigurationUtils.scala:98`（コメントアウトのみ、設定キーなし） | (B) の対応経路が必要。 |
| v1 Async の独自 `ExecutorFactory`（`withExecutorFactory`） | **移行不能** | `V1ClientBuilderUtils.scala:69-114`（呼び出しなし） | (B) の対応経路が必要。 |
| （参考）専用単一試行クライアントでの `V1ClientConfigurationUtils.setup` 二重呼び出し | **現行の無駄（改善対象）** | `V1ClientUtils.scala:57-59,64-66` | `V1ClientBuilderUtils.setup{Sync,Async}` 内で 1 回、直後の `oneAttemptClientConfiguration` で 2 回呼ばれるため、カスタム Provider が 2 回走る。 |

#### AWS SDK v2（`client-version = "v2"`, sync / async）

| 構成要件 | 現行標準設定での対応可否 | 一次コード根拠 | 備考・限界 |
| :--- | :--- | :--- | :--- |
| 基本接続・タイムアウト・プール（v2 sync: `ApacheHttpClient` / v2 async: `NettyNioAsyncHttpClient` の基本項目、`api-call-timeout`, `api-call-attempt-timeout`, `headers`） | **一部バグあり** | `V2HttpClientBuilderUtils.scala:29-94`, `V2ClientOverrideConfigurationBuilderUtils.scala:33-78` | **不具合（要修正）**: `V2HttpClientBuilderUtils.scala:35,37` の `connectionTimeout` / `connectionAcquisitionTimeout` のゼロ判定が誤って `if (socketTimeout != Duration.Zero)` になっている。`socket-timeout > 0` かつ `connection-timeout = 0s` で `ApacheHttpClient` が `IllegalArgumentException` で落ち、`socket-timeout = 0s` では両タイムアウトが無視される。 |
| インターセプタ・メトリクス（`execution-interceptor-provider-class-name`, `metric-publishers-provider-class-names`, `metric-publisher-class-names`） | **一部バグあり** | `DynamoDBClientV2Config.scala:88-122`, `V2ClientOverrideConfigurationBuilderUtils.scala:53-56,72-76` | **不具合（要修正）**: `DynamoDBClientV2Config.scala:101` が `execution-interceptor-class-names` を `MetricPublisherClassName` で型検証しているため、`ExecutionInterceptor` クラスを指定すると起動時に `IllegalArgumentException` で失敗する。`execution-interceptor-provider-class-name` を使えば回避可能。 |
| `retry-mode` の設定 | **現行バグ（通常クライアント側）** | `V2ClientOverrideConfigurationBuilderUtils.scala:40-52` | `retryMode` 適用直後に `RetryPolicyProvider.Default` が `RetryPolicy.defaultRetryPolicy()` で上書きする（専用単一試行クライアントは `numRetries(0)` で上書きするため影響しない）。 |
| **HTTP プロキシ全般**（`ApacheHttpClient.Builder.proxyConfiguration` / `NettyNioAsyncHttpClient.Builder.proxyConfiguration` / `httpRoutePlanner` / proxy 認証） | **移行不能** | `V2HttpClientBuilderUtils.scala:53-56`（コメントアウトのみ）, `SyncClientConfig.scala`, `AsyncClientConfig.scala`（キーなし） | **v2 における最大の移行不能ギャップ**。(B) の対応経路が必要。 |
| **TLS / mTLS / カスタム証明書ストア**（`tlsKeyManagersProvider`, `tlsTrustManagersProvider`, `socketFactory`, `sslProvider`, `tlsNegotiationTimeout`） | **移行不能** | `V2HttpClientBuilderUtils.scala:55-56,60-94`（設定キーなし） | (B) の対応経路が必要。 |
| **別 HTTP クライアント実装への差し替え**（`UrlConnectionHttpClient`, `AwsCrtHttpClient`, `AwsCrtAsyncHttpClient` 等）および Netty/Apache 低レベル設定（`dnsResolver`, `useNonBlockingDnsResolver`, `putChannelOption`, `tcpKeepAlive` on async, `protocolNegotiation`） | **移行不能** | `V2HttpClientBuilderUtils.scala:31,61`（`ApacheHttpClient` / `NettyNioAsyncHttpClient` 固定） | (B) の対応経路が必要。 |
| **ビルダーレベル設定**（`dualstackEnabled`, `fipsEnabled`, `endpointProvider`, `defaultsMode`, `accountIdEndpointMode`, `endpointDiscoveryEnabled`, v2 async の `asyncConfiguration`, `overrideConfiguration` の `defaultProfileFile` / `putAdvancedOption` 等） | **移行不能** | `V2ClientBuilderUtils.scala:36-94`, `V2ClientUtils.scala:79-188` | (B) の対応経路が必要。 |

---

## 3. (B) 単一試行（`retry=0`）を保証する対応経路の設計

### 3.1 設計方針と代替案の比較

独自 SDK factory の利用者が標準設定へ移せない理由の本質は、「認証・HTTP 輸送（プロキシ・TLS・別 HTTP 実装）・ビルダー設定を Java/Scala コードで組み立てたいが、既存の `*ClientFactory.create` は完成済みクライアントを返すブラックボックスであり、PPD が `retry=0` と資源所有権を強制できない」点にある。

| 案 | 概要 | 評価 |
| :--- | :--- | :--- |
| 案 1: 個別 HOCON キーの追加のみ（proxy 等） | `reference.conf` にプロキシキーだけ足す | TLS (`SSLContext`/`TlsTrustManagersProvider`)、別 HTTP 実装 (`UrlConnectionHttpClient`/`AwsCrtHttpClient`)、`ExecutorFactory`、`DynamoDbEndpointProvider` 等は表現できず、イタチごっこになる。 |
| 案 2: 独自 `*ClientFactory` に自己申告の `createOneAttempt()` を許可 | ユーザー factory が自分で `retry=0` クライアントを返す | **却下**。PPD が `retry=0` を強制できず、リトライ設定漏れ・共有クライアント誤 close・v2 `SdkHttpClient` リークを構造的に防げない。 |
| **案 3（採用）: PPD 所有のビルダー／HTTP 輸送カスタマイズ SPI（6 設定キー）＋既存設定バグ 3 件の修正** | 標準 `$Default` ファクトリの構築パイプライン内に公式フックを設け、通常・専用単一試行の双方へ同一カスタマイズを適用し、専用単一試行クライアントでは **全カスタマイズ完了後に PPD が無条件で `retry=0` と資源所有権を強制する** | **採用**。認証・プロキシ・TLS・別 HTTP 実装・`ExecutorFactory`・ビルダー設定をすべて表現でき、MiMa 100% 互換のまま全不変条件を構造的に強制できる。 |

### 3.2 公式カスタマイズ SPI の仕様（6 設定キー）

すべて省略可能（既定値 `null`）、`j5ik2o.dynamo-db-defaults.dynamo-db-client` 配下に定義し、既存の `DynamicAccessor` で生成する（無引数 / `DynamicAccess` / `PluginConfig` / `JournalPluginConfig` / `PluginContext` / `JournalPluginContext` コンストラクタをすべてサポート）。

| 設定キー（`dynamo-db-client.` 配下） | 契約型（JDK 標準関数型インターフェース + 既存 AWS SDK 型） | 適用箇所 |
| :--- | :--- | :--- |
| `v1.sync-client-builder-customizer-class-name` | `java.util.function.Consumer[com.amazonaws.services.dynamodbv2.AmazonDynamoDBClientBuilder]` | `V1ClientBuilderUtils.setupSync`（通常）および `V1ClientUtils.createV1SyncClientOneAttempt`（単一試行） |
| `v1.async-client-builder-customizer-class-name` | `java.util.function.Consumer[com.amazonaws.services.dynamodbv2.AmazonDynamoDBAsyncClientBuilder]` | `V1ClientBuilderUtils.setupAsync`（通常）および `V1ClientUtils.createV1AsyncClientOneAttempt`（単一試行） |
| `v2.sync.http-client-builder-provider-class-name` | `java.util.function.Function[software.amazon.awssdk.http.apache.ApacheHttpClient.Builder, software.amazon.awssdk.http.SdkHttpClient.Builder[_]]` | `V2ClientBuilderUtils.setupSync`（通常）および `V2ClientUtils.createV2SyncClientOneAttempt`（単一試行） |
| `v2.sync.client-builder-customizer-class-name` | `java.util.function.Consumer[software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder]` | `V2ClientBuilderUtils.setupSync`（通常）および `V2ClientUtils.createV2SyncClientOneAttempt`（単一試行） |
| `v2.async.http-client-builder-provider-class-name` | `java.util.function.Function[software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient.Builder, software.amazon.awssdk.http.async.SdkAsyncHttpClient.Builder[_]]` | `V2ClientBuilderUtils.setupAsync`（通常）および `V2ClientUtils.createV2AsyncClientOneAttempt`（単一試行） |
| `v2.async.client-builder-customizer-class-name` | `java.util.function.Consumer[software.amazon.awssdk.services.dynamodb.DynamoDbAsyncClientBuilder]` | `V2ClientBuilderUtils.setupAsync`（通常）および `V2ClientUtils.createV2AsyncClientOneAttempt`（単一試行） |

**なぜ v2 の HTTP 輸送カスタマイズが `SdkHttpClient` ではなく `SdkHttpClient.Builder[_]` を返す `Function` なのか**:
- 利用者が `ApacheHttpClient.Builder` / `NettyNioAsyncHttpClient.Builder` にプロキシ・TLS・`dnsResolver` 等を足す場合は引数のビルダーを変更してそのまま返せ、別実装（`UrlConnectionHttpClient.builder()`、`AwsCrtHttpClient.builder()` 等）へ差し替える場合は新ビルダーを返せる。
- **最重要の所有権保証**: 完成済みの `SdkHttpClient` ではなく **ビルダー** を返させることで、**PPD 自身が `.build()` を呼び、直後に `buildUnwinding(httpClient)` を開始し、`driver.dispose()` で `closePair(() => client.close(), () => httpClient.close())` を実行できる**。これにより、後続の認証プロバイダやビルダーカスタマイズや `builder.build()` が失敗しても HTTP クライアントのリークが構造的に 0 になる。

### 3.3 専用単一試行クライアントにおける `retry=0` と所有権の強制手順

#### v1（`V1ClientUtils.createV1{Sync,Async}ClientOneAttempt`）

1. `V1ClientBuilderUtils.setup{Sync,Async}(pluginContext)` と同じ手順で `ClientConfiguration`・各種 Provider・認証・エンドポイント・リージョンを設定したビルダーを用意する（`V1ClientConfigurationUtils.setup` は 1 クライアントあたり 1 回のみ実行する）。
2. `sync-client-builder-customizer-class-name` / `async-client-builder-customizer-class-name` が指定されていれば `customizer.accept(builder)` を呼ぶ。
3. **post-customizer 強制（単一試行専用）**:
   - `val enforcedCc = Option(builder.getClientConfiguration).map(new ClientConfiguration(_)).getOrElse(V1ClientConfigurationUtils.setup(pluginContext))`
     - `new ClientConfiguration(other)` が `proxyProtocol`, `proxyHost`, `proxyPort`, `preemptiveBasicProxyAuth`, `tlsKeyManagersProvider`, `apacheHttpClientConfig` (`sslSocketFactory`), `dnsResolver`, `headers` 等をすべて複製することを AWS SDK 1.12.797 のバイトコードで確認済み。防御的コピーにより、利用者が共有 `ClientConfiguration` を渡した場合でも元の設定を汚染しない。
   - `enforcedCc.setRetryPolicy(PredefinedRetryPolicies.NO_RETRY_POLICY)`
   - `enforcedCc.setMaxErrorRetry(0)`
   - `enforcedCc.setUseThrottleRetries(false)`
   - `enforcedCc.setRetryMode(RetryMode.LEGACY)`
     - AWS SDK 1.12.797 の `RetryPolicyAdapter.shouldRetry` は `!maxRetriesExceeded && isRetryable` であり、`NO_RETRY_POLICY` の `NO_RETRY_CONDITION` は無条件で `false` を返すため、`AWS_MAX_ATTEMPTS` 環境変数や `RetryMode.STANDARD` / `ADAPTIVE` が設定されていても自動再送は 0 回となる。
   - `builder.setClientConfiguration(enforcedCc)` を設定し、直後に `builder.build()` を呼ぶ。
4. `client.shutdown()` が Apache HTTP コネクションプールおよび（async 時の）`ExecutorFactory` 生成 `ExecutorService` を解放する。

#### v2（`V2ClientUtils.createV2{Sync,Async}ClientOneAttempt`）

1. `V2HttpClientBuilderUtils.resolve{Sync,Async}HttpClientBuilder(pluginContext)`:
   - 既定ビルダー（`setupSync(pluginConfig)` / `setupAsync(pluginConfig)`）を作成し、`http-client-builder-provider-class-name` が設定されていれば `provider.apply(defaultBuilder)` を呼ぶ。戻り値が `null` なら即座に `IllegalArgumentException` を投げる（まだ HTTP クライアントは未確保）。
2. `val httpClient = httpBuilder.build()` を呼び、**直後に `buildUnwinding(httpClient)` スコープへ入る**。
3. `builder`（`DynamoDbClient.builder()` / `DynamoDbAsyncClient.builder()`）に `httpClient`、`oneAttemptOverrideConfiguration(pluginContext)`、認証（静的キーまたは `AwsCredentialsProviderProvider`）、`endpointOverride`、`region` を設定する。
4. `client-builder-customizer-class-name` が設定されていれば `customizer.accept(builder)` を呼ぶ。
5. **post-customizer 強制（単一試行専用、すべて `buildUnwinding(httpClient)` 内で実行）**:
   - **プラグイン拒否**: `if (!builder.plugins().isEmpty)` なら `IllegalArgumentException` を投げる。`SdkPlugin.configureClient` は `builder.build()` 内部で `overrideConfiguration` の後に実行されるため、プラグインによる `retryStrategy` / `retryPolicy` の再有効化を構造的に封じる。投げられた例外は `buildUnwinding(httpClient)` により `httpClient` を即 close して伝播する。
   - **HTTP 所有権の再固定**: `builder.httpClient(httpClient)` を再度呼ぶ。customizer が `builder.httpClient(other)` で差し替えようとしても無効化され、`builder.httpClientBuilder(other)`（または `builder.httpClient(null).httpClientBuilder(other)`）を呼んでいた場合は `builder.build()` 内で SDK が `IllegalStateException("The httpClient and the httpClientBuilder can't both be configured.")` を投げ、`buildUnwinding(httpClient)` が即 close する。
   - **リトライ 0 強制**:
     ```scala
     val enforcedOverride = Option(builder.overrideConfiguration())
       .map(_.toBuilder)
       .getOrElse(V2ClientOverrideConfigurationBuilderUtils.setup(pluginContext))
       .retryPolicy(RetryPolicy.builder().numRetries(0).build())
       .build()
     builder.overrideConfiguration(enforcedOverride)
     ```
     - AWS SDK 2.41.10 の `ClientOverrideConfiguration$DefaultBuilder.retryPolicy(RetryPolicy)` は `RETRY_POLICY` を設定すると同時に `CONFIGURED_RETRY_STRATEGY = null`、`CONFIGURED_RETRY_CONFIGURATOR = null`、`CONFIGURED_RETRY_MODE = null` をすべてクリアすることをバイトコードで確認済み。これにより、customizer が `retryPolicy(5)`・`retryStrategy(RetryMode.STANDARD)`・`retryStrategy(DefaultRetryStrategy)`・`overrideConfiguration(null)` のいずれを試みても、ヘッダ・タイムアウト・インターセプタ・メトリクスを保ったまま `numRetries(0)` が強制される。
6. `(builder.build(), httpClient)` を返し、解放関数は既存の `closePair(() => client.close(), () => httpClient.close())` を使用する。

### 3.4 変更対象ファイル一覧（本番実装担当向け）

本番実装担当（OpenCode `ollama/deepseek-v4.1-flash:1017-cloud`）の編集対象は以下の **11 ファイル（プロダクトコード・`reference.conf` のみ）** に限定する。`docs/src/sphinx/customize.md` および `docs/src/sphinx/release-notes.md` は OpenCode の対象から除外し、別担当（Antigravity）で更新する。

**公開 API 制約（`ApiCompatibilitySpec` 対策）**: `schema-check` の `ApiCompatibilitySpec` は公開モジュールの public 宣言の削除だけでなく**新規追加も失敗**とする。そのため、以下で追加する新規設定キー定数、`ExecutionInterceptor` クラス名定数、および `sourceConfig` リーダ・ヘルパーメソッドは**すべて `private[dynamodb] val` / `private[dynamodb] def` に限定**し、public 宣言を一切増やさないこと。

| モジュール | ファイルパス | 変更内容 |
| :--- | :--- | :--- |
| `base` | `base/base/src/main/resources/reference.conf` | `dynamo-db-client.v1` に 2 キー、`dynamo-db-client.v2.sync` に 2 キー、`dynamo-db-client.v2.async` に 2 キー（すべて既定値 `null`）を追加。 |
| `base` | `base/base/src/main/scala/.../config/client/v1/DynamoDBClientV1Config.scala` | 新規設定キー定数を **`private[dynamodb] val`** として追加し、`fromConfig` 内で `ClassCheckUtils.requireClassByName("java.util.function.Consumer", ..., classNameValidation)` により検証（型違いは `IllegalArgumentException`、未存在クラスは `ClassNotFoundException`）。`private[dynamodb] def` リーダ（`sourceConfig` 参照）を追加。case class フィールドと public 宣言は増やさない。 |
| `base` | `base/base/src/main/scala/.../config/client/v2/DynamoDBClientV2Config.scala` | (1) 既存バグ修正: `executionInterceptorClassNames` の検証先を `software.amazon.awssdk.core.interceptor.ExecutionInterceptor` へ修正（定数化する場合は必ず **`private[dynamodb] val`** とする）。(2) `sync`/`async` の各 2 キー定数を **`private[dynamodb] val`** とし、`ClassCheckUtils.requireClassByName`（`Function` / `Consumer`、`classNameValidation` 付き）で検証（型違いは `IllegalArgumentException`、未存在クラスは `ClassNotFoundException`）。case class フィールドと public 宣言は増やさない。 |
| `base` | `base/base/src/main/scala/.../config/client/v2/SyncClientConfig.scala` | 新規設定キー定数（**`private[dynamodb] val`**）と `private[dynamodb] def httpClientBuilderProviderClassName` / `clientBuilderCustomizerClassName`（`sourceConfig` から読取）を追加。case class フィールドと public 宣言は増やさない。 |
| `base` | `base/base/src/main/scala/.../config/client/v2/AsyncClientConfig.scala` | 新規設定キー定数（**`private[dynamodb] val`**）と `private[dynamodb] def httpClientBuilderProviderClassName` / `clientBuilderCustomizerClassName`（`sourceConfig` から読取）を追加。case class フィールドと public 宣言は増やさない。 |
| `base-v1` | `base/base-v1/src/main/scala/.../utils/V1ClientConfigurationUtils.scala` | 既存バグ修正: L52 を `result.setProxyProtocol(Protocol.valueOf(v))` へ修正。 |
| `base-v1` | `base/base-v1/src/main/scala/.../utils/V1ClientBuilderUtils.scala` | `setupSync` / `setupAsync` 内で `sync-client-builder-customizer-class-name` / `async-client-builder-customizer-class-name` を適用。`ClientConfiguration` 構築を 1 回に整理（追加ヘルパーは `private[dynamodb]` または `private[utils]`）。 |
| `base-v1` | `base/base-v1/src/main/scala/.../utils/V1ClientUtils.scala` | `createV1SyncClientOneAttempt` / `createV1AsyncClientOneAttempt` で customizer 適用後に `new ClientConfiguration(builder.getClientConfiguration)` へ `NO_RETRY_POLICY` / `maxErrorRetry(0)` / `useThrottleRetries(false)` / `RetryMode.LEGACY` を強制。 |
| `base-v2` | `base/base-v2/src/main/scala/.../utils/V2HttpClientBuilderUtils.scala` | (1) 既存バグ修正: L35 を `if (connectionTimeout != Duration.Zero)`、L37 を `if (connectionAcquisitionTimeout != Duration.Zero)` へ修正。(2) `private[dynamodb] def resolveSyncHttpClientBuilder` / `resolveAsyncHttpClientBuilder` を追加（`null` 返却時は `IllegalArgumentException`）。 |
| `base-v2` | `base/base-v2/src/main/scala/.../utils/V2ClientBuilderUtils.scala` | `setupSync` / `setupAsync` で `resolve{Sync,Async}HttpClientBuilder` と `client-builder-customizer` を適用（HTTP 構築後の例外時は `buildUnwinding` で解放）。 |
| `base-v2` | `base/base-v2/src/main/scala/.../utils/V2ClientUtils.scala` | `createV2SyncClientOneAttempt` / `createV2AsyncClientOneAttempt` で `resolve{Sync,Async}HttpClientBuilder` → `buildUnwinding(httpClient)` → `client-builder-customizer` → `plugins().isEmpty` 検証 → `httpClient(httpClient)` 再固定 → `overrideConfiguration` `numRetries(0)` 強制を実行。 |

**別担当（Antigravity）で更新するドキュメント（OpenCode の対象外）**:
- `docs/src/sphinx/customize.md`, `docs/src/sphinx/release-notes.md` — 6 つのカスタマイズキー、移行手順、残存境界（ブラックボックス factory / DAX / 直接コンストラクタ）を記載。

※ `journal-v1` / `journal-v2` / `journal-base` のドライバ・ファクトリ判定（`f.getClass == classOf[...Default]`、`OneAttemptLowerDelete`、`HardDeleteExecution`）は **変更不要** である。

### 3.5 公開 API・MiMa 互換性への影響（1.x 互換 / 2.0 での位置づけ）

- **1.5.0 に対する MiMa バイナリ互換性および `ApiCompatibilitySpec` 互換性**:
  - `DynamoDBClientV1Config`、`DynamoDBClientV2Config`、`SyncClientConfig`、`AsyncClientConfig` の case class パラメータを変更せず、新規設定キー定数、`ExecutionInterceptor` クラス名定数、および `sourceConfig: Config` から読むリーダをすべて **`private[dynamodb] val` / `private[dynamodb] def`** に限定する。
  - `V1ClientBuilderUtils`、`V2HttpClientBuilderUtils`、`V2ClientBuilderUtils` の既存 public メソッドシグネチャは一切変更せず、追加ヘルパーも `private[dynamodb]` 以下に限定する。
  - 新規公開トレイトを追加せず、JDK 標準関数型インターフェース（`java.util.function.Consumer` / `Function`）と既存 AWS SDK ビルダー型を用いる。
  - したがって **13 の公開モジュールすべてで Scala 2.12 / 2.13 / 3.6 の MiMa が `mimaBinaryIssueFilters` 追加 0 で通過し、`schema-check/public-api-baseline.txt` の変更も 0（追加 0・削除 0）で `ApiCompatibilitySpec` が通過する**。
- **2.0.0 での位置づけ**:
  - 1.x のカスタム `*ClientFactory` 利用者が、独自認証・独自 HTTP/TLS/プロキシ・別 HTTP 実装・`ExecutorFactory` を保ったまま `$Default` ファクトリ + 公式カスタマイズフックへ移行できる正式経路となる。
  - Snapshot / State プラグインも共通の `PluginConfig.clientConfig` と `V1/V2ClientBuilderUtils` を共有しているため、同じ設定キーが全プラグインで一貫して動作する。

### 3.6 守る不変条件

| ID | 不変条件 | 強制機構 |
| :--- | :--- | :--- |
| **I1: 変更前拒否** | 未認定のブラックボックス `*ClientFactory`（`Default` のサブクラスや新 customizer キー併用時を含む）、`V1/V2JournalRowWriteDriver` 公開コンストラクタ、`v1-dax` / `v2-dax` は、下位行が存在する hard delete を最初の書込み前に `UnsupportedOperationException` で拒否し、全行の全属性を保持する。 | `V1/V2JournalRowWriteDriverFactory` の厳密クラス一致 `f.getClass == classOf[...Default]` と `HardDeleteExecution.stream` の preflight チェック。 |
| **I2: 下位削除の単一試行保証** | 認定経路（標準設定・公式 customizer 利用時）では、customizer が `maxErrorRetry(5)`・`RetryMode.STANDARD`・`RetryPolicy`・`RetryStrategy` 等を設定しても、専用下位削除クライアントは必ず `retry=0`（単一試行）で送信し、応答欠損時に後続下位行を削除せず失敗する。通常クライアントの `PutItem`/`Query` リトライは維持される。 | v1: post-customizer で `new ClientConfiguration` に `NO_RETRY_POLICY` + `maxErrorRetry(0)` + `useThrottleRetries(false)` + `RetryMode.LEGACY` を強制。v2: post-customizer で `plugins().isEmpty` 確認後に `overrideConfiguration.toBuilder.retryPolicy(numRetries(0))` を強制。 |
| **I3: 資源リーク 0** | 専用クライアントは最初の下位削除まで遅延確保される。確保途中の provider / customizer / `builder.build()` 失敗時は直前までに確保した専用 `SdkHttpClient` / `SdkAsyncHttpClient`（および `eventLoopGroupBuilder` 経由の Netty イベントループ）を即時解放し、通常クライアントは稼働を続ける。`driver.dispose()` 時は専用・通常の全所有資源を例外耐性付きで解放する。 | `OneAttemptLowerDelete` の遅延確保、`V2ClientUtils.buildUnwinding(httpClient)`、`closePair`、`OneAttemptLowerDelete.closeAll`。 |
| **I4: dispose 競合時の送信 0** | `driver.dispose()` と下位削除の専用輸送確保が競合しても、dispose が先に確定すれば初回確保・再確保とも失敗して下位 `DeleteItem` は 0 件、確保が先に確定すれば所有資源は厳密に 1 回だけ解放される。 | `OneAttemptLowerDelete` の単一 `synchronized` 境界（既存実装をそのまま維持）。 |

### 3.7 壊しうる入力と防御

| 壊しうる入力 | 期待挙動 |
| :--- | :--- |
| 2 回目（専用単一試行クライアント構築時）の `AwsCredentialsProviderProvider` / `AWSCredentialsProviderProvider` 例外 | v2 は `buildUnwinding(httpClient)` が専用 HTTP クライアントを即時 `close()` し、元の例外を伝播。v1 は `builder.build()` 前のため資源確保 0。通常クライアントの `Query` は継続利用可能。下位 `DeleteItem` は 0 件。 |
| `http-client-builder-provider-class-name` が `null` を返す、または例外を送出 | `httpBuilder.build()` 前に `IllegalArgumentException` または元の例外で失敗。資源確保 0。 |
| `client-builder-customizer-class-name` が 2 回目で例外を送出 | v2 は `buildUnwinding(httpClient)` が専用 HTTP クライアントを即時 `close()`。v1 は `builder.build()` 前のため資源確保 0。 |
| customizer が retry 再有効化を試みる（v1: `maxErrorRetry(5)`, `retryMode(STANDARD)`, `useThrottleRetries(true)`, custom `RetryPolicy` / v2: `retryPolicy(5)`, `retryStrategy(STANDARD)`, `overrideConfiguration(null)`） | post-customizer 強制がすべて上書き・クリアし、専用下位削除は 1 試行に固定される。 |
| v2 customizer が `builder.addPlugin(...)` を登録 | 専用単一試行クライアント構築時に `builder.plugins().nonEmpty` で `IllegalArgumentException` により拒否し、`buildUnwinding(httpClient)` で専用 HTTP クライアントを即時 `close()`。 |
| v2 customizer が `builder.httpClient(other)` や `builder.httpClient(null).httpClientBuilder(other)` で所有権乗っ取りを試みる | post-customizer の `builder.httpClient(httpClient)` 再固定により、差し替えは無効化され、`httpClientBuilder` 併用は SDK が `IllegalStateException` で拒否し `buildUnwinding(httpClient)` で解放される。 |
| `driver.dispose()` 時の片側 `close()` 例外 | `closePair` および `OneAttemptLowerDelete.closeAll` が残りの資源もすべて解放し、最初の例外に後続例外を suppressed として添付する（自己抑制なし）。 |
| 未認定ブラックボックス `*ClientFactory` と新 customizer キーの併用 | `f.getClass == classOf[...Default]` が `false` のままのため、下位削除は従来どおり変更前に `UnsupportedOperationException` で拒否される。 |
| 存在しないクラス名・型違いの customizer クラス名 | `DynamoDBClientV1Config.fromConfig` / `DynamoDBClientV2Config.fromConfig` の `ClassCheckUtils.requireClassByName` により設定読込時に即拒否する（該当 `client-version` 選択時のみ検証）。型違い（`expectedClass.isAssignableFrom` 不一致）は `IllegalArgumentException`、未存在クラスは `ClassCheckUtils` が `ClassNotFoundException` をそのまま再送出する。 |
| v2 async customizer が `eventLoopGroupBuilder(...)` ではなく共有の既構築 `eventLoopGroup(...)` を渡す | Netty の仕様どおり `httpClient.close()` は共有イベントループを停止せず呼び出し元の所有権を保つ（専用イベントループを自動解放したい場合は `eventLoopGroupBuilder(...)` を渡すことをドキュメントに明記する）。 |

### 3.8 なお実証不能・非互換が残る境界（オーナー明示受入の対象）

本設計 (B) を実装しても、以下の境界は技術的に解消不能またはローカル検証の範囲外として残る。PPD 2.0.0 公開前にオーナーの明示的な受け入れ（または別件としての実環境検証）が必要である。

1. **任意の完成済み・ラップ済み SDK クライアントを返すブラックボックス `*ClientFactory`**:
   - 例: 動的プロキシで `AmazonDynamoDB` / `DynamoDbClient` をラップする factory、外部で構築済みの共有 SDK クライアントを返す factory、`V1/V2*ClientFactory.Default` を継承して `create` を上書きする factory。
   - 理由: 完成済みクライアントの内部リトライ設定・HTTP プール所有権を PPD から安全に検査・変更できないため。下位行ありの hard delete は変更前拒否（`UnsupportedOperationException`）を維持する。
2. **`V1JournalRowWriteDriver` / `V2JournalRowWriteDriver` 公開コンストラクタへのクライアント直接渡し**:
   - 理由: 呼び出し元から渡された任意クライアントの由来・所有権・リトライ設定を証明できないため。変更前拒否を維持する。
3. **DAX（`v1-dax`, `v2-dax`）**:
   - 理由: DAX クラスタ SDK には非キャッシュ単一試行の下位削除経路がなく、実 DAX での挙動も未検証のため。変更前拒否を維持する。
4. **`journal-row-driver-wrapper-class-name` 構成**:
   - 理由: 設計 5.8（M14）どおり起動警告付きで既存レガシー削除経路を維持しており、単一試行保証の対象外。
5. **DI コンテナからのインスタンス直接注入**:
   - `DynamicAccessor` のクラス名解決仕様上、DI 管理オブジェクトをそのまま設定へ渡すことはできない。`ActorSystem` `Extension` 等を経由する軽量 customizer / provider クラスへの書き換えが必要。
6. **v2 `SdkPlugin` を使う構成**:
   - 専用単一試行クライアントでは `SdkPlugin` が `build()` 内部で retry を再有効化し得るため拒否する。
7. **実 AWS・実 DAX・実企業プロキシ・実 TLS/mTLS・IAM・課金**:
   - 本設計および回帰テストが実証するのは DynamoDB Local＋ループバック HTTP フォワードプロキシ＋応答欠損プロキシ上の 4 経路である。実 AWS での TLS/mTLS・認証・課金は未計測。

---

## 4. 固定回帰テストの構成と現行 `main` での実測結果

※ 本作業では `src/main` を一切編集せず、テストコードのみを固定した。

### 4.1 テストファイル一覧

1. `base/base-v1/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/utils/V1CustomClientBuilderSpec.scala`（Docker 不要）
   - (A) 対照: 現行標準 HTTP 設定・独自 `AWSCredentialsProviderProvider`（GREEN）
   - (A) 既存バグ回帰: `proxy-protocol = "HTTP"` + `protocol = "HTTPS"` が `setProtocol` を上書きしないこと（現行 RED）
   - (B) SPI 回帰: `sync/async-client-builder-customizer-class-name` 適用、retry 改変の無力化（`NO_RETRY_POLICY` / `maxErrorRetry=0` / `useThrottleRetries=false` / `RetryMode.LEGACY`）、v1 async `ExecutorFactory` 適用、不正クラス名拒否（現行 RED）
2. `base/base-v2/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/utils/V2CustomClientBuilderSpec.scala`（Docker 不要）
   - (A) 対照: 現行標準 HTTP 設定・独自 `AwsCredentialsProviderProvider`（GREEN）
   - (A) 既存バグ回帰: `V2HttpClientBuilderUtils.setupSync` の `connection-timeout = 0s`（`socket-timeout > 0` 時）および `DynamoDBClientV2Config` の `execution-interceptor-class-names` 検証（現行 RED）
   - (B) SPI 回帰: `sync/async.http-client-builder-provider-class-name` および `client-builder-customizer-class-name`、`null` 返却拒否、`SdkPlugin` 拒否＋専用 HTTP クライアント即時 close、2 回目認証失敗時の専用 HTTP クライアント即時 close、不正クラス名拒否（現行 RED）
3. `example/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/example/untyped/eventsourced/LocalForwardHttpProxy.scala`
   - ループバック専用 HTTP/1.1 フォワードプロキシ（`CONNECT` トンネルと平文 HTTP プロキシの両対応、AWS SDK import なし）
4. `example/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/example/untyped/eventsourced/LowerDeleteReplyProxy.scala`
   - 既存シグネチャ互換の任意コールバック `onRequest` を追加（`Authorization` の accessKeyId とカスタム HTTP ヘッダ検証用）
5. `example/src/test/scala/com/github/j5ik2o/pekko/persistence/dynamodb/example/untyped/eventsourced/CounterSpec.scala`（4 経路 DynamoDB Local：`harddelete.CounterV{1,2}{Sync,Async}Spec`）
   - **(A) 対照（4 経路 GREEN）**: 標準設定 + 独自 `AWSCredentialsProviderProvider` / `AwsCredentialsProviderProvider` + 標準 HTTP 設定（ヘッダ・タイムアウト・接続数・v1 プロキシ）で、通常 `PutItem`/`Query` の 503 リトライ維持と下位 `DeleteItem` の単一試行（応答欠損時に 1 回のみ、独自認証とカスタムヘッダが両経路に乗ること）を実証。
   - **(B) 対応経路（4 経路 RED → 実装後 GREEN）**: 到達不能ホスト `http://dynamodb.proxy-test.invalid:8000/` を公式 SPI（v1: `client-builder-customizer`、v2: `http-client-builder-provider` + `client-builder-customizer`）経由の `LocalForwardHttpProxy` で解決し、customizer 内の retry 改変試み（`maxErrorRetry(5)` / `RetryMode.STANDARD`）を破って下位 `DeleteItem` が 1 試行になること、および dispose 時に専用 HTTP クライアント（v2）と専用 `ExecutorService`（v1 async）が解放されることを検証。
   - **(B) 異常系・境界（4 経路）**:
     - 2 回目認証プロバイダ失敗時の専用 HTTP クライアント即時巻き戻し（v2 2 経路 RED → 実装後 GREEN、v1 2 経路はビルド前失敗のため現行から GREEN）と通常クライアント生存確認。
     - ブラックボックス `*ClientFactory` に新 customizer キーを併用しても変更前拒否（`UnsupportedOperationException`・書込み 0・全行保持）が維持されること（4 経路 GREEN）。

### 4.2 現行 `main`（`8e53c363`）での実測結果

すべて `src/main` 無変更の状態で実行・確認済み。

| 対象・ゲート | 実行コマンド | 結果 | 内訳 |
| :--- | :--- | :--- | :--- |
| `schema-check` + モジュール境界 | `sbt -batch "schema-check/test" "checkModuleBoundaries"` | **GREEN (54/54)** | `DockerSuiteReferenceSpec` / `ApiCompatibilitySpec` / `FactoryClassReferenceSpec` / `ModuleBoundaryCheck` すべて通過（81 SDK ファイル、27 allowlist） |
| 静的検査（scalafmt / scalafix / 境界） | `sbt -batch lint` | **GREEN** | 全モジュール `scalafmtCheck` / `test:scalafmtCheck` / `scalafixAll --check` / `checkModuleBoundaries` 通過 |
| `aislop` 検査 | `npm run check:aislop` | **GREEN** | `scripts/aislop-accepted.json` と完全一致（新規警告 0） |
| クロスコンパイル（Scala 2.12 / 3.6） | `sbt -batch "++2.12.21" "base-v1/Test/compile" "base-v2/Test/compile" "example/Test/compile" "++3.6.4" "base-v1/Test/compile" "base-v2/Test/compile" "example/Test/compile"` | **GREEN** | 2.12.21 / 2.13.18 / 3.6.4 すべてコンパイル成功 |
| 既存テスト退行確認（非 Docker + DynamoDB Local） | `sbt -batch "base-v1/testOnly *HardDeleteBoundarySpec *V1OperationRendererSpec" "base-v2/testOnly *CommonConfigParserSpec *V2OperationRendererSpec" "example/testOnly *JournalClientFixtureSpec *HardDeletePublicApiSpec" 'example/testOnly *harddelete.CounterV*Spec -- -z "same configured endpoint" -z "missing HTTP response"'` | **GREEN (67/67)** | `base-v1` 26/26、`base-v2` 14/14、`example` 非 Docker 11/11、`harddelete.CounterV*Spec` 既存 16/16 |
| 新規 v1 単体回帰（`V1CustomClientBuilderSpec`） | `sbt -batch "base-v1/testOnly *V1CustomClientBuilderSpec"` | **1 GREEN / 4 RED（意図通り）** | 緑: (A) 標準 HTTP + `AWSCredentialsProviderProvider`。<br>赤: (A) `proxy-protocol` 既存バグ（`http was not equal to https`）、(B) sync/async builder customizer + retry=0 強制 2 件、(B) 不正クラス名検証 1 件 |
| 新規 v2 単体回帰（`V2CustomClientBuilderSpec`） | `sbt -batch "base-v2/testOnly *V2CustomClientBuilderSpec"` | **1 GREEN / 8 RED（意図通り）** | 緑: (A) 標準 HTTP/override + `AwsCredentialsProviderProvider`。<br>赤: (A) `connection-timeout=0s` 既存バグ、(A) `execution-interceptor-class-names` 型検証バグ、(B) sync/async HTTP provider + customizer 2 件、(B) `SdkPlugin` 拒否＋即時巻き戻し、(B) `null` 返却拒否、(B) 2 回目認証失敗時の即時巻き戻し、(B) 不正クラス名検証 |
| 新規 4 経路 DynamoDB Local 回帰（`harddelete.CounterV{1,2}{Sync,Async}Spec`） | `sbt -batch 'example/testOnly *harddelete.CounterV*Spec -- -z "standard custom credentials" -z "builder customizer SPI" -z "2nd credentials acquisition" -z "black-box custom client factory"'` | **10 GREEN / 6 RED（意図通り）** | 緑 (10): (A) 標準設定 + `SessionCredentials` (`x-amz-security-token` 実線確認) + 標準 HTTP（v1 はフォワードプロキシ経由）+ 応答欠損単一試行 4 経路、(B) ブラックボックス factory + customizer キー併用の変更前拒否維持 4 経路、v1 2 回目認証失敗 2 経路。<br>赤 (6): (B) 到達不能ホストのフォワードプロキシ + retry 改変防御 + 資源解放 4 経路（`UnknownHostException`）、v2 2 回目認証失敗時のカスタム HTTP 即時巻き戻し 2 経路（`httpBuilds == 0`） |

## 5. 本番実装担当（OpenCode）への具体手順

1. 本コミットのテストコード（`V1CustomClientBuilderSpec`, `V2CustomClientBuilderSpec`, `CounterSpec`, `LocalForwardHttpProxy`, `LowerDeleteReplyProxy`）は **変更・弱化せずそのまま固定** し、第 3.4 節の本番実装対象 **11 ファイルのみ**を実装する（`docs/src/sphinx/customize.md` と `docs/src/sphinx/release-notes.md` は対象外とし、別担当の Antigravity で更新する）。
2. `ApiCompatibilitySpec` を通すため、追加する新規設定キー定数、`ExecutionInterceptor` クラス名定数、および `sourceConfig` リーダ・ヘルパーメソッドは **すべて `private[dynamodb] val` / `private[dynamodb] def`**（またはより狭いスコープ）に限定し、public 宣言を 1 件も増やさない。
3. クラス名検証は既存の `ClassCheckUtils.requireClassByName` をそのまま使い、型違いは `IllegalArgumentException`、未存在クラスは `ClassNotFoundException` が送出される挙動を保つ。
4. 実装後に以下の全コマンドが **すべて GREEN（0 failures）** になることを確認する:
   - `sbt -batch "base-v1/testOnly *V1CustomClientBuilderSpec"`（5/5 GREEN）
   - `sbt -batch "base-v2/testOnly *V2CustomClientBuilderSpec"`（9/9 GREEN）
   - `sbt -batch 'example/testOnly *harddelete.CounterV*Spec -- -z "standard custom credentials" -z "builder customizer SPI" -z "2nd credentials acquisition" -z "black-box custom client factory"'`（16/16 GREEN）
   - `sbt -batch "schema-check/test" lint mimaReportBinaryIssues`（`ApiCompatibilitySpec` 含む全通過、MiMa 違反 0、`mimaBinaryIssueFilters` 追加 0）
   - `sbt -batch "++2.12.21 mimaReportBinaryIssues" "++3.6.4 mimaReportBinaryIssues"`
   - `npm run check:aislop`
   - `bash specs/hard-delete-highest/ownership/run.sh`（既存所有権・dispose 競合プローブの退行確認）

