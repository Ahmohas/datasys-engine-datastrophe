package dk.itu.datasys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The greedy optimizer over hand-made catalog statistics: plans are built and inspected, never
 * executed, so no data files are needed.
 */
class OptimizerTest {

    // A star: fact table f (10,000 rows) joins dimension a on f_a = a_id and dimension b on
    // f_b = b_id. A filter a_x = 5 leaves about 1 row of a's 100.
    private static final TableMetadata B = table(10, List.of(col("b_id")), 10L);
    private static final TableMetadata F = table(10_000, List.of(col("f_a"), col("f_b")), 100L, 10L);
    private static final TableMetadata A = table(100, List.of(col("a_id"), col("a_x")), 100L, 100L);

    // Listed b, f, a: FROM-list order joins b with f first, 10,000 rows, the worst start
    private static final SelectStatement STAR = new SelectStatement(
            List.of("b", "f", "a"),
            List.of(new Predicate("a_x", Comparison.EQUALS, 5L)),
            List.of(new JoinPredicate("f_b", "b_id"), new JoinPredicate("f_a", "a_id")));

    // Required test 3: the FROM-list order is the worst; the optimizer starts where it is smallest
    @Test
    void picksTheSmallestJoinFirstWhenTheFromListOrderIsTheWorst() {
        Plan syntax = new Planner(null, JoinMode.SYNTAX).plan(STAR, List.of(B, F, A));
        Plan optimized = new Planner(null, JoinMode.OPTIMIZED).plan(STAR, List.of(B, F, A));

        assertEquals(List.of("b", "f", "a"), syntax.joinOrder());
        assertEquals(10_000, firstJoin(syntax).estRows(), 1e-9);

        // a (about 1 row after the filter) joins f first: 10,000 * 1 / max(100, 1) = 100
        assertEquals(List.of("a", "f", "b"), optimized.joinOrder());
        assertEquals(100, firstJoin(optimized).estRows(), 1e-9);
        // then b: 100 * 10 / max(10, 10) = 100
        assertEquals(100, lastJoin(optimized).estRows(), 1e-9);
    }

    // Required test 3: never a cross product while a connected join exists
    @Test
    void neverStartsWithACrossProductEvenWhenItWouldBeSmallest() {
        // y (2 rows) and z (3 rows) only connect through x (1,000 rows); y x z would be 6 rows,
        // but it has no join predicate, so the plan must go through x
        TableMetadata y = table(2, List.of(col("y_id")), 2L);
        TableMetadata z = table(3, List.of(col("z_id")), 3L);
        TableMetadata x = table(1000, List.of(col("x_y"), col("x_z")), 2L, 3L);
        SelectStatement select = new SelectStatement(
                List.of("y", "z", "x"),
                List.of(),
                List.of(new JoinPredicate("x_y", "y_id"), new JoinPredicate("x_z", "z_id")));

        Plan plan = new Planner(null, JoinMode.OPTIMIZED).plan(select, List.of(y, z, x));

        assertEquals(List.of("y", "x", "z"), plan.joinOrder());
        // The same FROM list is a cross product to week 10's plan
        assertThrows(IllegalArgumentException.class,
                () -> new Planner(null, JoinMode.SYNTAX).plan(select, List.of(y, z, x)));
    }

    @Test
    void rejectsACrossProductWhenNoConnectedJoinIsLeft() {
        TableMetadata y = table(2, List.of(col("y_id")), 2L);
        TableMetadata x = table(1000, List.of(col("x_y")), 2L);
        TableMetadata z = table(3, List.of(col("z_id")), 3L);
        SelectStatement select = new SelectStatement(
                List.of("y", "x", "z"), List.of(), List.of(new JoinPredicate("x_y", "y_id")));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Planner(null, JoinMode.OPTIMIZED).plan(select, List.of(y, x, z)));
        assertTrue(e.getMessage().contains("No join predicate connects z"), e.getMessage());
        assertTrue(e.getMessage().contains("cross product"), e.getMessage());
    }

    // Required test 4: the smaller estimated input builds
    @Test
    void theSmallerEstimatedInputBuilds() {
        Plan plan = new Planner(null, JoinMode.OPTIMIZED).plan(STAR, List.of(B, F, A));

        // First join: filtered a (about 1 row) builds, f (10,000 rows) probes
        HashJoinOperator first = firstJoin(plan);
        FilterOperator filtered = assertInstanceOf(FilterOperator.class, first.build());
        assertEquals("a", assertInstanceOf(ScanOperator.class, filtered.child()).tableName());
        assertEquals("f", assertInstanceOf(ScanOperator.class, first.probe()).tableName());

        // Second join: b (10 rows) is smaller than the joined a, f (100 rows), so b builds
        HashJoinOperator last = lastJoin(plan);
        assertEquals("b", assertInstanceOf(ScanOperator.class, last.build()).tableName());
        assertEquals(first, last.probe());
    }

    // Required test 5: a rearranged plan still emits FROM-list column order
    @Test
    void rearrangedPlanStillEmitsColumnsInFromListOrder() {
        Plan plan = new Planner(null, JoinMode.OPTIMIZED).plan(STAR, List.of(B, F, A));

        // The joins produce b, a, f columns; the column order operator restores b, f, a
        ColumnOrderOperator top = assertInstanceOf(ColumnOrderOperator.class, plan.root());
        assertEquals(List.of("b_id", "a_id", "a_x", "f_a", "f_b"), names(top.child()));
        assertEquals(List.of("b_id", "f_a", "f_b", "a_id", "a_x"), names(plan.root()));
    }

    @Test
    void columnOrderOperatorMovesValuesWithTheirColumns() {
        TestListOperator child = new TestListOperator(
                List.of(col("b_id"), col("a_id"), col("f_a")),
                List.<Object[]>of(new Object[] {1L, 2L, 3L}));

        ColumnOrderOperator reordered = new ColumnOrderOperator(child, new int[] {0, 2, 1});

        List<Object[]> rows = FilterOperatorTest.drain(reordered);
        assertEquals(List.of(1L, 3L, 2L), List.of(rows.get(0)));
        assertEquals(List.of("b_id", "f_a", "a_id"), names(reordered));
    }

    private static HashJoinOperator firstJoin(Plan plan) {
        HashJoinOperator join = lastJoin(plan);
        while (join.probe() instanceof HashJoinOperator || join.build() instanceof HashJoinOperator) {
            join = (HashJoinOperator) (join.probe() instanceof HashJoinOperator ? join.probe() : join.build());
        }
        return join;
    }

    private static HashJoinOperator lastJoin(Plan plan) {
        Operator root = plan.root();
        if (root instanceof ColumnOrderOperator reorder) {
            root = reorder.child();
        }
        return assertInstanceOf(HashJoinOperator.class, root);
    }

    private static List<String> names(Operator operator) {
        return operator.schema().stream().map(ColumnSpec::name).toList();
    }

    private static ColumnSpec col(String name) {
        return new ColumnSpec(name, ColumnType.LONG);
    }

    /** One partition of {@code rows} rows, values 0..99 in every column, the given NDVs. */
    private static TableMetadata table(int rows, List<ColumnSpec> columns, Long... ndvs) {
        PartitionMetadata partition = new PartitionMetadata();
        partition.file = "hand-made.bin";
        partition.rowCount = rows;
        partition.minValues = new ArrayList<>();
        partition.maxValues = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            partition.minValues.add(0L);
            partition.maxValues.add(99L);
        }
        partition.ndvValues = new ArrayList<>(List.of(ndvs));
        return new TableMetadata(columns, 1, 1, List.of(partition));
    }
}
