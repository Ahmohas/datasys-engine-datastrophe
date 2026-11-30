package dk.itu.datasys;

import java.util.ArrayList;
import java.util.List;

/** Per-table statistics derived from per-partition catalog entries. */
final class Statistics {

    /** NDV of a column whose statistics are missing (partitions written before v0.11). */
    static final long UNKNOWN = -1;

    private Statistics() {
    }

    /**
     * Merges per-partition NDVs into one table NDV. The true value lies between max (every
     * value in every partition) and sum (no value in two partitions). A column unique within
     * every partition looks like a key, and keys are unique across partitions: sum. Otherwise
     * values repeat, and repeating columns tend to repeat the same values everywhere: max.
     * See docs/optimizer-design.md.
     */
    static long tableNdv(List<Long> partitionNdvs, List<Integer> partitionRows) {
        if (partitionNdvs.size() != partitionRows.size()) {
            throw new IllegalArgumentException("one row count per partition NDV expected");
        }
        boolean uniqueEverywhere = true;
        long sum = 0;
        long max = 0;
        for (int i = 0; i < partitionNdvs.size(); i++) {
            long ndv = partitionNdvs.get(i);
            uniqueEverywhere &= ndv == partitionRows.get(i);
            sum += ndv;
            max = Math.max(max, ndv);
        }
        return uniqueEverywhere ? sum : max;
    }

    /** The table NDV of one column over the given partitions, or UNKNOWN if any lacks it. */
    static long columnNdv(List<PartitionMetadata> partitions, int columnIndex) {
        List<Long> ndvs = new ArrayList<>();
        List<Integer> rows = new ArrayList<>();
        for (PartitionMetadata partition : partitions) {
            if (partition.ndvValues.size() <= columnIndex) {
                return UNKNOWN;
            }
            ndvs.add(partition.ndvValues.get(columnIndex));
            rows.add(partition.rowCount);
        }
        return tableNdv(ndvs, rows);
    }
}
