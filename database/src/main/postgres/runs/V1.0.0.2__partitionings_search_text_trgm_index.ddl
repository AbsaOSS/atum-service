/*
 * Copyright 2021 ABSA Group Limited
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

-- Supports the case-insensitive substring search (i_search_text) of runs.search_partitionings without scanning and
-- decomposing every partitioning: a trigram GIN index over the serialized keysToValuesMap serves
-- ILIKE '%text%' as a cheap candidate prefilter (the exact key-name/value check stays in the function).
-- The expression must stay identical to the one used in runs.search_partitionings, otherwise the index is not used.
-- Patterns with no extractable trigrams (e.g. short or punctuation-only literals) may still require a full scan.
-- Requires the pg_trgm extension from V1.0.0.1.
--
-- Built CONCURRENTLY so writes to runs.partitionings are not blocked. This file must contain only this statement:
-- Flyway then runs it outside of a transaction, which CONCURRENTLY requires.
-- If the build fails, it leaves an INVALID index behind; drop it
-- (DROP INDEX CONCURRENTLY runs.partitionings_keys_to_values_text_trgm_idx) and re-run the migration.
CREATE INDEX CONCURRENTLY partitionings_keys_to_values_text_trgm_idx ON runs.partitionings
    USING gin (((partitioning -> 'keysToValuesMap')::text) gin_trgm_ops);
