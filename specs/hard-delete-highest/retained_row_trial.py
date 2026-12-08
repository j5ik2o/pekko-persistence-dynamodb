"""Exercise stage 4b-2's row conditions against a private DynamoDB Local port.

Run with boto3 installed: python retained_row_trial.py PORT
The only table created/deleted is the uniquely named table for this invocation.
"""

import argparse
import time
import uuid

import boto3
from botocore.exceptions import ClientError


class Unclassified(Exception):
    pass


def text(value):
    return {"S": value}


def event(key, seq):
    return {
        "pk": text(key),
        "pid": text("A"),
        "seq": {"N": str(seq)},
        "gone": {"BOOL": False},
        "body": {"B": b"payload"},
        "tags": {"SS": ["blue"]},
        "token": {"B": b"trial"},
        "created": {"N": "91"},
    }


def logical(row):
    return dict(row, gone={"BOOL": True})


def tomb(row):
    result = dict(logical(row), body={"B": b""})
    del result["tags"], result["token"]
    return result


def run_trial(client, table, guarded, case):
    def put(row):
        client.put_item(TableName=table, Item=row)

    def read(key):
        return client.get_item(
            TableName=table, Key={"pk": text(key)}, ConsistentRead=True
        ).get("Item")

    def remove(key):
        client.delete_item(TableName=table, Key={"pk": text(key)})

    # Each case starts with the same live candidate image. Only the base changes.
    for key in ("cur", "copy", "low"):
        remove(key)
    top, copy, low = event("cur", 2), event("copy", 2), event("low", 1)
    put(top)
    put(low)
    after_update = case in {"soft after Update", "soft after Update missing reasons"}
    lower_requests = []
    duplicates = after_update or case in {
        "soft copy",
        "soft keeper plus live copy",
        "invalidated keeper",
        "no transaction",
        "copy softens late",
    }
    if duplicates:
        put(copy)
    candidates = [key for key in ("cur", "copy", "low") if read(key)]
    soft_row = {
        "soft highest": top,
        "soft keeper plus live copy": top,
        "invalidated keeper": top,
        "no transaction": top,
        "soft copy": copy,
        "soft lower": low,
    }
    if case in soft_row:
        put(logical(soft_row[case]))
    elif case == "foreign":
        put(dict(top, pid=text("B")))
    elif case == "missing body":
        malformed = dict(top)
        del malformed["body"]
        put(malformed)

    if case in {"omitted soft", "late Put", "late Update"}:
        assert "copy" not in candidates
        if case == "omitted soft":
            put(logical(copy))
        elif case == "late Put":
            remove("cur")

    def absent(key):
        return dict(
            TableName=table,
            Key={"pk": text(key)},
            ConditionExpression="attribute_not_exists(pk)",
        )

    def command(key, seq, kind="eligible"):
        # Attribute types and sequence/owner are checked by the same request as the mutation.
        cond = "pid = :p AND seq = :s"
        values = {":p": text("A"), ":s": {"N": str(seq)}}
        if guarded:
            values.update({":empty": {"B": b""}, ":yes": {"BOOL": True}})
            if kind == "retained":
                state = "gone = :yes AND body > :empty"
            else:
                values[":no"] = {"BOOL": False}
                state = (
                    "(gone = :no AND body > :empty) OR (gone = :yes AND body = :empty)"
                )
            cond += " AND (" + state + ")"
        return dict(
            TableName=table,
            Key={"pk": text(key)},
            ConditionExpression=cond,
            ExpressionAttributeValues=values,
        )

    def mark(key, other_condition=None):
        op = command(key, 2)
        op["ExpressionAttributeValues"].update(
            {":yes": {"BOOL": True}, ":empty": {"B": b""}}
        )
        op.update(
            UpdateExpression="SET gone = :yes, body = :empty REMOVE tags, #t",
            ExpressionAttributeNames={"#t": "token"},
        )
        if other_condition:
            client.transact_write_items(
                TransactItems=[{"ConditionCheck": other_condition}, {"Update": op}]
            )
        else:
            client.update_item(**op)

    def attempt(retry=False):
        keys = (
            ["cur", "copy"]
            if guarded or case == "late Put"
            else [k for k in candidates if k != "low"]
        )
        rows = {k: read(k) for k in keys}
        retained = []
        same_number = [k for k in keys if rows[k] is not None]
        if guarded:
            if case == "read error":
                raise Unclassified()
            for k in same_number:
                row = rows[k]
                if row.get("pid") != top["pid"] or row.get("seq") != top["seq"]:
                    raise Unclassified()
                if "B" not in row.get("body", {}) or "BOOL" not in row.get("gone", {}):
                    raise Unclassified()
                if not row["gone"]["BOOL"] and not row["body"]["B"]:
                    raise Unclassified()
                if row["gone"]["BOOL"] and row["body"]["B"]:
                    retained.append(k)
        if case == "late Put" and not retry:
            assert rows == {"cur": None, "copy": None}
        if case in {"late Put", "late Update", "copy softens late"} and not retry:
            put(logical(copy))  # another writer after the last strong read
        if retained:
            actions = []
            for key in keys:
                if key in retained:
                    actions.append({"ConditionCheck": command(key, 2, "retained")})
                elif rows[key] is None:
                    actions.append({"ConditionCheck": absent(key)})
                else:
                    actions.append({"Delete": command(key, 2)})
            if case == "invalidated keeper":
                remove(retained[0])
            if case == "no transaction":
                raise Unclassified()
            client.transact_write_items(TransactItems=actions)
        elif not same_number:
            item = dict(
                TableName=table,
                Item=tomb(top),
                ConditionExpression="attribute_not_exists(pk)",
            )
            if guarded:
                client.transact_write_items(
                    TransactItems=[{"ConditionCheck": absent("copy")}, {"Put": item}]
                )
            else:
                client.put_item(**item)
        else:
            keeper = same_number[0]
            alt = "copy" if keeper == "cur" else "cur"
            other = command(alt, 2) if rows.get(alt) else absent(alt)
            mark(keeper, other if guarded else None)
            if after_update and not retry:
                assert read(keeper) == tomb(top) and read(alt) == copy
                put(logical(copy))
            if case == "invalidated keeper":
                remove("cur")
            for k in same_number:
                if k != keeper:
                    if guarded:
                        client.transact_write_items(
                            TransactItems=[
                                {
                                    "ConditionCheck": dict(
                                        TableName=table,
                                        Key={"pk": text(keeper)},
                                        ConditionExpression="pid = :p AND seq = :s AND gone = :yes AND body = :empty",
                                        ExpressionAttributeValues={
                                            ":p": text("A"),
                                            ":s": {"N": "2"},
                                            ":yes": {"BOOL": True},
                                            ":empty": {"B": b""},
                                        },
                                    )
                                },
                                {"Delete": command(k, 2)},
                            ]
                        )
                    else:
                        client.delete_item(**command(k, 2))
        if case == "partial retry" and not retry:
            raise Unclassified()
        try:
            if after_update and guarded:
                assert read("cur") is None and read("copy") == logical(copy)
            lower_requests.append("low")
            client.delete_item(**command("low", 1))
        except ClientError as err:
            if err.response["Error"]["Code"] != "ConditionalCheckFailedException":
                raise
            row = read("low")
            if not (
                row
                and row.get("pid") == low["pid"]
                and row.get("seq") == low["seq"]
                and row.get("gone") == {"BOOL": True}
                and "body" in row
                and row["body"].get("B")
            ):
                raise

    try:
        attempt()
        ok = True
    except (Unclassified, ClientError) as err:
        if isinstance(err, ClientError) and err.response["Error"]["Code"] not in {
            "ConditionalCheckFailedException",
            "TransactionCanceledException",
        }:
            raise
        ok = False
        if after_update and guarded:
            assert (
                isinstance(err, ClientError)
                and err.response["Error"]["Code"] == "TransactionCanceledException"
            )
            assert not lower_requests and (read("cur"), read("copy"), read("low")) == (
                tomb(top),
                logical(copy),
                low,
            )
            reasons = [
                r.get("Code") for r in err.response.get("CancellationReasons", [])
            ]
            assert reasons == ["None", "ConditionalCheckFailed"]
            if case == "soft after Update missing reasons":
                reasons = []  # Inject a missing reason list for this real cancellation.
            if (
                len(reasons) == 2
                and "ConditionalCheckFailed" in reasons
                and all(r in {"None", "ConditionalCheckFailed"} for r in reasons)
            ):
                attempt(retry=True)
                ok = True
    cur, old, lower = map(read, ("cur", "copy", "low"))
    if after_update:
        if not guarded:
            assert ok and cur == tomb(top) and old is None and lower is None
            return False
        if case == "soft after Update missing reasons":
            return (
                not ok
                and not lower_requests
                and (cur, old, lower) == (tomb(top), logical(copy), low)
            )
        return (
            ok
            and lower_requests == ["low"]
            and (cur, old, lower) == (None, logical(copy), None)
        )
    # (success, current image, copy image, lower image) after the first attempt.
    expected_images = {
        "soft highest": (True, logical(top), None, None),
        "soft keeper plus live copy": (True, logical(top), None, None),
        "omitted soft": (True, None, logical(copy), None),
        "soft copy": (True, None, logical(copy), None),
        "soft lower": (True, tomb(top), None, logical(low)),
        "invalidated keeper": (False, None, copy, low),
        "no transaction": (False, logical(top), copy, low),
    }
    if case in expected_images:
        return (ok, cur, old, lower) == expected_images[case]
    if case in {"late Put", "late Update"}:
        if not guarded:
            assert ok and cur == tomb(top) and old == logical(copy)
            return False
        assert (
            not ok
            and cur == (None if case == "late Put" else top)
            and old == logical(copy)
            and lower == low
        )
        attempt(retry=True)
        return (
            read("cur") is None
            and read("copy") == logical(copy)
            and read("low") is None
        )
    if case == "copy softens late":
        if ok or cur != top or old != logical(copy) or lower != low:
            return False
        attempt(retry=True)
        return (
            read("cur") is None
            and read("copy") == logical(copy)
            and read("low") is None
        )
    if case in {"foreign", "missing body", "read error"}:
        expected = dict(top)
        if case == "foreign":
            expected["pid"] = text("B")
        elif case == "missing body":
            del expected["body"]
        return not ok and cur == expected and old is None and lower == low
    if case == "partial retry":
        if ok or cur != tomb(top) or old is not None or lower != low:
            return False
        attempt(retry=True)
        return read("cur") == tomb(top) and read("copy") is None and read("low") is None
    raise ValueError(case)


