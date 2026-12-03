# ADR 03 — Dataset Move & Handoff Integrity: Universal Fileset Hashing vs. Logical DataFrame Hashing

|                         |                                                                                                                                                                   |
|-------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **Status**              | Proposed                                                                                                                                                          |
| **Date**                | 2026-12-03                                                                                                                                                        |
| **Affected components** | Producer conventions (CLI / Python / Spark); optional helper in `agent/`; **zero DDL or REST API changes** in `database/`, `server/`, `model/`, `reader/`         |
| **Related ADRs**        | [ADR 01](01-lineage-capability.md) (lineage & multi-parent linking), [ADR 02](02-consumption-pattern-for-audits.md) (time-windowed audit consumption)             |

This ADR captures the requirements analysis, cost/performance evaluation, database fit (`runs` schema), and algorithmic design for verifying that datasets are not mutated during storage handoffs and "lift and shift" data moves across heterogeneous pipelines.

---

## 1. Context, problem statement, and constraints

### 1.1 The operational problem
Across ingestion and "lift and shift" workflows, datasets frequently move across processes, teams, and storage systems:
- *Process A* exports or writes a dataset (for example a set of CSV files, Parquet part-files, or an Apache Iceberg snapshot) onto a storage medium.
- *Process B* later reads those files—either from the same storage location or after a transfer across mediums/systems (e.g., on-premises Linux/NAS/SFTP/HDFS → cloud object storage such as AWS S3)—and ingests them downstream.

Operators and auditors need deterministic evidence answering:
> *"Did anything mutate on the storage medium between Process A producing the dataset and Process B consuming it (truncation, bit rot, partial upload, missing/extra part-files, tampering, or stale overwrite)?"*

### 1.2 Heterogeneous producer & runtime landscape
A single Spark/Scala-only library cannot cover all producers:
1. **Scala Spark jobs** using [`AtumAgent`](../agent/src/main/scala/za/co/absa/atum/agent/AtumAgent.scala) and [`AtumContext`](../agent/src/main/scala/za/co/absa/atum/agent/AtumContext.scala).
2. **Python Spark (PySpark) jobs** and **non-Spark pipelines** (pure Python scripts, Polars/DuckDB/Arrow jobs, Airflow tasks, RDBMS exports).
3. **Closed-source / unmodifiable upstream systems (*Process A*)**: third-party or legacy applications that simply drop CSV or data files onto a filesystem/landing zone and cannot be modified to embed `AtumAgent` or spin up Spark.

### 1.3 Economic and architectural guardrails
1. **Strict compute budget (~USD 20k/month AWS Glue spend):** Broadly enabling a new integrity check across every daily ingestion pipeline must add **negligible compute overhead (~1%, not +20%–100%)**. Any approach that forces an extra full-table S3 scan, decompression, and per-cell string/regex normalization across wide DataFrames on every Glue run is economically unacceptable.
2. **Cross-medium portability:** Because *Process A* and *Process B* may sit on different storage technologies (local POSIX disk, SFTP, HDFS, S3), we cannot rely solely on cloud-vendor-proprietary object metadata (such as S3 multipart `ETag`s) matching across systems; we must be able to calculate the hash ourselves.
3. **Zero database / API re-architecture:** Elevating "storage medium metadata" (file hashes, file owners, modification timestamps, storage URIs) into dedicated PostgreSQL tables is premature until long-term usage patterns stabilize. The design must work cleanly within the existing `runs` schema and v2 REST API.

### 1.4 Separating two fundamentally different "dataset hash" problems
Design exploration surfaced a critical distinction between two problem classes that are easy to conflate under "whole-dataset hashing":

| Problem class | What stays constant? | What changes? | Right hashing layer |
|---|---|---|---|
| **1. Storage Handoff / Medium Integrity** *(primary target of this ADR)* | Raw file bytes of the emitted dataset files | Storage location, directory path, file listing order, or part-file names | **Physical Fileset Hash (`AFH-v1`)** over raw file bytes |
| **2. Cross-Format Logical Equivalence** *(migration / conversion audits, §6)* | Logical multiset of typed rows and values | File format (CSV → Parquet → Iceberg), compression (Snappy → Zstd), file splits, row/column order | **Logical Multiset Row Hash (`ADH-v1`)** over canonicalized cells |

