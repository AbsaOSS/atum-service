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

package za.co.absa.atum.database.runs

import io.circe.parser.parse
import za.co.absa.balta.DBTestSuite

class SearchPartitioningsPerformanceIntegrationTests extends DBTestSuite {

  private def execute(sql: String): Unit = {
    val statement = dbConnection.connection.createStatement()
    try {
      statement.execute(sql)
      ()
    } finally statement.close()
  }

  private def queryLong(sql: String): Long = {
    val statement = dbConnection.connection.createStatement()
    try {
      val rs = statement.executeQuery(sql)
      try {
        assert(rs.next())
        rs.getLong(1)
      } finally rs.close()
    } finally statement.close()
  }

  // Function Scan buffer totals include the stored function's nested queries. Unlike a standalone look-alike query,
  // this detects removal of its indexed prefilter and generic plans that scan a broad key/author candidate set.
  // Count page accesses (hits + reads), not wall-clock time: the check works with both warm and cold shared buffers.
  private def explainWork(arguments: String): (Long, Long) = {
    val statement = dbConnection.connection.createStatement()
    try {
      val rs = statement.executeQuery(
        s"EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) SELECT * FROM runs.search_partitionings($arguments)"
      )
      try {
        assert(rs.next())
        val json = parse(rs.getString(1)).fold(error => fail(error.getMessage), identity)
        val plan = json.hcursor.downArray.downField("Plan")
        val rows = plan.get[Long]("Actual Rows").fold(error => fail(error.getMessage), identity)
        val hits = plan.get[Long]("Shared Hit Blocks").fold(error => fail(error.getMessage), identity)
        val reads = plan.get[Long]("Shared Read Blocks").fold(error => fail(error.getMessage), identity)
        (rows, hits + reads)
      } finally rs.close()
    } finally statement.close()
  }

  test("Actual text searches avoid full-table buffer work for mixed filters in every plan-cache mode") {
    execute(
      """INSERT INTO runs.partitionings (partitioning, created_by)
        |SELECT jsonb_build_object(
        |  'version', 1, 'keys', jsonb_build_array('catalog_path', 'group'),
        |  'keysToValuesMap', jsonb_build_object(
        |    'catalog_path', CASE WHEN n = 10000 THEN 'rare_519_dataset_xyz_ug' ELSE 'other_dataset_' || n END,
        |    'group', 'performance')),
        |  CASE WHEN n = 10000 THEN 'rare_519_author' ELSE 'author_' || (n % 100) END
        |FROM generate_series(1, 20000) AS N(n)""".stripMargin
    )
    execute(
      """INSERT INTO runs.checkpoints (id_checkpoint, fk_partitioning, checkpoint_name, process_start_time, created_by)
        |SELECT gen_random_uuid(), P.id_partitioning, 'performance', '2026-01-11T00:00:00Z'::timestamptz, 'performance'
        |FROM runs.partitionings P CROSS JOIN generate_series(1, 2) AS duplicate""".stripMargin
    )
    execute("SELECT pg_catalog.gin_clean_pending_list('runs.partitionings_keys_to_values_text_trgm_idx'::regclass)")
    execute("SELECT pg_catalog.gin_clean_pending_list('runs.partitionings_keys_to_values_idx'::regclass)")
    execute("ANALYZE runs.partitionings")
    execute("ANALYZE runs.checkpoints")
    // A rolled-back fixture can leave dead pages in the relation file. Estimate live row storage instead, so repeated
    // runs never raise the budget just because the table is bloated (+8 allows for line pointers/alignment).
    val fixtureBlocks = queryLong(
      """SELECT ceil(sum(pg_column_size(P) + 8)::numeric / current_setting('block_size')::integer)::bigint
        |FROM runs.partitionings P""".stripMargin
    )
    assert(
      fixtureBlocks > 128,
      s"Fixture is too small to distinguish an indexed query from a full scan: $fixtureBlocks estimated pages"
    )
    val budget = fixtureBlocks / 2
    val rareText = "i_search_text => 'rare_519_dataset_xyz_ug'"
    val keyNames = "i_keys => '{\"catalog_path\":null}'::jsonb"
    val keyValues = "i_keys => '{\"group\":\"performance\"}'::jsonb"
    val window = "i_from_time => '2026-01-10T00:00:00Z'::timestamptz, i_to_time => '2026-01-20T00:00:00Z'::timestamptz"
    val commonTextAndAuthor = "i_search_text => 'catalog_path', i_author => 'rare_519_author'"
    val scenarios = Seq(
      ("rare text", rareText, 1L),
      ("no matches", "i_search_text => 'absent_519_dataset_xyz'", 0L),
      ("broad key existence + rare text", s"$keyNames, $rareText", 1L),
      ("broad key/value + rare text", s"$keyValues, $rareText", 1L),
      (
        "mixed exact keys + rare text",
        s"i_keys => '{\"catalog_path\":null,\"group\":\"performance\"}'::jsonb, i_exact_keys => TRUE, $rareText",
        1L
      ),
      ("time + rare text", s"$window, $rareText", 1L),
      ("keys + time + rare text", s"$keyNames, $window, $rareText", 1L),
      ("common text + selective author", commonTextAndAuthor, 1L),
      ("keys + time + common text + selective author", s"$keyNames, $window, $commonTextAndAuthor", 1L)
    )

    try {
      Seq("auto", "force_generic_plan", "force_custom_plan").foreach { mode =>
        execute(s"SET plan_cache_mode = $mode")
        // Seed the shared text path with broad requests before checking selective ones, as a pooled connection does.
        // Enough calls to cross PL/pgSQL's custom/generic plan decision threshold.
        (0 until 6).foreach { _ =>
          queryLong(
            """SELECT count(*) FROM runs.search_partitionings(
              |i_search_text => 'catalog_path', i_keys => '{"catalog_path":null}'::jsonb,
              |i_limit => 1000, i_offset => 19995)""".stripMargin
          )
        }
        scenarios.foreach { case (name, arguments, expectedRows) =>
          explainWork(arguments) // Warm statement/function metadata, not a timing-based pass condition.
          val (rows, blocks) = explainWork(arguments)
          assert(rows == expectedRows, s"$name ($mode): expected $expectedRows rows, found $rows")
          assert(
            blocks < budget,
            s"$name ($mode) accessed $blocks shared buffers; budget $budget (< half of $fixtureBlocks fixture pages)"
          )
        }
      }
    } finally execute("RESET plan_cache_mode")
  }
}
