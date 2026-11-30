package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Required test 1: exact per-partition NDV, and the documented merge rule. */
class StatisticsTest {

    private static final List<ColumnSpec> COLUMNS = List.of(
            new ColumnSpec("city", ColumnType.STRING),
            new ColumnSpec("distance", ColumnType.LONG),
            new ColumnSpec("price", ColumnType.DOUBLE));

    @Test
    void partitionWithKnownDuplicatesGetsTheExactCount(@TempDir Path dir) throws Exception {
        List<Object[]> rows = List.of(
                new Object[] {"Copenhagen", 12L, 23.5},
                new Object[] {"Aarhus", 12L, 23.5},
                new Object[] {"Copenhagen", 30L, 23.5},
                new Object[] {"Copenhagen", 12L, 99.0},
                new Object[] {"Odense", 40L, 23.5});

        PartitionMetadata partition = PartitionWriter.write(dir.resolve("p.bin"), COLUMNS, rows);

        // 3 cities, 3 distances, 2 prices; strings count like any other type
        assertEquals(List.of(3L, 3L, 2L), partition.ndvValues);
        assertEquals(5, partition.rowCount);
    }

    @Test
    void columnUniqueInEveryPartitionLooksLikeAKeyAndAddsUp() {
        // ndv == rowCount everywhere: the true NDV is the upper bound, the sum
        assertEquals(1000 + 1000 + 500, Statistics.tableNdv(List.of(1000L, 1000L, 500L), List.of(1000, 1000, 500)));
    }

    @Test
    void columnWithRepeatsTakesTheLargestPartitionNdv() {
        // 8 cities repeated in every partition of 1000 rows: the true NDV is the lower bound, the max
        assertEquals(8, Statistics.tableNdv(List.of(8L, 8L, 7L), List.of(1000, 1000, 1000)));
    }

    @Test
    void oneDuplicateAnywhereSwitchesToTheMax() {
        // the second partition has a duplicate, so the column is not a key: max, not 1999
        assertEquals(1000, Statistics.tableNdv(List.of(1000L, 999L), List.of(1000, 1000)));
    }

    @Test
    void onePartitionIsExactEitherWay() {
        assertEquals(3, Statistics.tableNdv(List.of(3L), List.of(4)));
        assertEquals(4, Statistics.tableNdv(List.of(4L), List.of(4)));
    }

    @Test
    void noPartitionsHaveNoValues() {
        assertEquals(0, Statistics.tableNdv(List.of(), List.of()));
    }

    @Test
    void aPartitionWrittenBeforeV011MakesTheColumnUnknown() {
        PartitionMetadata withNdv = partition(10, 10L);
        PartitionMetadata withoutNdv = partition(10);

        assertEquals(10, Statistics.columnNdv(List.of(withNdv), 0));
        assertEquals(Statistics.UNKNOWN, Statistics.columnNdv(List.of(withNdv, withoutNdv), 0));
    }

    static PartitionMetadata partition(int rows, Long... ndvs) {
        PartitionMetadata partition = new PartitionMetadata();
        partition.file = "test.bin";
        partition.rowCount = rows;
        partition.ndvValues = new ArrayList<>(List.of(ndvs));
        return partition;
    }
}