def lower_retry_trial(db, table, guarded):
    """One request from a fresh index page, with a lower row changing just before delete."""
    pid = text("guarded" if guarded else "old")

    def key(n):
        return {"pk": text(pid["S"] + str(n))}

    def get(k):
        return db.get_item(TableName=table, Key=k, ConsistentRead=True).get("Item")

    def put(row):
        db.put_item(TableName=table, Item=row)

    def page():
        rows = db.query(
            TableName=table,
            IndexName="by-event",
            KeyConditionExpression="pid = :p",
            ExpressionAttributeValues={":p": pid},
        )["Items"]
        return [({"pk": row["pk"]}, row["seq"]) for row in rows]

    for n in range(1, 5):
        put(dict(event(key(n)["pk"]["S"], n), pid=pid))
    original = get(key(2))
    attempts = []

    def request(inject):
        candidates = page()
        high, seq = candidates[-1]
        condition = "pid = :p AND seq = :s"
        values = {":p": pid, ":s": seq, ":yes": {"BOOL": True}, ":empty": {"B": b""}}
        if guarded:
            condition += " AND ((gone = :no AND body > :empty) OR (gone = :yes AND body = :empty))"
            values[":no"] = {"BOOL": False}
        db.update_item(
            TableName=table,
            Key=high,
            UpdateExpression="SET gone = :yes, body = :empty REMOVE tags, #t",
            ExpressionAttributeNames={"#t": "token"},
            ConditionExpression=condition,
            ExpressionAttributeValues=values,
        )
        for k, seq in candidates[:-1]:
            attempts.append(k)
            if inject and k == key(2):
                assert get(key(1)) is None and get(high)["body"] == {"B": b""}
                malformed = dict(original)
                del malformed["body"]
                put(malformed)
            condition = "pid = :p AND seq = :s"
            values = {":p": pid, ":s": seq}
            if guarded:
                condition += " AND ((gone = :no AND body > :empty) OR (gone = :yes AND body = :empty))"
                values.update(
                    {
                        ":yes": {"BOOL": True},
                        ":no": {"BOOL": False},
                        ":empty": {"B": b""},
                    }
                )
            try:
                db.delete_item(
                    TableName=table,
                    Key=k,
                    ConditionExpression=condition,
                    ExpressionAttributeValues=values,
                )
            except ClientError as err:
                if err.response["Error"]["Code"] != "ConditionalCheckFailedException":
                    raise
                assert "body" not in get(k)
                return False
        return True

    if not guarded:
        assert request(True) and attempts == [key(1), key(2), key(3)]
        return
    assert not request(True) and attempts == [key(1), key(2)] and get(key(3))
    put(original)
    moved = key("-moved")
    put(dict(get(key(3)), **moved))
    db.delete_item(TableName=table, Key=key(3))
    expected = [(key(2), {"N": "2"}), (moved, {"N": "3"}), (key(4), {"N": "4"})]
    deadline = time.monotonic() + 10
    while page() != expected:
        if time.monotonic() >= deadline:
            raise TimeoutError("the moved lower key did not appear in the index")
        time.sleep(0.05)
    attempts.clear()
    assert request(False) and attempts == [key(2), moved]
    assert get(key(2)) is None and get(key(3)) is None and get(moved) is None
    assert get(key(4))["body"] == {"B": b""}


