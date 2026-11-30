# Optimizer design: statistics, estimates and join order (Exercise 11)

Week 10 joined tables in `FROM`-list order. From this week on the planner estimates every join
output from catalog statistics and orders joins so that intermediate results stay small. The
week 12 report distills this document.

## Statistics

Per table the planner knows, from the catalog alone and without reading data:

- **Row count per partition** (`rowCount`), as since Part 1.
- **Min and max per column per partition**, as since Part 1. They prune partitions and now also
  drive range-filter estimates.
- **NDV per column per partition** (`ndvValues`), new: the number of distinct values, counted
  exactly with one `HashSet` per column while `PartitionWriter` writes the partition, right next to
  min/max. `STRING` columns count too, because our join keys are strings. Each NDV is logged when it
  is created: `operation=copyFile table=orders partition=orders-partition-0.bin column=o_custname rows=4 ndv=3`.

A `HashSet` holds every distinct value of one partition at once, which is fine at course scale
(at most `maxRowsPerPartition` values per column). At a billion rows we would switch to a sketch
such as HyperLogLog (Flajolet et al., 2007): a few kilobytes per column regardless of size, about 2%
error, and, decisive for us, sketches of two partitions merge exactly into the sketch of their union.

Because `DELETE` writes its replacement partitions through the same `PartitionWriter`, they get
exact NDVs too; carried partitions keep theirs.

## Where NDV lives and how it merges

NDV lives per partition in the catalog, next to min/max, in `PartitionMetadata.ndvValues`. The
estimator needs one number per table, but NDVs do not merge exactly: for partitions with NDVs
n1..nk, the table NDV lies between `max(ni)` (every value repeats in every partition) and `sum(ni)`
(no value appears in two partitions).

**Our rule (`Statistics.tableNdv`):** if a column is unique inside every partition (`ndv == rowCount`
for all of them), it looks like a key, and keys are unique across partitions too: use the **sum**.
Otherwise the column repeats values, and repeating columns (cities, product names, customer names in
a fact table) tend to repeat the *same* values everywhere: use the **max**. The rule is exact at both
extremes, and both are common in our data. It is our own reasoning, not taken from a source. Its
weak spot is a high-cardinality column with a few duplicates per partition, where it returns the max
and underestimates NDV, which overestimates joins on that column. With one partition, the
testbed's case, both branches return the exact count.

## Roll forward and roll back

- **Roll forward:** catalogs written before v0.11 have no `ndvValues`. A missing statistic means
  *unknown*, never zero. The estimator then falls back to System R's defaults (Selinger et al.,
  1979): an equality filter keeps 1/10 of the rows, and a join on a column without NDV assumes the
  column is unique in its table (NDV = row count), so a join estimates as a key/foreign-key join,
  `|R ⋈ S| ≈ min(|R|, |S|)`. A table becomes fully known again when it is re-copied or a `DELETE`
  rewrites its partitions; partitions with and without NDV can coexist, and a column's table NDV
  counts as unknown while any of its partitions lacks one.
- **Roll back:** an engine before v0.11 reads catalogs with Jackson's default
  `FAIL_ON_UNKNOWN_PROPERTIES`, so it refuses a catalog that carries `ndvValues`. Rolling back to
  v0.10 therefore needs the field removed by hand. From v0.11 on, the catalog reader ignores
  unknown fields, so a future release can add statistics and still roll back to this one.

## The estimator (`Estimator`, pure functions over catalog numbers)

