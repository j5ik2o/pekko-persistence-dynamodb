module headUpdate_test {
  import headUpdate.* from "./headUpdate"

  run maximumRevisionTest = atLimit.then(step)
    .expect(assert(safe and refused and state.sent == []))

  run missingRevisionTest = missing.then(step).then(step)
    .expect(assert(safe and success and state.sent == [-1] and state.stored == 1))

  run concurrentUpdateTest = retried.then(step).then(step).then(step).then(step).then(step)
    .expect(assert(safe and success and state.sent == [1, 3]))
}
