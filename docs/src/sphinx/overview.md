# Overview

## Features

|      Product       | **[j5ik2o/pekko-persistence-dynamodb](https://github.com/j5ik2o/pekko-persistence-dynamodb)** | **[akka/akka-persistence-dynamodb](https://github.com/akka/akka-persistence-dynamodb)** |
|:------------------:|:---------------------------------------------------------------------------------------------:|:---------------------------------------------------------------------------------------:|
|  DynamoDB support  |                                               ✓                                               |                                            ✓                                            |
|   Write Sharding   |                                               ✓                                               |                                            ✓                                            |
|  Non-blocking I/O  |                                               ✓                                               |                                            -                                            |
|   back pressure    |                                               ✓                                               |                                            -                                            |
| AWS Client Version |                                      v1,v1-dax,v2,v2-dax                                      |                                           v1                                            |
|   Journal Plugin   |                                               ✓                                               |                                            ✓                                            |
|  Snapshot Plugin   |                                               ✓                                               |                                            ✓                                            |
|    State Plugin    |                                               ✓                                               |                                            -                                            |
|    Query Plugin    |                                               -                                               |                                            -                                            |

```{note}
Since version 1.7.x, the query plugin was discontinued. You can't get throughput by simply doing a Scan like the query plugin. A better way is to use [DynamoDB Streams](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Streams.html) or [KDS for DynamoDB](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/kds.html).
```

### Programming Language Support

Java 17, 21, or 25. Scala 2.13.x or 3.x.x.

### Pekko Support

[Apache Pekko](https://pekko.apache.org/) 2.0.x

The following modules are required to use the plugins.

- pekko typed
  - [pekko-actor-typed](https://pekko.apache.org/docs/pekko/current/typed/index.html)
  - [pekko-persistence-typed](https://pekko.apache.org/docs/pekko/current/typed/index-persistence.html)
- pekko classic
  - [pekko-actor](https://pekko.apache.org/docs/pekko/current/actors.html)
  - [pekko-persistence](https://pekko.apache.org/docs/pekko/current/persistence.html)

### AWS DynamoDB Client Support

The plugins use the AWS SDK for communication with `AWS DynamoDB`.

- [aws-sdk-java-v1](https://github.com/aws/aws-sdk-java)
- [aws-sdk-java-v2](https://github.com/aws/aws-sdk-java-v2)
- [Amazon DynamoDB Accelerator(DAX) Client](https://aws.amazon.com/jp/dynamodb/dax/)


### Internal Packages

The package `com.github.j5ik2o.pekko.persistence.dynamodb.ddb.internal` is for internal use. Its types, such as `RenderedExpression`, `RenderedOperation`, and `RenderedTransactItem`, are public in the bytecode, and the v1 and v2 client modules use them, but they are not part of the supported API and have no compatibility guarantee. They can change or disappear in any release, including a patch release. Do not use them in application code.
