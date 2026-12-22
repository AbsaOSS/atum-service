## Deployment

How to set up database for local testing

### Using Docker

```zsh
# start up postgres docker container (optional; instead you can create atum_db on your local postgres instance; CI uses postgres:15)
docker run --name=atum_db -e POSTGRES_PASSWORD=changeme -e POSTGRES_DB=atum_db -p 5432:5432 -d postgres:15

# migrate scripts
sbt flywayMigrate

# kill & remove docker container (optional; only if using dockerized postgres instance)
docker kill atum_db
docker rm atum_db
```

### Using local postgres instance

- create database `atum_db`
- migrate scripts

```zsh
sbt flywayMigrate
```

In case some structures are already present in the database, you can use

```zsh
sbt flywayClean 
```

to remove them or

```zsh
sbt flywayBaseline 
```

to set the current state as the baseline.

### Substring-search rollout and rollback

- `V1.0.0.1` creates the `pg_trgm` extension (`CREATE EXTENSION IF NOT EXISTS`, like `hstore`). The deploy role must be
  allowed to create it (trusted extension since PostgreSQL 13), otherwise a DBA must preinstall it. An existing
  installation must be resolvable from the migration session's `search_path` (normally `public`), as `V1.0.0.2` refers
  to its `gin_trgm_ops` operator class unqualified.
- `V1.0.0.2` builds the trigram index concurrently; allow capacity for the index and its build. A failed build can
  leave an invalid index: drop it concurrently, repair the failed Flyway entry as appropriate, and retry.
- To roll back `V1.0.0.3`, restore the `runs.search_partitionings` definition, owner and grants from `V0.10.0.14`
  through a **new forward migration**. Do not edit applied migrations or drop the function used by existing callers.
  After restoring it, the trigram index may be dropped concurrently and the extension may remain installed.
- `SearchPartitioningsPerformanceIntegrationTests` measures buffer work from the actual stored function on a larger
  fixture, including mixed filters and all plan-cache modes. Run it with the database `testIT` suite; it does not rely
  on machine-specific elapsed-time limits or privileged `auto_explain` settings.

## Schema Organization

The database is organized into three main schemas:

- **`runs`**: Core partitioning, checkpoint, and measure definition operations along with their metadata, plus
  `search_partitionings` (key/value, key-existence, partial/exact key-set, non-blank author, key/value substring with at
  least 2 non-whitespace characters, and checkpoint time-window search, backed by `runs.partitionings` GIN and
  `partitionings_created_by_idx` B-tree from `V0.10.0.15`, the `pg_trgm` trigram GIN index
  `partitionings_keys_to_values_text_trgm_idx` for the substring search from `V1.0.0.2`, and `runs.checkpoints`
  start-time indexes). Text searches use parameterized SQL containing only supplied filters, planned afresh per call;
  both raw and JSON-escaped prefilters retain the exact `jsonb_each_text` check, including structured values accepted
  by the current DB validator. Patterns without extractable trigrams and broad matches may still be expensive.
- **`flows`**: Transitive closure (`partitioning_to_flow`) and flow-based queries (`get_flow_partitionings`,
  `get_flow_checkpoints`)
- **`lineage`**: Explicit direct-edge lineage operations (forward-only in versions newer than v0.10.0, with lazy edge backfill if a producer re-declares existing parents; no bulk migration backfill):
    - `partitioning_edges` table (direct parent-child relationships)
    - `link_to_parents` (multi-parent linking with cycle/leaf checks, dual-writing `partitioning_edges` and
      `partitioning_to_flow`)
    - `get_direct_parents`, `get_direct_children` (1-hop navigation over edges)
    - `get_partitioning_lineage_graph` (bounded sub-graph for visualization over edges)
    - `get_partitioning_ancestors` (transitive ancestors traversal over `flows`)
    - `get_partitioning_descendants` (transitive descendants traversal over `flows`)

`flows.partitioning_to_flow` remains authoritative for transitive queries (`ancestors`, `descendants`, flow queries)
and cycle/leaf checks.