def main(port):
    if not __debug__:
        raise RuntimeError("the trial requires Python assertions")
    credential = "".join(("lo", "cal"))
    db = boto3.client(
        "dynamodb",
        endpoint_url=f"http://127.0.0.1:{port}",
        region_name="us-east-1",
        aws_access_key_id=credential,
        aws_secret_access_key=credential,
    )
    table = "stage4b2-" + uuid.uuid4().hex
    db.create_table(
        TableName=table,
        KeySchema=[{"AttributeName": "pk", "KeyType": "HASH"}],
        AttributeDefinitions=[
            {"AttributeName": k, "AttributeType": t}
            for k, t in (("pk", "S"), ("pid", "S"), ("seq", "N"))
        ],
        GlobalSecondaryIndexes=[
            {
                "IndexName": "by-event",
                "KeySchema": [
                    {"AttributeName": "pid", "KeyType": "HASH"},
                    {"AttributeName": "seq", "KeyType": "RANGE"},
                ],
                "Projection": {"ProjectionType": "ALL"},
            }
        ],
        BillingMode="PAY_PER_REQUEST",
    )
    try:
        for case in (
            "soft highest",
            "soft copy",
            "soft lower",
            "soft keeper plus live copy",
            "invalidated keeper",
            "soft after Update",
            "soft after Update missing reasons",
            "no transaction",
            "copy softens late",
            "read error",
            "foreign",
            "missing body",
            "partial retry",
            "late Put",
            "late Update",
            "omitted soft",
        ):
            old = run_trial(db, table, False, case)
            new = run_trial(db, table, True, case)
            print(f"{case}: old={old} revised={new}", flush=True)
            assert new and old == (case in {"foreign", "partial retry"}), case
        for guarded in (False, True):
            lower_retry_trial(db, table, guarded)
        print(
            "lower retry: old deleted through row 3; revised stopped at 2 and retried using the moved key"
        )
    finally:
        db.delete_table(TableName=table)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("port", type=int)
    main(parser.parse_args().port)
