package dk.itu.datasys;

import java.util.List;

/**
 * Cardinality estimates as pure functions over catalog numbers; no data file is read.
 * Formulas and their sources are in docs/optimizer-design.md.
 */
final class Estimator {

    /** System R's selectivity of an equality filter when the column's NDV is unknown. */
    static final double DEFAULT_EQUALITY = 1.0 / 10;

    /** System R's selectivity of a range filter that cannot be interpolated. */
    static final double DEFAULT_RANGE = 1.0 / 3;

    private Estimator() {
    }

    /** Base table: the rows of the partitions that survive pruning. */
    static double baseRows(List<PartitionMetadata> partitions) {
        double rows = 0;
        for (PartitionMetadata partition : partitions) {
            rows += partition.rowCount;
        }
        return rows;
    }

    /** {@code col = c}: one value out of ndv; System R's 1/10 if the NDV is unknown. */
    static double equalitySelectivity(long ndv) {
        if (ndv == Statistics.UNKNOWN) {
            return DEFAULT_EQUALITY;
        }
        return ndv == 0 ? 0 : 1.0 / ndv;
    }

    /**
     * {@code col < c} or {@code col > c}: linear interpolation between min and max for
     * numbers (uniform distribution), System R's 1/3 for strings.
     */
    static double rangeSelectivity(ColumnType type, Comparison comparison, Object min, Object max, Object constant) {
        if (type == ColumnType.STRING) {
            return DEFAULT_RANGE;
        }
        double lo = ((Number) min).doubleValue();
        double hi = ((Number) max).doubleValue();
        double c = ((Number) constant).doubleValue();
        double below;   // fraction of values smaller than c
        if (hi == lo) {
            below = c > lo ? 1 : 0;
        } else {
            below = Math.max(0, Math.min(1, (c - lo) / (hi - lo)));
        }
        return switch (comparison) {
            case LESS_THAN -> below;
            case GREATER_THAN -> hi == lo ? (c < hi ? 1 : 0) : 1 - below;
            case EQUALS -> throw new IllegalArgumentException("equality is not a range filter");
        };
    }

    /** Equi-join: |R| * |S| / max(ndv(R.a), ndv(S.b)), assuming containment of value sets. */
    static double joinRows(double leftRows, double rightRows, double leftNdv, double rightNdv) {
        double ndv = Math.max(leftNdv, rightNdv);
        return ndv <= 0 ? 0 : leftRows * rightRows / ndv;
    }

    /**
     * A table after pruning and filters: the surviving partitions' rows times each filter's
     * selectivity (independence assumption).
     */
    static double filteredRows(TableMetadata table, List<PartitionMetadata> surviving, List<Predicate> filters) {
        double rows = baseRows(surviving);
        if (rows == 0) {
            return 0;
        }
        for (Predicate filter : filters) {
            int index = Planner.columnIndex(table, filter.columnName());
            ColumnType type = table.columns().get(index).type();
            if (filter.comparison() == Comparison.EQUALS) {
                rows *= equalitySelectivity(Statistics.columnNdv(surviving, index));
            } else {
                rows *= rangeSelectivity(type, filter.comparison(),
                        min(type, surviving, index), max(type, surviving, index), filter.constant());
            }
        }
        return rows;
    }

    /**
     * NDV of a base-table column as it arrives in a join input: the base table's NDV, capped
     * at the input's estimated rows. An unknown NDV counts as unique (NDV = rows).
     */
    static double inputNdv(long baseNdv, double baseRows, double inputRows) {
        double ndv = baseNdv == Statistics.UNKNOWN ? baseRows : baseNdv;
        return Math.min(ndv, inputRows);
    }

    private static Object min(ColumnType type, List<PartitionMetadata> partitions, int index) {
        Object min = partitions.get(0).minValues.get(index);
        for (PartitionMetadata partition : partitions) {
            if (Pruning.compare(type, partition.minValues.get(index), min) < 0) {
                min = partition.minValues.get(index);
            }
        }
        return min;
    }

    private static Object max(ColumnType type, List<PartitionMetadata> partitions, int index) {
        Object max = partitions.get(0).maxValues.get(index);
        for (PartitionMetadata partition : partitions) {
            if (Pruning.compare(type, partition.maxValues.get(index), max) > 0) {
                max = partition.maxValues.get(index);
            }
        }
        return max;
    }
}
