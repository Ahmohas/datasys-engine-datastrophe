package dk.itu.datasys;

import java.util.ArrayList;
import java.util.List;

/**
 * Rearranges the columns of its child's rows: output column i is child column {@code source[i]}.
 * The optimizer puts it on top of a reordered join plan so that {@code SELECT *} still emits
 * columns in FROM-list order.
 */
public final class ColumnOrderOperator implements Operator {

    private final Operator child;
    private final int[] source;
    private final List<ColumnSpec> schema;

    public ColumnOrderOperator(Operator child, int[] source) {
        this.child = child;
        this.source = source.clone();
        List<ColumnSpec> childSchema = child.schema();
        List<ColumnSpec> columns = new ArrayList<>();
        for (int index : source) {
            columns.add(childSchema.get(index));
        }
        this.schema = List.copyOf(columns);
    }

    @Override
    public void open() {
        child.open();
    }

    @Override
    public Object[] next() {
        Object[] row = child.next();
        if (row == null) {
            return null;
        }
        Object[] out = new Object[source.length];
        for (int i = 0; i < source.length; i++) {
            out[i] = row[source[i]];
        }
        return out;
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public List<ColumnSpec> schema() {
        return schema;
    }

    public Operator child() {
        return child;
    }
}
