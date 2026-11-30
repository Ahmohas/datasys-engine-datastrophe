package dk.itu.datasys;

import java.io.PrintStream;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Runs SQL scripts: parse the whole script, then bind, plan and execute
 * statement by statement, stopping at the first error. SELECT rows are
 * written to the output stream as headerless CSV.
 */
public final class Executor {

    private static final Logger LOGGER = LoggerFactory.getLogger(Executor.class);

    private final StorageEngine storage;
    private final SqlParser parser = new SqlParser();
    private final Binder binder;
    private final Planner planner;
    private final PrintStream out;

    private int statementNumber;

    public Executor(StorageEngine storage, PrintStream out) {
        this(storage, out, JoinMode.OPTIMIZED);
    }

    public Executor(StorageEngine storage, PrintStream out, JoinMode mode) {
        this.storage = storage;
        this.binder = new Binder(storage);
        this.planner = new Planner(storage, mode);
        this.out = out;
    }

    public void executeScript(String sqlText) {
        // Script-level parsing is outside any statement, so it logs under statementNumber 0.
        // Set it here, not only in Engine.main: the MDC is per thread, and a script run on any
        // other thread would otherwise log an empty field that COPY into `logs` rejects.
        MDC.put("statementNumber", "0");
        List<Statement> statements = parser.parse(sqlText);
        try {
            for (Statement statement : statements) {
                statementNumber++;
                MDC.put("statementNumber", String.valueOf(statementNumber));
                execute(statement);
            }
        } finally {
            MDC.put("statementNumber", "0");
            out.flush();
        }
    }

    private void execute(Statement statement) {
        long start = System.nanoTime();
        try {
            binder.bind(statement);
            switch (statement) {
                case CreateTableStatement s -> {
                    TableMetadata created = storage.createTable(s.tableName(), s.columns());
                    LOGGER.debug("statement=CREATE_TABLE table={} version={} durationMs={}",
                            s.tableName(), created.version(), elapsedMs(start));
                }
                case CopyStatement s -> {
                    CopyResult result = storage.copyFile(s.tableName(), s.csvFilePath());
                    LOGGER.debug("statement=COPY table={} rows={} partitions={} version={} durationMs={}",
                            s.tableName(), result.rows(), result.partitions(), result.version(),
                            elapsedMs(start));
                }
                case DeleteStatement s -> {
                    DeleteResult result = storage.delete(s.tableName(), s.where());
                    LOGGER.debug("statement=DELETE table={} rowsDeleted={} partitionsRewritten={} "
                                    + "partitionsCarried={} version={} durationMs={}",
                            s.tableName(), result.rowsDeleted(), result.partitionsRewritten(),
                            result.partitionsCarried(), result.version(), elapsedMs(start));
                }
                case SelectStatement s -> executeSelect(s, start);
            }
        } catch (ConflictException e) {
            // StorageEngine already logged the conflict: one ERROR line per aborted statement
            throw e;
        } catch (RuntimeException e) {
            LOGGER.error("statement failed error={} durationMs={}", LogText.safe(e.getMessage()), elapsedMs(start));
            throw e;
        }
    }

    private void executeSelect(SelectStatement select, long start) {
        // Pin one version per table at statement start; the plan and scans never look at the
        // catalog again
        List<TableMetadata> snapshots = select.tableNames().stream().map(storage::snapshot).toList();
        Plan plan = planner.plan(select, snapshots);
        Operator root = plan.root();
        long rows = 0;
        root.open();
        try {
            Object[] row;
            while ((row = root.next()) != null) {
                out.print(CsvWriter.format(row));
                rows++;
            }
        } finally {
            root.close();
        }
        // One table: table=trips version=3, as before. Several: table=orders+customers version=1+1,
        // plus the order in which the plan joined them and the mode that chose it
        LOGGER.debug("statement=SELECT table={} joinOrder={} mode={} rowsOut={} partitionsRead={} "
                        + "partitionsPruned={} version={} durationMs={}",
                String.join("+", select.tableNames()), String.join("+", plan.joinOrder()),
                plan.mode().label(), rows, plan.stats().partitionsRead(),
                plan.stats().partitionsPruned(),
                String.join("+", snapshots.stream().map(t -> String.valueOf(t.version())).toList()),
                elapsedMs(start));
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
