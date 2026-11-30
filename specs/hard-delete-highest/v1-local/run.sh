set -eu
python3 -c 'import os; assert os.getloadavg()[0]<=50'
cid=$(docker run --rm -d -p 127.0.0.1::8000 amazon/dynamodb-local@sha256:6ada631ec7aa5fc83446855eb17233e3dad184fec47477e8140c6c569cfe0c86 -jar DynamoDBLocal.jar -inMemory -sharedDb)
trap 'docker rm -f "$cid" >/dev/null' EXIT
port=$(docker port "$cid" 8000/tcp | cut -d: -f2)
echo "$cid $port"
ready=false
for i in {1..60}; do
  if curl --max-time 1 -s -o /dev/null "http://127.0.0.1:$port"; then
    ready=true
    break
  fi
  sleep 1
done
if [ "$ready" != true ]; then
  echo "DynamoDB Local did not respond on port $port" >&2
  exit 1
fi
java -cp "$(cat journal/journal-v1/target/streams/test/fullClasspath/_global/streams/export)" specs/hard-delete-highest/v1-local/HighestUpdate.java "$port"
