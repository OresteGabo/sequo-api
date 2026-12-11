package dev.orestegabo.sequo_api.support

internal fun adaptH2V70(sql: String): String {
    val backfillStart = "-- Do not merge similar names, brands, sizes or seller-specific dishes automatically."
    check(backfillStart in sql && "CROSS JOIN LATERAL unnest" in sql && "md5(key)" in sql) {
        "V70 H2 compatibility expects the original alias and full-name backfill."
    }
    return sql.substringBefore(backfillStart) + """
        CREATE LOCAL TEMPORARY TABLE h2_product_reference_names AS
        SELECT id, name, category, lower(trim(regexp_replace(name, '^\[TEST\] ', ''))) AS alias_term,
            ${h2ProductReferenceName("name")} AS normalized_name
        FROM products;

        CREATE LOCAL TEMPORARY TABLE h2_product_reference_aliases AS
        SELECT p.id AS product_id, min(r.id) AS reference_id
        FROM h2_product_reference_names p
        JOIN catalog_product_references r
          ON locate('|', p.alias_term) = 0
         AND locate('|' || p.alias_term || '|',
             '|' || lower(regexp_replace(trim(r.name || '|' || r.aliases), '\s*\|\s*', '|')) || '|') > 0
        GROUP BY p.id HAVING count(*) = 1;

        UPDATE products p
        SET product_reference_id = (SELECT a.reference_id FROM h2_product_reference_aliases a WHERE a.product_id = p.id)
        WHERE EXISTS (SELECT 1 FROM h2_product_reference_aliases a WHERE a.product_id = p.id);

        CREATE LOCAL TEMPORARY TABLE h2_product_reference_custom AS
        SELECT n.id AS product_id, n.name, n.category, n.normalized_name,
            'ref-custom-' || lower(rawtohex(hash('MD5', stringtoutf8(n.normalized_name)))) AS reference_id
        FROM h2_product_reference_names n JOIN products p ON p.id = n.id
        WHERE p.product_reference_id IS NULL AND length(n.normalized_name) >= 2;

        INSERT INTO catalog_product_references(id, name, category, aliases)
        SELECT c.reference_id, min(c.name), coalesce(min(c.category), 'other'), ''
        FROM h2_product_reference_custom c
        WHERE NOT EXISTS (SELECT 1 FROM catalog_product_references r WHERE r.id = c.reference_id)
        GROUP BY c.normalized_name, c.reference_id;

        UPDATE products p
        SET product_reference_id = (SELECT c.reference_id FROM h2_product_reference_custom c WHERE c.product_id = p.id)
        WHERE p.product_reference_id IS NULL
          AND EXISTS (SELECT 1 FROM h2_product_reference_custom c WHERE c.product_id = p.id);

        DROP TABLE h2_product_reference_custom;
        DROP TABLE h2_product_reference_aliases;
        DROP TABLE h2_product_reference_names;
    """.trimIndent() + "\n"
}

internal fun adaptH2V71(sql: String): String {
    val seedStart = "WITH seeds(id,name,category,aliases,normalized_name) AS (VALUES"
    val resolutionStart = "), resolved AS ("
    val indexStart = "CREATE INDEX idx_catalog_references_essential "
    check(seedStart in sql && resolutionStart in sql && indexStart in sql && "ON CONFLICT (id) DO UPDATE" in sql) {
        "V71 H2 compatibility expects the original essential seed and resolution query."
    }
    val seeds = sql.substringAfter(seedStart).substringBefore(resolutionStart).trim()
    return sql.substringBefore(seedStart) + """
        CREATE LOCAL TEMPORARY TABLE h2_essential_references (
            id VARCHAR(128), name VARCHAR(180), category VARCHAR(128), aliases VARCHAR, normalized_name VARCHAR
        );
        INSERT INTO h2_essential_references(id, name, category, aliases, normalized_name) VALUES
        $seeds;

        MERGE INTO catalog_product_references current_reference
        USING (
            SELECT s.name, s.category, s.aliases,
                coalesce((SELECT r.id FROM catalog_product_references r
                          WHERE ${h2ProductReferenceName("r.name")} = s.normalized_name
                          ORDER BY r.essential DESC, r.id LIMIT 1), s.id) AS reference_id
            FROM h2_essential_references s
        ) resolved
        ON current_reference.id = resolved.reference_id
        WHEN MATCHED THEN UPDATE SET
            essential = TRUE,
            aliases = concat_ws('|', nullif(current_reference.aliases, ''), resolved.aliases)
        WHEN NOT MATCHED THEN INSERT (id, name, category, aliases, essential)
            VALUES (resolved.reference_id, resolved.name, resolved.category, resolved.aliases, TRUE);

        DROP TABLE h2_essential_references;
    """.trimIndent() + "\n" + indexStart + sql.substringAfter(indexStart)
}

// H2 uses Java regular expressions and replaces all matches by default.
private fun h2ProductReferenceName(column: String): String =
    """trim(regexp_replace(translate(replace(replace(lower($column), 'œ', 'oe'), 'æ', 'ae'),
        'àâäáãåçéèêëîïíìôöóòõùûüúÿý', 'aaaaaaceeeeiiiiooooouuuuyy'), '[^\p{L}\p{N}]+', ' '))"""
