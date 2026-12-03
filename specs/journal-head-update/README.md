# In-place journal event updates

The model follows one event at sequence number 2. A journal row and its head event change together on commit. A competing writer can replace the head revision before the first transaction checks its condition. The store must reread the head and use its current revision for the next condition.

The fixtures use -1 for a missing revision and -2 for the stored decimal 1.5. The other numbers are exact DynamoDB integers. The traces include a newer head with a reset revision, a head that moved backwards, an invalid reread, and an absent target event at the maximum revision. Separate store tests cover malformed event lists and the 400 KiB size limit.

To regenerate the eleven ITF traces replayed by `JournalRowStoreSpec`, run this from the repository root with the Quint version in `package-lock.json`.

```sh
for scenario in missing zero lastAllowed atLimit malformed retried backwards outside headMovesBack newHead badReread; do
  quint run specs/journal-head-update/headUpdate.qnt --backend typescript \
    --init "$scenario" --invariant safe --max-steps 5 --seed 0x1090 \
    --out-itf "journal/journal-base/src/test/resources/head-update/$scenario.itf.json"
done
```

The replay reads the initial observation, the external write, the expected conditions of every transaction attempt, the terminal outcome and the final journal and head images from each trace. The three negative controls in `ci-runs.txt` allow a malformed revision, increment the maximum revision, or condition a retry on the previous observation.

The overflow mutant uses the TypeScript evaluator so that it can represent the deliberately invalid result `Long.MaxValue + 1`. The Rust evaluator stops on that arithmetic overflow before it can test the invariant.
