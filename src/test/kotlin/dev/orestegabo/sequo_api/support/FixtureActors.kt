package dev.orestegabo.sequo_api.support

import dev.orestegabo.sequo_api.domain.auth.RoleCode
import org.springframework.jdbc.core.JdbcTemplate

fun JdbcTemplate.ensureActiveFixtureActor(id: String, role: RoleCode) {
    val inserted = update(
        """
        insert into users (id, is_active, provider, status, created_at, updated_at, record_version)
        select ?, true, 'EMAIL', 'ACTIVE', current_timestamp, current_timestamp, 0
        where not exists (select 1 from users where id = ?)
        """.trimIndent(),
        id,
        id,
    )
    if (inserted == 1) update("insert into user_roles (user_id, role_code) values (?, ?)", id, role.name)
}
