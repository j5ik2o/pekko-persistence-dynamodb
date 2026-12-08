"""The text-edit predicate must agree across workflow and job evaluation contexts."""
TEXT_EDIT = ("github.event_name == 'pull_request' && github.event.action == 'edited' && "
             "!github.event.changes.base && (github.event.changes.title || github.event.changes.body)")


def normalized(expression):
    return " ".join(expression.split())
