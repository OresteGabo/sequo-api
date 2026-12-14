package dev.orestegabo.sequo_api.database

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "SEQUO_LOCKER_MIGRATION_TEST_URL", matches = ".+")
class RelayLockerAvailabilityMigrationTest {
    @Test
    fun upgradesExistingGridsAndRecognizesLegacyLockersWithoutChangingCustody() {
        val url = requireNotNull(System.getenv("SEQUO_LOCKER_MIGRATION_TEST_URL"))
        require(url.matches(Regex("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/sequo_locker_upgrade_[a-z0-9_]+"))) {
            "Use a fresh disposable loopback database for locker migration verification."
        }
        val dataSource = DriverManagerDataSource(url, "sequo_fixture", "")
        val jdbc = JdbcTemplate(dataSource)
        val previousRelease = Flyway.configure().dataSource(dataSource).target("103").load()
        assertTrue(previousRelease.info().applied().isEmpty())
        previousRelease.migrate()
        jdbc.update("insert into relay_points (id, name, status) values ('old-site', 'Legacy hub', 'ACTIVE')")
        jdbc.update("""
            insert into relay_locker_grids (id, relay_point_id, grid_code, label)
            values ('existing-grid', 'old-site', 'MIGRATED-1', 'Front counter')
        """.trimIndent())
        jdbc.update("""
            insert into relay_lockers (id, relay_point_id, relay_locker_grid_id, locker_code, status, availability_reason)
            values ('old-occupied', 'old-site', 'old-site', 'A01', 'OCCUPIED', 'SYSTEM_OCCUPIED'),
                   ('old-maintenance', 'old-site', 'existing-grid', 'B01', 'MAINTENANCE', 'BROKEN_DOOR')
        """.trimIndent())
        jdbc.update("""
            insert into relay_parcels (id, relay_point_id, locker_id, status)
            values ('stored-parcel', 'old-site', 'old-occupied', 'DEPOSITED')
        """.trimIndent())

        Flyway.configure().dataSource(dataSource).load().migrate()

        assertEquals(2, jdbc.queryForObject("select count(*) from relay_locker_grids where relay_point_id = 'old-site' and active", Int::class.java))
        assertEquals("old-site", jdbc.queryForObject("select relay_point_id from relay_locker_grids where id = 'old-site'", String::class.java))
        assertEquals("MIGRATED-2", jdbc.queryForObject("select grid_code from relay_locker_grids where id = 'old-site'", String::class.java))
        assertEquals("Front counter", jdbc.queryForObject("select label from relay_locker_grids where id = 'existing-grid'", String::class.java))
        assertEquals("BROKEN_DOOR", jdbc.queryForObject("select availability_reason from relay_lockers where id = 'old-maintenance'", String::class.java))
        assertEquals("OCCUPIED", jdbc.queryForObject("select status from relay_lockers where id = 'old-occupied'", String::class.java))
        assertFalse(jdbc.queryForObject("select admin_blocked from relay_lockers where id = 'old-occupied'", Boolean::class.java)!!)
        assertEquals("old-occupied", jdbc.queryForObject("select locker_id from relay_parcels where id = 'stored-parcel' and status = 'DEPOSITED'", String::class.java))
    }
}
