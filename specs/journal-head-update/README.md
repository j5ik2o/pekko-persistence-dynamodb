# In-place journal event updates

The model follows one event at sequence number 2. A journal row and its head event change together on commit. A competing writer can replace the head revision before the first transaction checks its condition. The store must reread the head and use its current revision for the next condition.

The fixtures use -1 for a missing revision and -2 for the stored decimal 1.5. The other numbers are exact DynamoDB integers. Sequence-number regressions, malformed event lists and the 400 KiB size limit have separate store tests.

To regenerate the seven ITF traces replayed by `JournalRowStoreSpec`, run this from the repository root with the Quint version in `package-lock.json`.

```sh
for scenario in missing zero lastAllowed atLimit malformed retried backwards; do
  quint run specs/journal-head-update/headUpdate.qnt --backend typescript \
    --init "$scenario" --invariant safe --max-steps 5 --seed 0x1090 \
    --out-itf "journal/journal-base/src/test/resources/head-update/$scenario.itf.json"
done
```

The replay reads the initial observation, the external write, the expected conditions of every transaction attempt, the terminal outcome and the final journal and head images from each trace. The three negative controls in `ci-runs.txt` allow a malformed revision, increment the maximum revision, or condition a retry on the previous observation.
