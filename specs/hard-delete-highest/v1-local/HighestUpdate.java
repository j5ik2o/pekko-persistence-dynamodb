// Run against a dedicated, empty DynamoDB Local database. Only this experiment uses the raw SDK.
import com.amazonaws.ClientConfiguration;
import com.amazonaws.auth.*;
import com.amazonaws.client.builder.AwsClientBuilder.EndpointConfiguration;
import com.amazonaws.services.dynamodbv2.*;
import com.amazonaws.services.dynamodbv2.model.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ExecutionException;

class HighestUpdate {
    static final String table = "highest-update";
    static AttributeValue s(String x) { return new AttributeValue().withS(x); }
    static AttributeValue b(int... bytes) {
        ByteBuffer buf = ByteBuffer.allocate(bytes.length);
        for (int v : bytes) buf.put((byte)v);
        return new AttributeValue().withB(buf.flip());
    }
    static Map<String,AttributeValue> key(String k) { return Map.of("pk", s(k)); }
    static Map<String,AttributeValue> live(String k) {
        return new HashMap<>(Map.of("pk", s(k), "pid", s("event"), "nr", new AttributeValue().withN("2"),
            "deleted", new AttributeValue().withBOOL(false), "body", b(0,255,42), "tags", s("blue"),
            "write-token", s("marker"), "created", s("retained")));
    }
    static TransactWriteItem absent(String k) {
        return new TransactWriteItem().withConditionCheck(new ConditionCheck().withTableName(table)
            .withKey(key(k)).withConditionExpression("attribute_not_exists(pk)"));
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static Map<String,AttributeValue> read(AmazonDynamoDB db, String k) {
        return db.getItem(new GetItemRequest(table,key(k)).withConsistentRead(true)).getItem();
    }
    static void send(AmazonDynamoDB db, List<TransactWriteItem> ops) throws InterruptedException, ExecutionException {
        TransactWriteItemsRequest req = new TransactWriteItemsRequest().withTransactItems(ops);
        if (db instanceof AmazonDynamoDBAsync) {
            try { ((AmazonDynamoDBAsync)db).transactWriteItemsAsync(req).get(); }
            catch (ExecutionException e) {
                // Match the sync path for SDK cancellations and response-handler failures.
                if (e.getCause() instanceof RuntimeException) throw (RuntimeException)e.getCause();
                throw e;
            }
        } else db.transactWriteItems(req);
    }
    static void run(AmazonDynamoDB db, String mode) throws InterruptedException, ExecutionException {
        String current = mode+"-new", old = mode+"-old", third = mode+"-third";
        Map<String,AttributeValue> row = live(current);
        Map<String,AttributeValue> values = Map.of(":pid",s("event"),":nr",row.get("nr"),":live",row.get("deleted"),
            ":soft",new AttributeValue().withBOOL(true),":empty",b());
        String same = "pid = :pid AND nr = :nr";
        TransactWriteItem update = new TransactWriteItem().withUpdate(new Update().withTableName(table)
            .withKey(key(current)).withConditionExpression(same+" AND deleted = :live AND body > :empty")
            .withUpdateExpression("SET deleted = :soft, body = :empty REMOVE tags, #token")
            .withExpressionAttributeNames(Map.of("#token","write-token")).withExpressionAttributeValues(values));
        db.putItem(table,row);
        Map<String,AttributeValue> soft = live(old);
        soft.put("deleted",values.get(":soft"));
        db.putItem(table,soft);
        try { send(db,List.of(absent(old),update)); throw new AssertionError(); }
        catch (TransactionCanceledException e) {
            check(e.getCancellationReasons().size()==2);
            check(e.getCancellationReasons().get(0).getCode().equals("ConditionalCheckFailed"));
            check(e.getCancellationReasons().get(1).getCode().equals("None"));
        }
        check(read(db,old).equals(soft) && read(db,current).equals(row));
        db.deleteItem(table,key(old));
        send(db,List.of(absent(old),update));
        Map<String,AttributeValue> tomb = new HashMap<>(row);
        tomb.put("deleted",values.get(":soft")); tomb.put("body",b());
        tomb.remove("tags"); tomb.remove("write-token");
        check(read(db,current).equals(tomb) && read(db,old)==null);
        Map<String,AttributeValue> copy = live(old);
        db.putItem(table,copy);
        Map<String,AttributeValue> cv = new HashMap<>(values);
        cv.remove(":live");
        TransactWriteItem keep = new TransactWriteItem().withConditionCheck(new ConditionCheck().withTableName(table)
            .withKey(key(current)).withConditionExpression(same+" AND deleted = :soft AND body = :empty")
            .withExpressionAttributeValues(cv));
        cv = new HashMap<>(values); cv.remove(":soft");
        TransactWriteItem delete = new TransactWriteItem().withDelete(new Delete().withTableName(table)
            .withKey(key(old)).withConditionExpression(same+" AND deleted = :live AND body > :empty")
            .withExpressionAttributeValues(cv));
        send(db,List.of(keep,delete));
        check(read(db,current).equals(tomb) && read(db,old)==null);
        db.putItem(table,copy);
        db.putItem(table,live(third));
        try { send(db,List.of(keep,delete,absent(third))); throw new AssertionError(); }
        catch (TransactionCanceledException e) { check(e.getCancellationReasons().get(2).getCode().equals("ConditionalCheckFailed")); }
        check(read(db,current).equals(tomb) && read(db,old).equals(copy) && read(db,third).equals(live(third)));
        db.deleteItem(table,key(third));
        send(db,List.of(keep,delete,absent(third)));
        check(read(db,current).equals(tomb) && read(db,old)==null);
        System.out.println(mode+" PASS: two-key Update rollback/commit, tombstone Check + Delete, three-key rollback/commit");
    }
    // Observe Local's service boundaries independently of the product's two-key preflight.
    // Include a Put in each request so a rejection has a directly observable atomicity oracle.
    static void boundary(AmazonDynamoDB db, String mode, int actions, int payload) throws InterruptedException, ExecutionException {
        List<TransactWriteItem> ops = new ArrayList<>();
        List<Map<String,AttributeValue>> images = new ArrayList<>();
        String prefix = mode + "-" + actions + "-" + payload + "-";
        for (int i=0; i<actions; i++) {
            if (i==0 || payload>0) {
                Map<String,AttributeValue> image = live(prefix+i);
                image.put("body", new AttributeValue().withB(ByteBuffer.allocate(payload)));
                images.add(image);
                ops.add(new TransactWriteItem().withPut(new Put().withTableName(table).withItem(image)
                    .withConditionExpression("attribute_not_exists(pk)")));
            } else ops.add(absent(prefix+i));
        }
        String outcome = "committed";
        try { send(db,ops); }
        catch (com.amazonaws.AmazonServiceException e) {
            check(e.getStatusCode()==400);
            outcome = e.getErrorCode();
        }
        check(outcome.equals(actions==101 || actions==11 ? "ValidationException" : "committed"));
        for (int i=0; i<images.size(); i++) {
            Map<String,AttributeValue> stored = read(db,prefix+i);
            check(outcome.equals("committed") ? images.get(i).equals(stored) : stored==null);
        }
        System.out.println(mode+" Local service: "+actions+" slots, "+payload+" bytes per Put: "+outcome);
    }
    static class DropReply extends com.amazonaws.handlers.RequestHandler2 {
        volatile boolean armed;
        int dropped;
        public void afterResponse(com.amazonaws.Request<?> req, com.amazonaws.Response<?> response) {
            if (armed && req.getOriginalRequest() instanceof TransactWriteItemsRequest) {
                armed = false;
                dropped++;
                throw new IllegalStateException("dropped successful reply");
            }
        }
    }
    static void lostReply(AmazonDynamoDB db, String mode, DropReply fault) throws InterruptedException, ExecutionException {
        String target = mode+"-lost";
        var action = new TransactWriteItem().withPut(new Put().withTableName(table).withItem(live(target))
            .withConditionExpression("attribute_not_exists(pk)"));
        int previous = fault.dropped;
        fault.armed = true;
        try { send(db,List.of(absent(mode+"-alternate"),action)); throw new AssertionError(); }
        catch (RuntimeException e) {
            Throwable cause = e;
            while (cause.getCause()!=null) cause = cause.getCause();
            check("dropped successful reply".equals(cause.getMessage()));
        }
        check(fault.dropped==previous+1 && live(target).equals(read(db,target)));
        System.out.println(mode+" PASS: client failure after committed pair, strong read retained whole image");
    }
    public static void main(String[] args) throws InterruptedException, ExecutionException {
        var endpoint = new EndpointConfiguration("http://127.0.0.1:"+Integer.parseInt(args[0]),"us-east-1");
        var creds = new AWSStaticCredentialsProvider(new BasicAWSCredentials(String.join("","dev","1"),String.join("","local","only")));
        var fault = new DropReply();
        var sync = AmazonDynamoDBClientBuilder.standard().withEndpointConfiguration(endpoint).withCredentials(creds).withRequestHandlers(fault)
            .withClientConfiguration(new ClientConfiguration().withMaxErrorRetry(0)).build();
        var async = AmazonDynamoDBAsyncClientBuilder.standard().withEndpointConfiguration(endpoint).withCredentials(creds).withRequestHandlers(fault)
            .withClientConfiguration(new ClientConfiguration().withMaxErrorRetry(0)).build();
        try {
            sync.createTable(new CreateTableRequest().withTableName(table).withAttributeDefinitions(new AttributeDefinition("pk","S"))
                .withKeySchema(new KeySchemaElement("pk","HASH")).withBillingMode("PAY_PER_REQUEST"));
            for (AmazonDynamoDB db : List.of(sync,async)) {
                String mode = db==sync ? "sync" : "async";
                run(db,mode);
                lostReply(db,mode,fault);
                boundary(db,mode,100,0); boundary(db,mode,101,0);
                boundary(db,mode,10,390*1024); boundary(db,mode,11,390*1024);
            }
        } finally { sync.shutdown(); async.shutdown(); }
    }
}