- **Base table:** the sum of `rowCount` over the partitions that survive pruning.
- **Equality filter `col = c`:** `rows / ndv(col)` (System R; lecture 10). Unknown NDV: `rows / 10`
  (Selinger's magic constant for equality).
- **Range filter `col < c` or `col > c`:** for `LONG` and `DOUBLE`, linear interpolation between the
  surviving partitions' min and max, assuming a uniform distribution (also System R):
  `(c - min) / (max - min)` for `<`, the complement for `>`, clamped to [0, 1]. For `STRING`
  columns, where interpolation is meaningless, Selinger's constant **1/3**.
- **Several filters on one table:** selectivities multiply. That is System R's independence
  assumption, and the classic source of underestimates when columns correlate (Leis et al., 2015).
- **Equi-join:** `|R ⋈ S| ≈ |R| · |S| / max(ndv(R.a), ndv(S.b))` (lecture 10; Selinger et al.,
  1979). This assumes containment of value sets: every value of the column with fewer distinct
  values finds a partner.
- **NDV in an intermediate result:** for a column of a joined result, we use the NDV of the base
  table that contributed the column, as the sheet suggests, but cap it at the estimated row count
  of the input it comes from: a filtered table of 2 rows cannot have 3 distinct customers. This is
  the assumption to revisit when an estimate goes wrong, because a join can drop values that a
  later join needs.

Estimates are doubles internally and logged rounded to whole rows.

## The heuristic: greedy, smallest intermediate result first

With four tables, exhaustive enumeration would be cheap, but the course baseline is greedy and its
choices are easy to read from the log, so we use greedy (the idea of Fegaras' Greedy Operator
Ordering, 1998, restricted to left-deep plans):

1. Estimate every table after pruning and filters.
2. Among all join predicates, start with the one whose estimated output is smallest.
3. Repeat: among the tables connected by a join predicate to the tables joined so far, add the one
   whose estimated join output is smallest.
4. **Build side:** of the two inputs of each join, the one with the smaller estimate builds the
   hash table; the larger probes. Ties keep week 10's choice (joined-so-far builds).

Ties between candidates are broken by `FROM`-list position, so a plan never depends on hash order.
Every candidate the optimizer considers gets a log line (`operation=optimize step=… candidate=…
estRows=…`), and so does the choice.

**Cross-product guardrail:** the optimizer only ever adds a table that a join predicate connects to
the tables joined so far. If no such table is left while tables remain, the query needs a cross
product, and the planner rejects it with the same kind of error as week 10. Like week 10, a table
connected to the joined set by two predicates (a cycle in the join graph) is rejected rather than
silently using only one.

**Column order:** the joined row of a reordered plan has its columns in plan order, so the planner
puts a `ColumnOrderOperator` on top that restores `FROM`-list order. `SELECT *` therefore does not
depend on the plan.

## Choosing the plan by hand: `-j`

`./engine -j optimized` (the default) uses the greedy optimizer. `./engine -j syntax` reproduces
week 10's plan exactly: left-deep in `FROM`-list order, joined-so-far builds. Week 12's benchmark
forces a join order by running `-j syntax` with the `FROM` list in the wanted order.

## Estimates and actuals in the log

Each `HashJoinOperator` receives its estimate at plan time. Its `close()` writes one line with the
estimate and the actual sizes, and the statement's summary line names the order and the mode:

```
statement=SELECT table=orders+customers+products joinOrder=customers+orders+products mode=optimized rowsOut=4 ...
operator=HashJoin join=1 tables=customers+orders estRows=4 buildKey=c_name probeKey=o_custname rowsBuild=3 rowsProbe=4 rowsOut=4
operator=HashJoin join=2 tables=customers+orders+products estRows=4 buildKey=p_name probeKey=o_prodname rowsBuild=2 rowsProbe=4 rowsOut=4
```

Both lines carry the statement's `statementNumber`, so `estRows` against `rowsOut`, the estimate
error, can be read per join and per statement through our own engine. Table lists are joined with
`+`, not with commas as in the sheet's example: `engine.log` is CSV, and a comma inside a message
would add a field and make `COPY logs` reject the file (the rule from week 5).

## Sources

- P. Selinger, M. Astrahan, D. Chamberlin, R. Lorie, T. Price. *Access Path Selection in a
  Relational Database Management System.* SIGMOD 1979. Selectivity defaults 1/10 and 1/3, linear
  interpolation, independence, the join formula.
- L. Fegaras. *A New Heuristic for Optimizing Large Queries.* DEXA 1998. Greedy Operator Ordering.
- V. Leis, A. Gubichev, A. Mirchev, P. Boncz, A. Kemper, T. Neumann. *How Good Are Query
  Optimizers, Really?* PVLDB 9(3), 2015. Estimation errors, not search, cause most bad plans.
- P. Flajolet, É. Fusy, O. Gandouet, F. Meunier. *HyperLogLog.* AofA 2007. Mergeable NDV sketches.
- Lecture 10 of the course: the equi-join formula and the greedy baseline.
