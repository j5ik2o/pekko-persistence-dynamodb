# Where the journal checks its write-token column name (#1026)

This document covers the check that the write-token column of the journal has a name of its own. It came in with [#1055](https://github.com/j5ik2o/pekko-persistence-dynamodb/pull/1055) for [#1026](https://github.com/j5ik2o/pekko-persistence-dynamodb/issues/1026). It describes the code as built: `JournalSchema` and `JournalColumnsDefConfig` in `journal/journal-base`. In the review of the design this shape was called C′.

## Decisions

| Item | Decision |
| :-- | :-- |
| Goal | No way of building a `JournalSchema` gives a schema whose write-token column shares its name with another column, or has no name |
| The rule | The write-token column name is not empty and differs from each of the eight other column names. The case is distinguished, as DynamoDB distinguishes it. One function holds the rule: `JournalColumnsDefConfig.requireWriteTokenColumnOfItsOwn` |
| Where the rule runs | In two class bodies. `JournalColumnsDefConfig` runs it after `val writeTokenColumnName`. `JournalSchema` runs it after its first statement |
| How the schema body learns the name | The factory and `copy` hand the name to the constructor through a private `ThreadLocal` of the companion. The first statement of the body takes the name into a `private val` |
| The hand-off | `JournalSchema.build`: a private function that takes the name and the ten column values, not a by-name block |
| Public signatures | Unchanged. The constructor keeps ten parameters, and the pattern keeps ten fields. The hand-off is private, and `schema-check/public-api-baseline.txt` has no entry for it |

## Ways of building a schema

Every way runs the body of the class, so every way runs the check.

| Way | The write-token name the body sees |
| :-- | :-- |
| `new JournalSchema(...)` with ten names, and the synthesized `apply` | The default, `write-token` |
| `JournalSchema(tableName, journalRowsIndexName, columns)` and `fromPluginConfig` | `columns.writeTokenColumnName`, handed through `build` |
| `schema.copy(...)` | The name of `schema`, handed through `build` |
| `Mirror.ProductOf[JournalSchema].fromProduct` (Scala 3) | The default |

Only Java deserialization skips the body. It is out of scope.

A config whose columns overlap now fails when the config is read (`JournalColumnsDefConfig.fromConfig`, and so `JournalPluginConfig.fromConfig`), before any schema is built. The journal, the migration tools, and the preflight stop there.

## Why a hand-off

The check in the body needs the write-token name, and the name is not one of the ten fields. Without a change to the public signature, the name has to reach the body from outside the fields, before the body runs.

The former shape kept the name in a `private var`, which the factory and `copy` set after the constructor returned. A check in the body would then see the default name. It would wrongly refuse a valid config (message column `write-token`, write-token column `mark`). It would also pass an overlapping one (a column named `mark` and the write-token column `mark`). A check placed before the `var` read `null`.

## Shapes we rejected

- **A′: check in the config body and in the constructor of `JournalRowCodec`.** It is smaller and has no hidden channel. But the ten-name constructor, the synthesized `apply`, and `fromProduct` can still build an overlapping schema. The schema is refused only later, when a codec or a row store is built from it. That fails the goal.
- **B: an auxiliary constructor that takes the name.** An auxiliary constructor calls the primary one first, so the body of the primary one runs before the name arrives. A second parameter list with a ten-name auxiliary constructor is an "ambiguous reference to overloaded definition" on Scala 2.12 and 2.13. An eleventh case field changes the pattern arity, and on Scala 3 it clashes with the hand-written `copy`. B cannot be built without a change to the public signature.
- **A by-name hand-off, `handing(name)(new JournalSchema(...))`.** The block evaluates its arguments after the name is set. If an argument builds another schema through the factory, the inner schema takes the name, and the outer one silently gets the default. `build` takes values instead. The caller evaluates every argument before `build` sets the name.

## Rules of the hand-off

The name is removed in two places. `takeHandedWriteTokenName` removes it as it reads it, and `build` removes it again in `finally`. Either one alone leaves nothing behind for a later schema.

Two rules about placement remain. Comments in `JournalSchema.scala` state both.

1. `private val writeTokenName` is the first statement of the body, and the check comes after it. A statement before it that builds a schema would take the name handed to this one, and a check before it would read `null`.
2. The companion declares no `val` that builds a `JournalSchema` before the declaration of the `ThreadLocal`. Such a `val` would run the body while the field of the `ThreadLocal` is still `null`, which throws a `NullPointerException`. This rule rests on reasoning. No test builds the wrong order. `JournalSchemaFirstTouchSpec` checks that the current order works when the constructor is the first code to touch the companion.

## Why the name cannot reach the wrong schema

- **Nesting.** Between the set in `build` and the read in the body, only the fixed work of `new` runs: the assignment of the fields and the initialization of `Product` and `Serializable`. No user code runs there. The arguments of `copy` and of the factory are evaluated before `build` is entered, so a schema built inside them closes its own hand-off before the outer one opens. `JournalSchemaNestingSpec` covers this.
- **Exceptions.** A refused schema throws from the body after the name has been read and removed. `finally` removes the name again in any case, an `Error` included. The next schema on the same thread sees the default. `JournalSchemaConcurrencySpec` checks this after a refused `copy`.
- **Concurrency.** A `ThreadLocal` is one field per thread, and nothing between the set and the read blocks, parks, or joins. So no other task runs on the thread in between, not even a ForkJoin join that helps other tasks. On virtual threads the value belongs to the virtual thread, not to its carrier. It is not an `InheritableThreadLocal`, so a child thread does not inherit it. The value is always removed, so a pooled thread keeps nothing. `JournalSchemaConcurrencySpec` runs platform threads, Futures, ForkJoin tasks, virtual threads that park inside the arguments of a `copy`, and Pekko actors (P1 to P5).
