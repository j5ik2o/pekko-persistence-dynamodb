set -eu
python3 -c 'import os; assert os.getloadavg()[0]<=50'
cid=$(docker run --rm -d -p 127.0.0.1::8000 amazon/dynamodb-local@sha256:6ada631ec7aa5fc83446855eb17233e3dad184fec47477e8140c6c569cfe0c86 -jar DynamoDBLocal.jar -inMemory -sharedDb)
trap 'docker rm -f "$cid" >/dev/null' EXIT
port=$(docker port "$cid" 8000/tcp | cut -d: -f2)
echo "$cid $port"
for i in {1..60}; do curl -s -o /dev/null "http://127.0.0.1:$port" && break; sleep 1; done
java -cp "$(cat journal/journal-v1/target/streams/test/fullClasspath/_global/streams/export)" specs/hard-delete-highest/v1-local/HighestUpdate.java "$port"
