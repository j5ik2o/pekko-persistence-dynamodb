package compatibility;

import com.github.j5ik2o.pekko.persistence.dynamodb.journal.JournalRow;
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.config.JournalColumnsDefConfig;
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DynamoDBItemSizeCalculator;
import com.github.j5ik2o.pekko.persistence.dynamodb.journal.head.DynamoDBItemSizeCalculator$;
import java.util.function.IntSupplier;

public final class JournalSizeJavaCalls {
    private JournalSizeJavaCalls() {}

    public static IntSupplier[] nullKeyCalls(JournalRow row, JournalColumnsDefConfig columns) {
        return new IntSupplier[] {
            () -> DynamoDBItemSizeCalculator.journalItemSize(row, columns, null, null),
            () -> DynamoDBItemSizeCalculator.journalItemSizeWithoutWriteToken(row, columns, null, null),
            () -> DynamoDBItemSizeCalculator$.MODULE$.journalItemSize(row, columns, null, null),
            () -> DynamoDBItemSizeCalculator$.MODULE$.journalItemSizeWithoutWriteToken(row, columns, null, null)
        };
    }
}
