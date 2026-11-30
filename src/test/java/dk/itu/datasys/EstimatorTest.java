package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Required test 2: hand-made statistics, no data files. */
class EstimatorTest {

    private static final double EPSILON = 1e-9;

    // orders: 2 partitions of 500 rows; o_custname has 100 distinct values in each,
    // o_quantity ranges over [0, 100] in both
    private static final TableMetadata ORDERS = new TableMetadata(
            List.of(new ColumnSpec("o_custname", ColumnType.STRING), new ColumnSpec("o_quantity", ColumnType.LONG)),
            1, 2,
            List.of(partition(500, "A", "Z", 0L, 100L, 100L, 50L), partition(500, "A", "Z", 0L, 100L, 100L, 60L)));

    @Test
    void baseTableIsTheRowsOfTheSurvivingPartitions() {
        assertEquals(1000, Estimator.baseRows(ORDERS.partitions()), EPSILON);
        assertEquals(500, Estimator.baseRows(ORDERS.partitions().subList(0, 1)), EPSILON);
        assertEquals(0, Estimator.baseRows(List.of()), EPSILON);
    }

    @Test
    void equalityFilterKeepsOneValueOutOfNdv() {
        // o_custname repeats across partitions: table NDV is the max, 100
        assertEquals(1000.0 / 100, Estimator.filteredRows(ORDERS, ORDERS.partitions(),
                List.of(new Predicate("o_custname", Comparison.EQUALS, "Anna"))), EPSILON);
        assertEquals(1.0 / 100, Estimator.equalitySelectivity(100), EPSILON);
    }

    @Test
    void equalityWithoutNdvFallsBackToSystemRsTenth() {
        assertEquals(0.1, Estimator.equalitySelectivity(Statistics.UNKNOWN), EPSILON);
    }

    @Test
    void numericRangeInterpolatesBetweenMinAndMax() {
        assertEquals(0.25, Estimator.rangeSelectivity(ColumnType.LONG, Comparison.LESS_THAN, 0L, 100L, 25L), EPSILON);
        assertEquals(0.75, Estimator.rangeSelectivity(ColumnType.LONG, Comparison.GREATER_THAN, 0L, 100L, 25L), EPSILON);
        assertEquals(0.5, Estimator.rangeSelectivity(ColumnType.DOUBLE, Comparison.LESS_THAN, 10.0, 20.0, 15.0), EPSILON);
        // outside [min, max]: everything or nothing
        assertEquals(1, Estimator.rangeSelectivity(ColumnType.LONG, Comparison.LESS_THAN, 0L, 100L, 500L), EPSILON);
        assertEquals(0, Estimator.rangeSelectivity(ColumnType.LONG, Comparison.GREATER_THAN, 0L, 100L, 500L), EPSILON);
        // the filter through the table: 1000 rows, quantity > 25
        assertEquals(750, Estimator.filteredRows(ORDERS, ORDERS.partitions(),
                List.of(new Predicate("o_quantity", Comparison.GREATER_THAN, 25L))), EPSILON);
    }

    @Test
    void stringRangeUsesSelingersThird() {
        assertEquals(1.0 / 3, Estimator.rangeSelectivity(ColumnType.STRING, Comparison.LESS_THAN, "A", "Z", "M"), EPSILON);
    }

    @Test
    void severalFiltersMultiply() {
        // independence: 1000 * 1/100 * 3/4
        assertEquals(7.5, Estimator.filteredRows(ORDERS, ORDERS.partitions(), List.of(
                new Predicate("o_custname", Comparison.EQUALS, "Anna"),
                new Predicate("o_quantity", Comparison.GREATER_THAN, 25L))), EPSILON);
    }

    @Test
    void joinDividesByTheLargerNdv() {
        // |R| * |S| / max(ndv(R.a), ndv(S.b)): 1000 orders, 100 customers, both NDV 100
        assertEquals(1000, Estimator.joinRows(1000, 100, 100, 100), EPSILON);
        assertEquals(1000 * 50 / 200.0, Estimator.joinRows(1000, 50, 200, 50), EPSILON);
        assertEquals(0, Estimator.joinRows(0, 50, 0, 50), EPSILON);
    }

    @Test
    void inputNdvIsCappedAtTheInputsRowsAndUnknownMeansUnique() {
        assertEquals(100, Estimator.inputNdv(100, 1000, 1000), EPSILON);
        assertEquals(10, Estimator.inputNdv(100, 1000, 10), EPSILON);    // a filtered input
        assertEquals(1000, Estimator.inputNdv(Statistics.UNKNOWN, 1000, 1000), EPSILON);
    }

    // A partition with min/max/NDV for a (STRING, LONG) schema
    static PartitionMetadata partition(int rows, String minS, String maxS, long minL, long maxL, long ndvS, long ndvL) {
        PartitionMetadata partition = new PartitionMetadata();
        partition.file = "test.bin";
        partition.rowCount = rows;
        partition.minValues = new ArrayList<>(List.of(minS, minL));
        partition.maxValues = new ArrayList<>(List.of(maxS, maxL));
        partition.ndvValues = new ArrayList<>(List.of(ndvS, ndvL));
        return partition;
    }
}
