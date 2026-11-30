# Indexed soft copies of the chosen highest number

On the ordinary hard-delete path, use one paginated index traversal. A live row or an empty tombstone makes a number eligible. A range containing only payload-bearing soft rows returns zero without mutations. Once the highest eligible number is known, collect **all** physical keys the index returned for that number, including payload-bearing soft rows, and union them with current and derivable legacy keys by structural identity. Each attempt strongly reads that frozen set and uses the existing classified plan. The soft keeper and the deletion of a live copy are checked together. Preserve every attribute of the keeper. Complete the highest transaction before sending lower deletes in ascending sequence order.

The v1 Local DAO cases use upper bound 10. With legacy derivation off, the index returns live current C and non-derivable soft S for 10, plus live rows 5 and 6. One two-slot transaction checks S and deletes C. The DAO then deletes 5 and 6 and returns 2. Recovery retains sequence 10. A derivable soft S is the positive control. An all-soft range performs no write. With legacy derivation on, distinct current C, absent legacy L and indexed soft S exceed ordinary v1's two-key qualification. Refuse before any mutation and retain every image, including 5 and 6. Keep existing DAX and plan limits. These cases use the plugin's DAO and SDK request observer with independently read base images.

## Traversal, key normalization and cleanup

Classify each returned index item as it is consumed. Retain the physical key, number and eligibility across pages. Preserve failure on malformed required attributes. Release payload arrays and binary values of earlier pages. Strong base-table observations supply the complete images used by the confirmation plan. The Local test writes 32 soft copies of 248 KiB each; it samples first-page payloads by weak reference while the DAO is still traversing the index, with an independent collection control. It also checks zero mutations. This measures object reachability on that workload. The 5.72 GiB figure in the review is the sum of 20,000 example payloads of 300 KiB; no heap exhaustion was measured.

For lower keys, carry the canonical identity with its original key through deduplication, order and observed membership. Count normalization of the actual marked attribute maps during both assembly and transmission, with one explicit normalization per input as the observation control. Keep the existing comparison, hash-collision and reversed-order tests.

When closing owned resources, attempt every remaining close after a non-fatal failure. Return the original first throwable and append distinct later failures as suppressed. A repeat of the first throwable must leave that throwable intact and allow cleanup to continue.

The fixed v2 Local run visited seven index pages. At the sixth request, five first-page neutral binary vectors and the five decoded message arrays for those same physical rows were still reachable. Check both representations: merely dropping the decoded array from an accumulator would leave the page vectors unchecked. Preserve pagination, full-base-image confirmation and ordinary journal replay while changing the internal deletion traversal. These observations measure retained objects, not billed capacity or total process heap.

## Cancellation of a paginated journal read

The page query and its read-backoff retries belong to the materialized journal stream that requested the page. Normal completion releases the completed query before requesting the next page. A temporary failure may retry the current query within the configured limit while the stream is active. Exhausting that limit fails the read with the query error and terminates its attempts. Cancelling the downstream read must also cancel the in-flight query and its retry source. A late failure after that cancellation must not start another adapter call. Each materialization owns its own pending query.

`JournalQueryPagesSpec` exercises the public store read using the neutral adapter. Its cancellation case waits for the first query to materialize, shuts down the downstream stream, and checks that the query source received cancellation. It then tries to deliver a late failure and counts physical adapter calls. The successful and exhausted retry controls observe the termination of both attempt sources. The pagination control puts an empty page before the first matching result and checks the exact continuation key, unchanged range, returned sequence and request limit.

Keep the page lifetime control in `LowerOwnershipSpec` alongside these checks. Its seven-page Local traversal must leave zero live first-page raw binary vectors and zero decoded message arrays by the sixth request, with no writes. These controls measure adapter calls and object reachability. They do not measure cancellation of an already-issued AWS HTTP request, billing, or total heap.

| Product revision | Cancel reached the pending query | Late failure accepted | Adapter Query calls after cancellation / total | Live raw vectors / decoded arrays from page one at page six |
|:--|:--|:--|:--|:--|
| `8258c285` | yes | no | 0 / 1 | 5 / 5 |
| `e4ec66e5` | no | yes | 1 / 2 | 0 / 0 |
| Required behavior | yes | no | 0 / 1 | 0 / 0 |

Run `sbt -batch 'journal-base/testOnly *JournalQueryPagesSpec'` for the replay controls, and `bash specs/hard-delete-highest/ownership/run.sh` for the Local page-lifetime control.
