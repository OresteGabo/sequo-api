package dev.orestegabo.sequo_api.support

internal fun adaptH2V72(sql: String): String {
    val seedInsert = "INSERT INTO catalog_product_references(id,name,category,aliases,essential) VALUES"
    val conflictClause = "ON CONFLICT (id) DO NOTHING;"
    val seedStart = sql.indexOf(seedInsert)
    check(seedStart >= 0 && seedStart == sql.lastIndexOf(seedInsert)) { "Expected the V72 reference seed insert." }
    val seedEnd = sql.indexOf(conflictClause, seedStart)
    check(seedEnd > seedStart && seedEnd == sql.lastIndexOf(conflictClause)) { "Expected the V72 seed conflict clause." }
    val seedValues = sql.substring(seedStart + seedInsert.length, seedEnd).trim()

    return sql.replaceRange(
        seedStart,
        seedEnd + conflictClause.length,
        """
        MERGE INTO catalog_product_references AS reference
        USING (VALUES $seedValues) AS seed(id, name, category, aliases, essential)
        ON reference.id = seed.id
        WHEN NOT MATCHED THEN INSERT (id, name, category, aliases, essential)
        VALUES (seed.id, seed.name, seed.category, seed.aliases, seed.essential);
        """.trimIndent(),
    ).replaceV72Fragment(
        "CREATE TEMP TABLE reviewed_essential_links(product_id TEXT,expected_name TEXT,old_reference_id TEXT,new_reference_id TEXT) ON COMMIT DROP;",
        "CREATE LOCAL TEMPORARY TABLE reviewed_essential_links(product_id TEXT,expected_name TEXT,old_reference_id TEXT,new_reference_id TEXT);",
    ).replaceV72Fragment(
        "CREATE TEMP TABLE applied_essential_links ON COMMIT DROP AS",
        "CREATE LOCAL TEMPORARY TABLE applied_essential_links AS",
    ).replaceV72Statement(
        "UPDATE products p SET product_reference_id=",
        """
        MERGE INTO products AS product
        USING applied_essential_links AS link
        ON product.id = link.product_id
        WHEN MATCHED THEN UPDATE SET
            product_reference_id = link.new_reference_id,
            updated_at = CURRENT_TIMESTAMP,
            version = product.version + 1;
        """.trimIndent(),
    ).replaceV72Statement(
        "UPDATE catalog_product_references old SET canonical_reference_id=",
        """
        MERGE INTO catalog_product_references AS legacy
        USING (SELECT DISTINCT old_reference_id, new_reference_id FROM applied_essential_links) AS link
        ON legacy.id = link.old_reference_id
        WHEN MATCHED AND legacy.essential = FALSE AND legacy.canonical_reference_id IS NULL
            AND NOT EXISTS (SELECT 1 FROM products p WHERE p.product_reference_id = legacy.id)
        THEN UPDATE SET canonical_reference_id = link.new_reference_id;
        """.trimIndent(),
    ).replaceV72Statement(
        "WITH legacy_names AS (",
        mergedEssentialAliasesSql,
    )
}

// Split stored aliases on pipes and add each legacy name as a single term.
private val mergedEssentialAliasesSql = """
    CREATE LOCAL TEMPORARY TABLE merged_essential_aliases AS
    WITH RECURSIVE stored_aliases(reference_id, term, remaining) AS (
        SELECT r.id, CAST(NULL AS VARCHAR), COALESCE(r.aliases, '') || '|'
        FROM catalog_product_references r
        WHERE EXISTS (SELECT 1 FROM catalog_product_references old WHERE old.canonical_reference_id = r.id)
        UNION ALL
        SELECT reference_id, TRIM(SUBSTRING(remaining, 1, LOCATE('|', remaining) - 1)),
            SUBSTRING(remaining, LOCATE('|', remaining) + 1)
        FROM stored_aliases
        WHERE remaining <> ''
    ), alias_terms(reference_id, term) AS (
        SELECT reference_id, term FROM stored_aliases
        UNION ALL
        SELECT canonical_reference_id, TRIM(REGEXP_REPLACE(name, '^\[TEST\]\s*', ''))
        FROM catalog_product_references
        WHERE canonical_reference_id IS NOT NULL
    )
    SELECT reference_id, LISTAGG(DISTINCT term, '|') WITHIN GROUP (ORDER BY term) AS terms
    FROM alias_terms WHERE term <> '' GROUP BY reference_id;

    MERGE INTO catalog_product_references AS reference
    USING merged_essential_aliases AS merged
    ON reference.id = merged.reference_id
    WHEN MATCHED THEN UPDATE SET aliases = merged.terms;

    DROP TABLE merged_essential_aliases;
    DROP TABLE applied_essential_links;
    DROP TABLE reviewed_essential_links;
""".trimIndent()

internal fun adaptH2V73(sql: String): String {
    val shorthand = Regex("\\bTIMESTAMPTZ\\b")
    check(shorthand.findAll(sql).count() == 2) { "Expected two V73 timestamp columns." }
    return sql.replace(shorthand, "TIMESTAMP WITH TIME ZONE")
}

private fun String.replaceV72Fragment(original: String, replacement: String): String {
    val start = indexOf(original)
    check(start >= 0 && start == lastIndexOf(original)) { "Expected one V72 SQL fragment: $original" }
    return replaceRange(start, start + original.length, replacement)
}

private fun String.replaceV72Statement(startText: String, replacement: String): String {
    val start = indexOf(startText)
    check(start >= 0 && start == lastIndexOf(startText)) { "Expected one V72 statement starting with $startText" }
    val end = indexOf(';', start)
    check(end >= 0) { "Missing V72 statement terminator for $startText" }
    return replaceRange(start, end + 1, replacement)
}
