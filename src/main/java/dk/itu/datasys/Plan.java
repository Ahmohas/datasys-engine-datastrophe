package dk.itu.datasys;

import java.util.List;

/**
 * An executable operator tree, plus what planning decided: the pruning statistics for each
 * table, the order in which tables were joined, and the join mode that chose it.
 */
public record Plan(Operator root, List<Plan.TableScan> tables, List<String> joinOrder, JoinMode mode) {

    /** What planning decided for one FROM-list table: its pinned version and its pruning statistics. */
    public record TableScan(String tableName, long version, ScanStats stats) { }

    public Plan {
        tables = List.copyOf(tables);
        joinOrder = List.copyOf(joinOrder);
    }

    /** Pruning statistics summed over all tables. */
    public ScanStats stats() {
        return ScanStats.sum(tables.stream().map(TableScan::stats).toList());
    }
}
