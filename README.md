# Quernstone

Quernstone is an analytical SQL engine in Java 21 with no runtime dependencies: its own columnar files, optimiser, code generator and parallel executor.

[Open the live demo](https://videogameoutlaw.github.io/quernstone/): a measured plan page, exported by the shell.

![An EXPLAIN ANALYZE page: operators as wheat-coloured blocks sized by time, on a pale millstone](docs/hero.png)

> Built by Claude Opus 5.5, published as an experiment.

## What it does

- **SQL**: every join kind (inner, outer, semi, anti, ASOF, LATERAL), grouping sets, cube and rollup, window functions with ROWS, RANGE and GROUPS frames and EXCLUDE, QUALIFY, recursive CTEs, correlated subqueries anywhere, PIVOT and UNPIVOT, lists, structs and maps with UNNEST, exact decimals, dates, intervals and time zones, approximate distinct counts and quantiles.
- **Storage**: a checksummed columnar format (dictionary, run length, delta, frame of reference, ALP-style doubles, FSST-style strings, zone maps, Bloom filters), and Parquet, CSV and JSON readers. Parquet includes the Thrift protocol, nested levels, Snappy and LZ4, all written here.
- **Transactions**: snapshot isolation over an append-only manifest log, with time travel: `FROM t AT (VERSION => 3)`.
- **Plans**: `EXPLAIN ANALYZE` in the terminal, as SVG or as an HTML page.

## How it works

![Architecture](docs/architecture.svg)

**Unnesting.** The binder leaves correlated subqueries in place. The unnester turns each into a dependent join, then pushes the set of distinct outer bindings down through every operator until nothing is correlated, following Neumann and Kemper. Aggregates gain the bindings as keys, windows gain them as partitions, a LIMIT becomes a row number per binding, and an empty scalar aggregate is restored by an outer join that turns missing counts into zero. Where an equality already supplies the binding, it is substituted and no binding set is built.

**Optimising.** 21 named rules, each of which can be switched off, rewrite the plan. Inner-join regions become hypergraphs and DPhyp enumerates connected subgraph pairs into a memo of relation sets. A cost model using distinct-count sketches and histograms picks the order, the build side and hash or nested loops; aggregates can move below joins. Above 12 relations a greedy order is used.

**Executing.** Operators push batches of up to 2,048 rows from morsels claimed by worker threads. Joins, aggregates and sorts partition or write runs to temporary files when a shared memory limit is passed. Finished join builds hand a Bloom filter to the probe-side scan.

**Generating code.** A filter and projection chain is compiled to one loop with typed locals and NULL flags. The class file is written by `exec/gen/ClassFile` and loaded as a hidden class. Expressions outside the supported set run on the vectorised primitives.

**Checking.** [docs/VERIFICATION.md](docs/VERIFICATION.md) lists every check. File layout is in [docs/FORMAT.md](docs/FORMAT.md).

## Run

Needs a JDK 21.

```
./build.sh
java -cp out/classes quernstone.cli.Shell mydb
```

```sql
CREATE TABLE loads AS SELECT * FROM read_csv('examples/loads.csv');
EXPLAIN ANALYZE SELECT mill, sum(kilos) FROM loads GROUP BY mill;
.explain-html plan.html
```

`-c "SQL"` runs a script and exits. `SET` changes threads, memory limit, engine mode (`generated`, `vectorised`, `interpreted`) and disabled rules.

## Test

```
./build.sh test            # everything, about 3 minutes
./build.sh test fuzz       # only names containing "fuzz"
QUERN_OPTS="-Dfuzz=20000 -Dseed=2" ./build.sh test fuzz
```

## Measurements

`java -cp out/classes quernstone.cli.Shell --bench 0.05 0.5 2` generates a grain-trade star schema, runs eleven queries here and in sqlite3 3.43.2, and compares the rows. Both hold the data in memory and warm, best of three. sqlite3 has integer primary keys on the dimensions and has run ANALYZE. It is a row store built for other work, so this shows the shape of an analytical engine rather than a contest. On a 2013 8-core Xeon with other work running (load average near 9), 2,000,000 deliveries:

| query | sqlite3 ms | Quernstone 1 thread ms | Quernstone 4 threads ms | same rows |
|---|---:|---:|---:|---|
| tonnage by year | 1354.0 | 124.7 | 37.6 | yes |
| selective scan | 195.0 | 35.9 | 12.6 | yes |
| four-way star | 433.0 | 68.8 | 26.5 | yes |
| grower ranking | 1548.0 | 128.4 | 65.7 | yes |
| above own average | 3193.0 | 214.9 | 62.7 | yes |
| never rejected | 177.0 | 22.3 | 12.7 | yes |
| monthly change | 1385.0 | 45.7 | 15.8 | yes |
| distinct pairs | 1693.0 | 230.3 | 114.3 | yes |
| biggest loads | 906.0 | 699.3 | 207.8 | yes |
| price bands | 2258.0 | 172.8 | 58.6 | yes |
| name search | 356.0 | 62.7 | 23.1 | yes |

At 50,000 rows sqlite3 is faster on five of eleven queries against one thread, and on four against four threads.

Fuzzing so far: 30,000 queries against sqlite3 in two seeds (11 differed, all RIGHT or FULL joins where the reference interpreter sides with the engine), 15,000 against the reference interpreter, 31,400 plans under rule toggles, 5,000 predicates partitioned. Testing found three real defects on the way, all fixed: renaming projections lost their column ids, join ordering dropped single-table predicates when filter pushdown was off, and pruning failed on a grouping set with no aggregates (the last by a hand-written query).

## Limitations

- Only inner-join regions are reordered; outer, semi and anti joins stay where the query put them.
- Windows, ASOF and MARK joins, INTERSECT, EXCEPT and shared subplans are held in memory. Distinct and ordered aggregate states can exceed the memory limit.
- Code generation covers filters and projections. Aggregate updates and join probes are vectorised.
- Columns are `long[]`, `double[]` or `Object[]`: strings are Java strings, so text-heavy queries allocate.
- An UPDATE writes new rows and marks old ones; there is no compaction. Conflicts are found between deletes and updates, so write skew is possible, as in any snapshot isolation.
- Subqueries inside CASE branches are evaluated even for rows that skip the branch. DISTINCT window aggregates, row comparison with `<`, and aggregates of an outer query's columns are not supported.
- Parquet: no ZSTD or GZIP, and no checksum on the footer. CSV and JSON files are read whole.
- One process may open a database directory at a time.

## License

MIT
