package dk.itu.datasys;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a bound SELECT into an operator tree.
 *
 * <p>First one pipeline per FROM-list table, as in Part 1: a scan over the partitions that
 * survive pruning, wrapped in a filter for each of that table's filters. Pruning happens
 * here, from the catalog's min/max summaries alone, before any data file is opened. Each
 * pipeline gets an estimated row count from the catalog statistics.
 *
 * <p>Then the pipelines are joined. {@link JoinMode#SYNTAX} folds the FROM list left to right,
 * the joined-so-far side building (week 10). {@link JoinMode#OPTIMIZED} orders joins greedily,
 * smallest estimated intermediate result first, and lets the smaller estimated input build;
 * a {@link ColumnOrderOperator} on top restores FROM-list column order. See
 * docs/optimizer-design.md.
 */
public final class Planner {

    private static final Logger LOGGER = LoggerFactory.getLogger(Planner.class);

    private final StorageEngine storage;
    private final JoinMode mode;

    public Planner(StorageEngine storage) {
        this(storage, JoinMode.OPTIMIZED);
    }

    public Planner(StorageEngine storage, JoinMode mode) {
        this.storage = storage;
        this.mode = mode;
    }

    /** Plans against each table's current version. */
    public Plan plan(SelectStatement select) {
        return plan(select, select.tableNames().stream().map(storage::snapshot).toList());
    }

    /** Plans a single-table SELECT against a pinned version. */
    public Plan plan(SelectStatement select, TableMetadata table) {
        return plan(select, List.of(table));
    }

    /**
     * One input of a join: an operator, the FROM-list positions of the tables whose columns
     * its rows carry (in row order), and its estimated row count.
     */
    private record Input(Operator operator, List<Integer> tables, double estRows) { }

    /**
     * Plans against pinned versions, one per FROM-list table and in FROM-list order; no
     * table is looked up again.
     */
    public Plan plan(SelectStatement select, List<TableMetadata> tables) {
        List<String> tableNames = select.tableNames();
        if (tables.size() != tableNames.size()) {
            throw new IllegalArgumentException("one pinned version per FROM-list table expected");
        }
        Context context = new Context(
                select,
                tables,
                new ColumnResolver(tableNames, tables.stream().map(TableMetadata::columns).toList()));

        // One pipeline per table: scan, pruned by that table's filters, wrapped in its filters
        List<Input> inputs = new ArrayList<>();
        List<Plan.TableScan> scans = new ArrayList<>();
        for (int i = 0; i < tableNames.size(); i++) {
            final int table = i;
            List<Predicate> filters = select.filters().stream()
                    .filter(filter -> context.resolver.resolve(filter.columnName()).table() == table)
                    .toList();
            ScanStats stats = new ScanStats(tables.get(i).partitions().size());
            List<PartitionMetadata> surviving = prune(tables.get(i), filters, stats);
            logStats(tableNames.get(i), tables.get(i), stats);
            context.surviving.add(surviving);

            double estRows = Estimator.filteredRows(tables.get(i), surviving, filters);
            LOGGER.debug("operation=estimate table={} rows={} filters={} estRows={}",
                    tableNames.get(i), Math.round(Estimator.baseRows(surviving)), filters.size(),
                    Math.round(estRows));

            Operator pipeline = new ScanOperator(storage, tableNames.get(i), tables.get(i).columns(), surviving);
            for (Predicate filter : filters) {
                pipeline = new FilterOperator(pipeline, filter);
            }
            inputs.add(new Input(pipeline, List.of(i), estRows));
            scans.add(new Plan.TableScan(tableNames.get(i), tables.get(i).version(), stats));
        }

        if (tableNames.size() == 1) {
            return new Plan(inputs.get(0).operator(), scans, tableNames, mode);
        }

        Input joined = mode == JoinMode.SYNTAX
                ? joinInFromListOrder(context, inputs)
                : joinGreedily(context, inputs);

        List<String> joinOrder = context.joinOrder.stream().map(tableNames::get).toList();
        return new Plan(inFromListOrder(context, joined), scans, joinOrder, mode);
    }

    /** What the join-ordering steps need to know about the statement. */
    private static final class Context {
        final SelectStatement select;
        final List<TableMetadata> tables;
        final ColumnResolver resolver;
        final List<List<PartitionMetadata>> surviving = new ArrayList<>();
        // The FROM-list positions of the tables in the order the plan joins them
        final List<Integer> joinOrder = new ArrayList<>();

        Context(SelectStatement select, List<TableMetadata> tables, ColumnResolver resolver) {
            this.select = select;
            this.tables = tables;
            this.resolver = resolver;
        }

        String name(int table) {
            return select.tableNames().get(table);
        }

        String names(List<Integer> tables) {
            return String.join("+", tables.stream().map(this::name).toList());
        }
    }

    // ---- JoinMode.SYNTAX: week 10's plan

    private Input joinInFromListOrder(Context context, List<Input> inputs) {
        Input joined = inputs.get(0);
        context.joinOrder.add(0);
        for (int i = 1; i < inputs.size(); i++) {
            JoinPredicate join = connectingJoin(context.select, context.resolver, context.select.tableNames(), i);
            context.joinOrder.add(i);
            joined = join(context, joined, inputs.get(i), join, i, estimate(context, joined, inputs.get(i), join));
        }
        return joined;
    }

    /**
     * The one join predicate that connects table {@code i} to the tables before it. No such
     * predicate would make a cross product; more than one is not supported (we reject it
     * rather than silently apply only one).
     */
    private static JoinPredicate connectingJoin(
            SelectStatement select,
            ColumnResolver resolver,
            List<String> tableNames,
            int i) {

        List<JoinPredicate> connecting = select.joins().stream()
                .filter(join -> {
                    int left = resolver.resolve(join.leftColumn()).table();
                    int right = resolver.resolve(join.rightColumn()).table();
                    return (left == i && right < i) || (right == i && left < i);
                })
                .toList();
        String earlier = String.join(", ", tableNames.subList(0, i));
        if (connecting.isEmpty()) {
            throw new IllegalArgumentException("No join predicate connects table " + tableNames.get(i)
                    + " to the tables before it (" + earlier + "); that would be a cross product."
                    + " Reorder the FROM list so that every table joins a table listed before it.");
        }
        if (connecting.size() > 1) {
            throw new IllegalArgumentException("Table " + tableNames.get(i) + " has "
                    + connecting.size() + " join predicates to the tables before it (" + earlier
                    + "); only one join predicate per table is supported.");
        }
        return connecting.get(0);
    }

    // ---- JoinMode.OPTIMIZED: greedy, smallest estimated intermediate result first

    private Input joinGreedily(Context context, List<Input> inputs) {
        List<JoinPredicate> joins = context.select.joins();
        if (joins.isEmpty()) {
            throw crossProduct(context, List.of(0), allTablesBut(context, Set.of(0)));
        }

        // Step 1: the join predicate with the smallest estimated output; ties by FROM-list position
        JoinPredicate first = null;
        double firstEst = 0;
        int firstA = 0;
        int firstB = 0;
        for (JoinPredicate join : joins) {
            int a = context.resolver.resolve(join.leftColumn()).table();
            int b = context.resolver.resolve(join.rightColumn()).table();
            int lo = Math.min(a, b);
            int hi = Math.max(a, b);
            double est = estimate(context, inputs.get(lo), inputs.get(hi), join);
            LOGGER.debug("operation=optimize step=1 candidate={}+{} join={}={} estRows={}",
                    context.name(lo), context.name(hi), join.leftColumn(), join.rightColumn(), Math.round(est));
            if (first == null || est < firstEst
                    || (est == firstEst && (lo < firstA || (lo == firstA && hi < firstB)))) {
                first = join;
                firstEst = est;
                firstA = lo;
                firstB = hi;
            }
        }
        // The smaller estimated input builds; on a tie the earlier FROM-list table does
        int buildTable = inputs.get(firstB).estRows() < inputs.get(firstA).estRows() ? firstB : firstA;
        int probeTable = buildTable == firstA ? firstB : firstA;
        context.joinOrder.add(buildTable);
        context.joinOrder.add(probeTable);
        Input joined = join(context, inputs.get(buildTable), inputs.get(probeTable), first, 1, firstEst);
        logChoice(1, context, joined, firstEst);

        Set<Integer> done = new HashSet<>(joined.tables());
        Set<JoinPredicate> used = new HashSet<>(List.of(first));

        // Next steps: among the tables connected to the joined ones, the smallest join output
        for (int step = 2; done.size() < inputs.size(); step++) {
            int bestTable = -1;
            JoinPredicate bestJoin = null;
            double bestEst = 0;
            for (int t = 0; t < inputs.size(); t++) {
                if (done.contains(t)) {
                    continue;
                }
                List<JoinPredicate> connecting = connecting(context, t, done);
                if (connecting.isEmpty()) {
                    continue;
                }
                if (connecting.size() > 1) {
                    throw new IllegalArgumentException("Table " + context.name(t) + " has "
                            + connecting.size() + " join predicates to the tables joined before it ("
                            + context.names(joined.tables())
                            + "); only one join predicate per table is supported.");
                }
                double est = estimate(context, joined, inputs.get(t), connecting.get(0));
                LOGGER.debug("operation=optimize step={} candidate={}+{} join={}={} estRows={}",
                        step, context.names(joined.tables()), context.name(t),
                        connecting.get(0).leftColumn(), connecting.get(0).rightColumn(), Math.round(est));
                if (bestJoin == null || est < bestEst) {
                    bestTable = t;
                    bestJoin = connecting.get(0);
                    bestEst = est;
                }
            }
            if (bestJoin == null) {
                throw crossProduct(context, joined.tables(), allTablesBut(context, done));
            }
            // The smaller estimated input builds; on a tie the joined-so-far side does
            Input next = inputs.get(bestTable);
            context.joinOrder.add(bestTable);
            joined = next.estRows() < joined.estRows()
                    ? join(context, next, joined, bestJoin, step, bestEst)
                    : join(context, joined, next, bestJoin, step, bestEst);
            logChoice(step, context, joined, bestEst);
            done.add(bestTable);
            used.add(bestJoin);
        }

        if (used.size() < joins.size()) {
            throw new IllegalArgumentException("The join predicates form a cycle; only one join predicate"
                    + " per table is supported.");
        }
        return joined;
    }

    /** The join predicates between table {@code t} and the tables already joined. */
    private static List<JoinPredicate> connecting(Context context, int t, Set<Integer> done) {
        return context.select.joins().stream()
                .filter(join -> {
                    int a = context.resolver.resolve(join.leftColumn()).table();
                    int b = context.resolver.resolve(join.rightColumn()).table();
                    return (a == t && done.contains(b)) || (b == t && done.contains(a));
                })
                .toList();
    }

    private static List<Integer> allTablesBut(Context context, Set<Integer> done) {
        List<Integer> rest = new ArrayList<>();
        for (int t = 0; t < context.select.tableNames().size(); t++) {
            if (!done.contains(t)) {
                rest.add(t);
            }
        }
        return rest;
    }

    private static IllegalArgumentException crossProduct(Context context, List<Integer> joined, List<Integer> rest) {
        return new IllegalArgumentException("No join predicate connects " + context.names(rest).replace("+", ", ")
                + " to " + context.names(joined).replace("+", ", ")
                + "; that would be a cross product. Add a join predicate for every table.");
    }

    // The join itself, with its build and probe sides, is logged by join()
    private static void logChoice(int step, Context context, Input joined, double est) {
        LOGGER.debug("operation=optimize step={} chosen={} estRows={}",
                step, context.names(context.joinOrder), Math.round(est));
    }

    // ---- Shared by both modes

    /**
     * Builds one hash join. The key positions follow from where each side's tables sit in its
     * rows; the output covers the build side's tables, then the probe side's.
     */
    private Input join(Context context, Input build, Input probe, JoinPredicate join, int number, double estRows) {
        ColumnResolver.Column left = context.resolver.resolve(join.leftColumn());
        ColumnResolver.Column right = context.resolver.resolve(join.rightColumn());
        ColumnResolver.Column built = build.tables().contains(left.table()) ? left : right;
        ColumnResolver.Column probed = built == left ? right : left;
        int buildKey = position(context, build.tables(), built);
        int probeKey = position(context, probe.tables(), probed);

        List<Integer> tables = new ArrayList<>(build.tables());
        tables.addAll(probe.tables());
        LOGGER.debug(
                "operation=plan join={}={} build={} probe={} buildKey={} probeKey={} estRows={}",
                built.name(),
                probed.name(),
                context.names(build.tables()),
                context.names(probe.tables()),
                buildKey,
                probeKey,
                Math.round(estRows));
        // Labelled with the tables joined so far, in join order (the caller has added the new one)
        HashJoinOperator operator = new HashJoinOperator(
                build.operator(), probe.operator(), buildKey, probeKey,
                number, context.joinOrder.stream().map(context::name).toList(), estRows);
        return new Input(operator, tables, estRows);
    }

    /** Estimated output of joining two inputs on a predicate. */
    private static double estimate(Context context, Input a, Input b, JoinPredicate join) {
        ColumnResolver.Column left = context.resolver.resolve(join.leftColumn());
        ColumnResolver.Column right = context.resolver.resolve(join.rightColumn());
        ColumnResolver.Column inA = a.tables().contains(left.table()) ? left : right;
        ColumnResolver.Column inB = inA == left ? right : left;
        return Estimator.joinRows(a.estRows(), b.estRows(), ndv(context, inA, a), ndv(context, inB, b));
    }

    /** NDV of a base-table column inside a join input: the base table's NDV, capped at the input's rows. */
    private static double ndv(Context context, ColumnResolver.Column column, Input input) {
        List<PartitionMetadata> surviving = context.surviving.get(column.table());
        return Estimator.inputNdv(
                Statistics.columnNdv(surviving, column.localIndex()),
                Estimator.baseRows(surviving),
                input.estRows());
    }

    /** Position of a column in rows that carry the given tables' columns, in that order. */
    private static int position(Context context, List<Integer> tables, ColumnResolver.Column column) {
        int offset = 0;
        for (int table : tables) {
            if (table == column.table()) {
                return offset + column.localIndex();
            }
            offset += context.tables.get(table).columns().size();
        }
        throw new IllegalStateException("column " + column.name() + " is not in this input");
    }

    /** The joined rows with their columns put back into FROM-list order, if the plan moved them. */
    private static Operator inFromListOrder(Context context, Input joined) {
        List<Integer> fromList = new ArrayList<>();
        for (int t = 0; t < context.tables.size(); t++) {
            fromList.add(t);
        }
        if (joined.tables().equals(fromList)) {
            return joined.operator();
        }
        List<Integer> source = new ArrayList<>();
        for (int t = 0; t < context.tables.size(); t++) {
            int offset = 0;
            for (int table : joined.tables()) {
                if (table == t) {
                    break;
                }
                offset += context.tables.get(table).columns().size();
            }
            for (int local = 0; local < context.tables.get(t).columns().size(); local++) {
                source.add(offset + local);
            }
        }
        return new ColumnOrderOperator(joined.operator(), source.stream().mapToInt(Integer::intValue).toArray());
    }

    /** The partitions of a table that every filter on it may match. */
    private static List<PartitionMetadata> prune(TableMetadata table, List<Predicate> filters, ScanStats stats) {
        List<PartitionMetadata> surviving = new ArrayList<>();
        for (PartitionMetadata partition : table.partitions()) {
            boolean mayMatch = true;
            for (Predicate filter : filters) {
                int columnIndex = columnIndex(table, filter.columnName());
                LOGGER.debug(
                        "operation=plan partition={} column={} min={} max={}",
                        partition.file,
                        filter.columnName(),
                        LogText.safe(partition.minValues.get(columnIndex)),
                        LogText.safe(partition.maxValues.get(columnIndex)));
                ColumnType type = table.columns().get(columnIndex).type();
                mayMatch = mayMatch && Pruning.mayContainMatch(type, partition, columnIndex, filter);
            }
            if (mayMatch) {
                stats.recordRead();
                surviving.add(partition);
                LOGGER.debug("operation=plan partition={} decision=READ", partition.file);
            } else {
                stats.recordPruned();
                LOGGER.debug("operation=plan partition={} decision=PRUNED", partition.file);
            }
        }
        return surviving;
    }

    static int columnIndex(TableMetadata table, String columnName) {
        for (int i = 0; i < table.columns().size(); i++) {
            if (table.columns().get(i).name().equals(columnName)) {
                return i;
            }
        }
        throw new IllegalArgumentException("Unknown column: " + columnName);
    }

    private static void logStats(String tableName, TableMetadata table, ScanStats stats) {
        LOGGER.debug(
                "operation=plan table={} version={} partitionsTotal={} partitionsRead={} partitionsPruned={}",
                tableName,
                table.version(),
                stats.partitionsTotal(),
                stats.partitionsRead(),
                stats.partitionsPruned());
    }
}