Applying a **Class 2** logical DataFrame hash to solve **Class 1** storage handoffs pays 10x–50x higher CPU/DPU cost and introduces cross-language type-formatting complexity where none is needed.

---

## 2. Why existing Atum measures (`hashCrc32`) do not solve this

Atum Agent currently provides [`SumOfHashesOfColumn`](../agent/src/main/scala/za/co/absa/atum/agent/model/Measure.scala) (`measureName = "hashCrc32"`), defined as `sum(crc32(col(measuredCol).cast("String")))`, with [`docs/user-guide.md`](../docs/user-guide.md) illustrating multi-column fingerprinting via `concat_ws("|", ...)`. Neither generalizes to universal dataset/move verification:

1. **Requires Spark & Scala `AtumAgent`:** Cannot run around closed-box CSV producers or non-Spark Python/CLI steps.
2. **Extra Spark actions per measure:** [`AtumContext.takeMeasurements`](../agent/src/main/scala/za/co/absa/atum/agent/AtumContext.scala) currently executes a separate `.select(...).collect()` Spark action for each measure (tracked in Issue #98), multiplying S3 reads on uncached DataFrames.
3. **Delimiter & `NULL` collisions:** `concat_ws("|", "a|b", "c") == concat_ws("|", "a", "b|c")`; `concat_ws` skips `NULL`s (`("a", NULL, "b") == ("a", "b", NULL)`); and `crc32(NULL)` evaluates to `NULL`, which `sum(...)` ignores—so 1 all-`NULL` row and 1,000,000 all-`NULL` rows both yield `""`.
4. **32-bit CRC32 weakness & 64-bit `SUM` overflow:** CRC32 is linear over `GF(2)` with 50% birthday collisions around ~77k values, and summing unsigned 32-bit values in signed 64-bit `BIGINT` overflows around `≈ 2.15 × 10^9` rows (wrapping silently in Spark 3, throwing `ArithmeticException` under Spark 4's default `spark.sql.ansi.enabled = true`).
5. **Engine-dependent `.cast("String")`:** Booleans (`true` vs `True`), decimals (`600.00` vs `600` vs `6E+2`), floats (`1.0E7` in JVM vs `10000000.0` in Python; `-0.0` vs `0.0`), and timestamps (formatted in `spark.sql.session.timeZone`) diverge across Spark, Python, and SQL engines.

---

## 3. Decision summary

| # | Decision |
|---|---|
| **D1** | **Hash the physical fileset (`AFH-v1`), not the loaded DataFrame, for routine handoff/move verification.** Compute raw-byte per-file hashes outside DataFrame row processing so ingestion pipelines avoid extra DataFrame scans, decompression, and cell normalization. |
| **D2** | **Adopt a universal two-level `SHA-256` fileset algorithm (`AFH-v1`).** Hash each data file's raw bytes with `SHA-256` (64 lowercase hex chars), sort the hex digests in ASCII byte order (`LC_ALL=C`), join with `\n` (trailing `\n`), and hash that ASCII buffer with `SHA-256`. This is reproducible in 1 line of POSIX `sh`, 3 lines of Python stdlib, or a parallel Hadoop `FileSystem` stream in Spark/Glue. |
| **D3** | **Standardize noise-file filtering and Iceberg manifest resolution.** Ignore hidden/engine marker entries matching `.*` (e.g., `.part-000.crc`, `.tmp`) or `_*` (e.g., `_SUCCESS`, `_temporary`, `_committed_*`). For Apache Iceberg tables, resolve the exact active file set from the snapshot's manifest metadata rather than raw directory globbing. |
| **D4** | **Record fileset hashes as Boundary Checkpoints using a Provided Measure (`measureName = "filesetHash"`, `measuredColumns = []`), not `Partitioning` `AdditionalData` and not a `DataFrame` `AtumMeasure`.** Use [`createCheckpointOnProvidedData`](../agent/src/main/scala/za/co/absa/atum/agent/AtumContext.scala) in Scala or `POST /api/v2/partitionings/{id}/checkpoints` (`measuredByAtumAgent = false`) from Python/CLI/sidecars. Works with **zero DB or server changes** across both single-partitioning and parent-child (`A -> B`) partitioning topologies. |
| **D5** | **Store medium metadata (`fileCount`, `totalBytes`, `minMtime`, `maxMtime`, `storageOwner`, `storageUri`, `spec`) in [`MeasureResultDTO.supportValues`](../model/src/main/scala/za/co/absa/atum/model/dto/MeasureResultDTO.scala)** (and mirror filterable run tags such as `executionID` in `checkpoint_properties`). |
| **D6** | **Reserve Logical Multiset Dataset Hashing (`ADH-v1`, §6) for cross-format migration/conversion validation only.** Do not enable logical row-by-row dataset hashing across routine AWS Glue ingestion jobs. |

---

## 4. Mechanics of the chosen approach

### 4.1 `AFH-v1` (Atum Fileset Hash v1) specification

Given a dataset stored as `M ≥ 0` regular data files `{f_1, ..., f_M}`:

1. **File selection:**
   - Include all regular data files belonging to the dataset.
   - Exclude any file or directory whose basename starts with `.` (hidden/CRC/temp files such as `.part-00000.crc`, `.DS_Store`) or `_` (Hadoop/Spark commit markers such as `_SUCCESS`, `_temporary`, `_committed_*`, `_started_*`).
   - *Apache Iceberg rule:* Never list `data/*.parquet` from the filesystem, because Iceberg directories retain historical snapshot files and v2 positional/equality delete files. Always enumerate the exact data and delete files referenced by the target Iceberg `snapshot-id` manifest list.
2. **Per-file digest:**
   - For each file `f_i`, stream its raw bytes through `SHA-256` and format as a 64-character **lowercase** hexadecimal ASCII string `h_i`.
   - *(Note: a 0-byte empty file has `h_i = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"`.)*
3. **Commutative, rename-invariant combination:**
   - Sort `[h_1, ..., h_M]` lexicographically by ASCII byte value (`LC_ALL=C`) into `[h_(1), ..., h_(M)]`.
   - Construct the manifest byte sequence `B`:
     - If `M = 0`: `B` is the empty byte sequence (`""`).
     - If `M ≥ 1`: `B = ASCII(h_(1) || "\n" || h_(2) || "\n" || ... || h_(M) || "\n")`.
   - Compute the final 64-character lowercase hex digest:
     `FilesetHash = sha256_hex(B)`

#### Key mathematical & operational properties
- **Order-invariant:** Independent of S3 `ListObjectsV2`, HDFS, or OS `readdir` enumeration order.
- **Path- & rename-invariant:** Moving `/landing/tmp_export_1.csv` to `s3://raw-zone/customers/part-0001.csv` preserves the exact same `FilesetHash`.
- **Empty & duplicate file accuracy (verified test vectors):**
  - `0` files → `SHA-256("")` = `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`
  - `1` empty 0-byte file → `SHA-256("e3b0c442...\n")` = `38acb15d02d5ac0f2a2789602e9df950c380d2799b4bdb59394e4eeabdd3a662`
  - `2` empty 0-byte files (or any duplicated part-file) → `2` lines in `B` = `27163ab962d0833a026fc2af5143528164484f2fbec3a7d90e53a82a960a839c` (never cancels out, unlike `XOR`).
- **Transport caveat:** Because `AFH-v1` hashes raw bytes, transfers must use binary mode (an SFTP ASCII-mode transfer that rewrites `\r\n` → `\n` or re-compresses `.csv` → `.csv.gz` mutates the physical bytes and will intentionally change `AFH-v1`; if mid-flight gzip compression is expected, producers/consumers must explicitly agree on an uncompressed stream variant `AFH-v1-gunzip`).

---

### 4.2 Reference implementations across environments

#### 1. Closed-box producer sidecar / POSIX shell (zero dependencies)
When *Process A* is an unmodifiable third-party product writing CSVs to a Linux directory, a lightweight post-export wrapper computes `AFH-v1` and posts the checkpoint via `curl`:

```bash
FILESET_HASH=$(
  find /landing/export_dir -maxdepth 1 -type f ! -name '.*' ! -name '_*' -exec sha256sum {} + \
    | awk '{print tolower($1)}' \
    | LC_ALL=C sort \
    | sha256sum \
    | awk '{print $1}'
)
```
*(Note: when `find` matches 0 files, `sha256sum` receives empty stdin and outputs `e3b0c442...`, matching the `M = 0` rule.)*

#### 2. Pure Python 3.11+ stdlib (`O(1)` memory, zero `pip` packages)
```python
import hashlib
from pathlib import Path

def compute_afh_v1(directory: Path) -> tuple[str, int, int]:
    files = [
        p for p in directory.iterdir()
        if p.is_file() and not p.name.startswith((".", "_"))
    ]
    per_file_hashes = []
    total_bytes = 0
    for p in files:
        total_bytes += p.stat().st_size
        with p.open("rb") as f:
            per_file_hashes.append(hashlib.file_digest(f, "sha256").hexdigest().lower())

    per_file_hashes.sort()
    manifest = "".join(f"{h}\n" for h in per_file_hashes).encode("ascii")
    return hashlib.sha256(manifest).hexdigest(), len(files), total_bytes
```

#### 3. AWS Glue / Apache Spark (parallel raw-byte stream, zero DataFrame overhead)
Instead of reading a `DataFrame` (which decompresses, parses rows, and allocates Catalyst columns), distribute the Hadoop `Path` strings across Spark executors and stream raw bytes through JDK's hardware-accelerated `SHA-256` (`SHA-NI` intrinsics on x86_64/Graviton run at ~1.5–2.5 GB/s per vCPU):

```scala
// Sketch: parallel S3/HDFS raw-byte file hashing on Spark executors (no DataFrame scan)
val fileStatuses = fs.listStatus(rootPath).filter { st =>
  val name = st.getPath.getName
  st.isFile && !name.startsWith(".") && !name.startsWith("_")
}
val pathsAndSizes = fileStatuses.map(st => (st.getPath.toUri.toString, st.getLen)).toSeq

val perFileHashes: Array[String] =
  if (pathsAndSizes.isEmpty) Array.empty
  else spark.sparkContext
    .parallelize(pathsAndSizes.map(_._1), math.min(pathsAndSizes.size, 200))
    .map { uriStr =>
      val p = new org.apache.hadoop.fs.Path(uriStr)
      val stream = p.getFileSystem(hadoopConfBroadcast.value.value).open(p)
      try {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = new Array[Byte](1024 * 1024) // 1 MiB buffer
        var read = stream.read(buf)
        while (read != -1) {
          md.update(buf, 0, read)
          read = stream.read(buf)
        }
        md.digest().map("%02x".format(_)).mkString
      } finally stream.close()
    }
    .collect()
    .sorted

val manifestBytes =
  if (perFileHashes.isEmpty) Array.emptyByteArray
  else perFileHashes.mkString("", "\n", "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII)

val filesetHash = java.security.MessageDigest.getInstance("SHA-256")
  .digest(manifestBytes).map("%02x".format(_)).mkString
```

**AWS Glue Cost Impact:**
At AWS Glue standard pricing (**USD 0.44 / DPU-hour**; 10 G.1X workers = USD 4.40/hr = USD 0.00122/sec), streaming **100 GB** from S3 at ~500 MB/s per worker takes **~20 seconds ≈ USD 0.024 per run**. Across a ~USD 20k/month Glue environment, raw-byte streaming adds roughly **0.5%–1.5%** compute overhead, compared to **+20%–100%** for full DataFrame row canonicalization.

---

### 4.3 Persistence in Atum (`runs` schema & REST v2)

```mermaid
sequenceDiagram
    participant PA as "Process A (or Export Watcher)"
    participant Storage as "Storage Medium(s) (NAS / SFTP / S3)"
    participant PB as "Process B (Glue / Python Ingest)"
    participant Server as "Atum Server (REST v2 -> runs)"

    PA->>Storage: "Write CSV / Parquet files"
    PA->>PA: "Compute AFH-v1 over emitted files"
    PA->>Server: "POST .../checkpoints ('files_emitted', filesetHash)"
    Note over Storage: "Potential transfer or mutation window"
    PB->>Storage: "Stream raw files -> compute AFH-v1"
    PB->>Server: "POST .../checkpoints ('files_received', filesetHash)"
    PB->>Storage: "Load DataFrame & run standard ETL checkpoints"
```

#### Checkpoint JSON contract (`POST /api/v2/partitionings/{id}/checkpoints`)
Both `runs.measurements.measurement_value` (`JSONB`) and [`MeasureResultDTO`](../model/src/main/scala/za/co/absa/atum/model/dto/MeasureResultDTO.scala) already support `mainValue` + `supportValues` natively:

```json
{
  "id": "d290f1ee-6c54-4b01-90e6-d701748f0851",
  "name": "files_received",
  "author": "glue-customer-ingest",
  "measuredByAtumAgent": false,
  "processStartTime": "2026-12-03T11:00:00Z",
  "processEndTime": "2026-12-03T11:00:04Z",
  "measurements": [
    {
      "measure": {
        "measureName": "filesetHash",
        "measuredColumns": []
      },
      "result": {
        "mainValue": {
          "value": "8f3a91c04e2b7718a9d1e4c00918ab3271f0e81934b120987c65a43210fedcba",
          "valueType": "String"
        },
        "supportValues": {
          "spec": { "value": "AFH-v1", "valueType": "String" },
          "fileCount": { "value": "12", "valueType": "Long" },
          "totalBytes": { "value": "482910442", "valueType": "Long" },
          "minModifiedEpochMs": { "value": "1796295580000", "valueType": "Long" },
          "maxModifiedEpochMs": { "value": "1796295598000", "valueType": "Long" },
          "storageUri": { "value": "s3://landing-bucket/customers/2026-12-03/", "valueType": "String" }
        }
      }
    }
  ],
  "properties": {
    "executionID": "job_run_9941"
  }
}
```

#### Why modeling this as a Provided Measure (`UnknownMeasure`) fits Atum's domain
A valid conceptual concern is that `filesetHash`, `totalBytes`, `minModifiedEpochMs`, and `storageOwner` describe the **storage medium**, whereas `AtumMeasure`s (`count`, `sum`, `hashCrc32`) describe **dataset contents**.

In [`Measure.scala`](../agent/src/main/scala/za/co/absa/atum/agent/model/Measure.scala), Atum already splits `sealed trait Measure` into two branches:
1. **`AtumMeasure extends Measure with MeasurementProcessor`**: Spark `DataFrame => MeasureResult` computations registered via `AtumContext.addMeasure`.
2. **`UnknownMeasure`**: External or medium-level control figures supplied via [`AtumContext.createCheckpointOnProvidedData`](../agent/src/main/scala/za/co/absa/atum/agent/AtumContext.scala) (demonstrated in [`README.md`](../README.md) with `"recordsInSourceFile"` from a source file trailer).

Keeping `filesetHash` strictly as a **boundary / provided measure** (never an `AtumMeasure` bound to a `DataFrame`) preserves clean separation:
- In-memory `DataFrame`s (after joins/filters) have no physical files, so `df.createCheckpoint(...)` never attempts to run `filesetHash`.
- When [`AtumAgent.getOrCreateAtumContext`](../agent/src/main/scala/za/co/absa/atum/agent/AtumAgent.scala) reloads measure definitions from `runs.measure_definitions` on an existing partitioning, [`MeasuresBuilder.mapToMeasures`](../agent/src/main/scala/za/co/absa/atum/agent/model/MeasuresBuilder.scala) ignores unknown measure names (emitting only a benign `WARN` log) rather than failing.
- Both single-partitioning handoffs (`"files_emitted"` → `"files_received"` on `P`) and linked multi-partitioning handoffs (`Partitioning A` → `Partitioning B` via [ADR 01](01-lineage-capability.md)) work identically and are queryable in a single paginated flow call ([ADR 02](02-consumption-pattern-for-audits.md)).

*(Note: in Scala `AtumAgent`, [`MeasureResult`](../agent/src/main/scala/za/co/absa/atum/agent/model/MeasureResult.scala) and [`MeasurementBuilder`](../agent/src/main/scala/za/co/absa/atum/agent/model/MeasurementBuilder.scala) currently populate `MeasureResultDTO` with `supportValues = Map.empty`; adding an optional `supportValues` map parameter to `MeasureResult` is a small, backward-compatible agent-only enhancement when `AtumAgent` callers also wish to attach `fileCount`/`totalBytes`.)*

---

## 5. Alternatives considered and why they were rejected or deferred

| Alternative | Summary | Verdict |
|---|---|---|
| **A. Logical DataFrame Multiset Hash (`ADH-v1`) on every ingestion** | Canonicalize all columns/types, frame with netstrings, `SHA-256` per row, sum 4x64-bit lanes `mod 2^64`. | **Deferred to cross-format validation (§6).** Too expensive (+20%–100% Glue DPU cost) and complex for routine same-file storage handoffs. |
| **B. Cloud / storage metadata checksums (`S3 ETag`, `CRC64NVME`, `HDFS getFileChecksum`)** | Hash object-store metadata via `ListObjectsV2` / `HeadObject` with zero byte reads. | **Rejected as universal spec.** Breaks across storage mediums (on-prem NAS/SFTP → S3 multipart `ETag` depends on part size) and relies on storage-provider metadata rather than independent byte verification. |
| **C. Combine per-file hashes with `XOR` or modular `SUM`** | Combine `h_1, ..., h_M` arithmetically instead of sorting. | **Rejected for filesets.** `XOR` cancels duplicate files (`h ⊕ h = 0`). Unlike billion-row tables, sorting `≤ 50,000` file hashes takes milliseconds in KB of RAM and works in POSIX `sort`. |
| **D. Store in `Partitioning` `AdditionalData` (1 or 2 Partitionings)** | Save `filesetHash`, `mtime`, `owner` in `runs.additional_data`. | **Rejected.** Overwrites on same partitioning; exposes no timestamps; loses retry history; causes `N + 1` audit queries (details in §5.1). |
| **E. Checkpoint with *only* `checkpoint_properties` (`measurements = []`)** | Put `filesetHash` and file metadata into `runs.checkpoint_properties` with zero measurements. | **Rejected (breaks DB reads).** All checkpoint read functions `INNER JOIN runs.measurements`—empty-measurement checkpoints disappear / return `404` (§5.2). |
| **F. Dedicated `runs.medium_snapshots` DB schema/table** | Add first-class tables and REST endpoints for physical medium observations. | **Deferred.** Cleanest long-term ontology, but premature before proving recurring demand across pipelines. |

### 5.1 Deep dive: Why `Partitioning` `AdditionalData` fails (even with `Parent A -> Child B`)
Storing medium attributes in `runs.additional_data` is tempting because `AdditionalData` represents "metadata about a dataset". Inspection of `database/` and `model/` revealed four concrete blockers:

1. **Single-partitioning overwrite into an unreadable history table:** [`V0.2.0.18__alter_additional_data.ddl`](../database/src/main/postgres/runs/V0.2.0.18__alter_additional_data.ddl) enforces `UNIQUE (fk_partitioning, ad_name)`. When *Process B* writes `filesetHash` on the same partitioning as *Process A*, [`runs.create_or_update_additional_data`](../database/src/main/postgres/runs/V0.2.0.20__create_or_update_additional_data.sql) overwrites *Process A*'s value and moves the prior row into [`runs.additional_data_history`](../database/src/main/postgres/runs/V0.2.0.17__additional_data_history.ddl)—for which **no SQL read function or REST endpoint exists** in `atum-server`.
2. **Splitting into `Parent A -> Child B` still loses retries and daily runs:** While `POST /api/v2/partitionings` never copies `AdditionalData` from parent to child ([ADR 01](01-lineage-capability.md) D6), if *Process B* fails on a half-written landing directory (`hash = X`) and retries 10 minutes later (`hash = Y`), `Partitioning B`'s `X` is overwritten. Worse, pipelines that model a dataset with static partitioning keys (tracking daily runs via Checkpoints and `process_start_time`) overwrite the previous day's `AdditionalData` on every run.
3. **No timestamps exposed in v2 DTOs:** [`AdditionalDataItemV2DTO`](../model/src/main/scala/za/co/absa/atum/model/dto/AdditionalDataItemV2DTO.scala) contains only `(key, value, author)`—`created_at` is omitted, making it impossible for auditors to prove *when* the medium was checked.
4. **`N + 1` audit queries & artificial partitionings:** Flow checkpoint queries (`GET /api/v2/flows/{flowId}/checkpoints`, [ADR 02](02-consumption-pattern-for-audits.md)) do not return `AdditionalData`, forcing a separate HTTP `GET` per partitioning, and black-box *Process A* watchers would be forced to mint synthetic upstream partitionings solely to avoid key collisions.

### 5.2 Deep dive: Why Checkpoints with `measurements = []` and only `checkpoint_properties` fail
[`runs.get_partitioning_checkpoints`](../database/src/main/postgres/runs/V0.8.0.2__get_partitioning_checkpoints.sql), [`flows.get_flow_checkpoints`](../database/src/main/postgres/flows/V0.8.0.1__get_flow_checkpoints.sql), and [`runs.get_partitioning_checkpoint_v2`](../database/src/main/postgres/runs/V0.2.0.25__get_partitioning_checkpoint_v2.sql) all execute:

```sql
FROM runs.checkpoints C
INNER JOIN runs.measurements M ON C.id_checkpoint = M.fk_checkpoint
INNER JOIN runs.measure_definitions MD ON M.fk_measure_definition = MD.id_measure_definition
```

A checkpoint written with `measurements = []` produces zero joined rows—vanishing from paginated checkpoint queries and returning status `42` (`404 Checkpoint not found`) on single-checkpoint lookup.

---

## 6. Reference specification for cross-format logical dataset hashing (`ADH-v1`, opt-in / deferred)

When a migration or audit *specifically* requires proving that **logical dataset contents** did not change across **different storage formats or engines** (e.g., Mainframe/RDBMS CSV export → PySpark Parquet → compacted Scala Spark Iceberg table, where physical bytes intentionally differ), `AFH-v1` does not apply. For those targeted gates, the following zero-shuffle **Atum Dataset Hash v1 (`ADH-v1`)** design should be used (`measureName = "datasetHash"`, or `"datasetHashText"` for untyped CSV string-coerced mode):

```mermaid
flowchart LR
    S1["1. Sort Columns by lowercase(name)"] --> S2["2. Canonicalize Logical Types"]
    S2 --> S3["3. Tagged Netstring Row Framing"]
    S3 --> S4["4. Row SHA-256 -> 4x uint64 Lanes"]
    S4 --> S5["5. Sum mod 2^64 + Final SHA-256"]
```

1. **Canonical column order:** Select `measuredColumns` (or all columns if `[]`), normalize names with `lowercase`, and order lexicographically by UTF-8 bytes so `SELECT b, a` and `SELECT a, b` match without shuffling data (compile-time metadata step on the driver).
2. **Cross-engine type canonicalization:**
   - `NULL` → `N;` (distinct from empty string `""` → `S0:;`).
   - `BOOLEAN` → `B1:1;` / `B1:0;`.
   - Exact numbers (`TINYINT`/`SMALLINT`/`INT`/`BIGINT`/`DECIMAL`) → tag `D`, plain base-10 ASCII with trailing fractional zeros and trailing dot stripped, `-0` / `0.00` → `"0"` (in Python: `format(d, 'f')` + strip, avoiding `Decimal.normalize()` scientific notation `"6E+2"`; in SQL/Spark: `regexp_replace` without UDFs).
   - Binary floats (`FLOAT`/`DOUBLE`) → tag `F`, `-0.0` → `+0.0`, canonical `NaN`/`±Infinity`, big-endian IEEE-754 binary64 (avoiding JVM `1.0E7` vs Python `10000000.0` formatting differences).
   - `DATE` → tag `E`, ISO-8601 `YYYY-MM-DD`; `TIMESTAMPTZ` → tag `T`, integer **epoch microseconds** (`unix_micros`, 100% immune to `spark.sql.session.timeZone`); `TIMESTAMP_NTZ` → tag `L`, wall-clock UTC epoch microseconds.
   - `STRING` → tag `S` (raw UTF-8 bytes); `BINARY` → tag `X` (raw bytes); recursive rules for `ARRAY` (ordered), `MAP` (sorted by framed key bytes), and `STRUCT` (sorted by `lowercase(field_name)`).
3. **Collision-free Tagged Netstring row framing:** Encode every non-null cell as `<tag><ascii_byte_len>:<payload_bytes>;` and concatenate across columns. Prefix-free framing guarantees mathematical injectivity with **zero character escaping** and `O(1)` `octet_length` lookup.
4. **Zero-shuffle homomorphic accumulation (`(Z / 2^64 Z)^4`):**
   - Split each row's 32-byte `SHA-256` digest into four big-endian unsigned 64-bit lanes `(u_0, u_1, u_2, u_3)` and sum each lane `mod 2^64` alongside `rowCount` `N`.
   - *Why not global sort:* Avoids `O(N log N)` cluster shuffle and cross-engine Unicode/NULL sort collation mismatches.
   - *Why not `XOR`:* `XOR` cancels any row duplicated an even number of times (`x ⊕ x = 0`), even when `rowCount` is preserved (`[A, A, B]` vs `[C, C, B]`).
   - *Cross-engine ring homomorphism:* Native wrapping `uint64` addition in Python/Rust/C produces the **exact same 64-bit lanes** as Spark 3/4 ANSI-safe `SUM(CAST(conv(substr(hex, ...), 16, 10) AS DECIMAL(38, 0)))` reduced `mod 2^64` once on the driver (overflow-safe up to `5.4 × 10^18` rows, 100% Catalyst Whole-Stage CodeGen, Spark Connect compatible, zero UDFs).
5. **Finalizer & group subtraction:** Hash `("ADH-v1\0" || BE64(rowCount) || BE64(L0..L3))` with `SHA-256` for `mainValue`, and store `rowCount`, `columnCount`, `schemaHash`, and raw `lanes` in `supportValues` (enabling `O(1)` rollup across daily sub-partitionings and `O(|Δ|)` incremental Iceberg snapshot verification via modular subtraction).

---

## 7. Consequences and potential future work

### Positive
- **Negligible cloud compute impact:** Raw-byte fileset streaming (`AFH-v1`) avoids DataFrame parsing/re-scanning and adds ~1% overhead on AWS Glue rather than doubling job costs.
- **Universal adoption from day one:** Any producer—from a legacy Linux shell script next to a closed-source CSV generator to Python lambdas and Scala Spark jobs—can compute identical `AFH-v1` digests without installing custom runtimes.
- **Zero DB or server deployment coupling:** Works immediately against existing Atum Server v2 and PostgreSQL `runs` installations, preserving full retry history, timestamps, and single-query flow auditability ([ADR 02](02-consumption-pattern-for-audits.md)).

### Trade-offs & caveats
- **Byte-level sensitivity:** `AFH-v1` intentionally detects *any* byte change—meaning benign physical rewrites (CRLF ↔ LF line-ending conversion, gzip re-compression, Parquet file compaction) will report a mismatch unless `ADH-v1` (§6) or `AFH-v1-gunzip` is used.
- **Benign `MeasuresBuilder` warning on shared partitionings:** When an `AtumContext` loads a partitioning that already has `measure_name = 'filesetHash'` in `runs.measure_definitions`, [`MeasuresBuilder`](../agent/src/main/scala/za/co/absa/atum/agent/model/MeasuresBuilder.scala) logs a `WARN` (`Measure not supported or unknown: MeasureDTO(filesetHash,List())`) and skips it during `df.createCheckpoint`.
- **Same-storage zero-I/O shortcut omitted by default:** When *Process A* and *Process B* are guaranteed to stay on the same S3 bucket, hashing S3 checksum/ETag metadata (`ListObjectsV2`) could avoid reading bytes altogether; teams may use a separate `measureName = "s3MetadataHash"` where appropriate, while `filesetHash` (`AFH-v1`) remains the portable cross-system standard.

### Potential future improvements
1. **Agent `supportValues` & `FilesetHasher` utility:** Extend `agent`'s [`MeasureResult`](../agent/src/main/scala/za/co/absa/atum/agent/model/MeasureResult.scala) to accept optional `supportValues`, silence the `MeasuresBuilder` warning for known provided-only measure names, and ship a small Hadoop `FileSystem` helper on `AtumContext` for one-call `AFH-v1` checkpointing in Spark/Glue.
2. **Single-pass `AtumContext` aggregation (Issue #98):** Coalesce non-distinct `AtumMeasure`s in [`AtumContext.takeMeasurements`](../agent/src/main/scala/za/co/absa/atum/agent/AtumContext.scala) into one `df.select(...)` job, which will also reduce the cost of opt-in `ADH-v1` (§6) when combined with `count`/`sum`.
3. **First-class medium/artifact snapshots (if demand grows):** If pipelines begin tracking rich storage provenance (file ACLs/owners, storage-class transitions, encryption KMS keys, multi-location replicas) independent of control measurements, introduce a dedicated `runs` medium-evidence model or `LEFT JOIN` checkpoint properties in a future milestone.
