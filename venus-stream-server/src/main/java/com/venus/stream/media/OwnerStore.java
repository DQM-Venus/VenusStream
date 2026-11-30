package com.venus.stream.media;

import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class OwnerStore {

    private final JdbcTemplate jdbc;

    OwnerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Owner> find() {
        return jdbc.query("SELECT username,password_hash,write_path FROM library_owner WHERE id=1",
                (row, n) -> new Owner(row.getString(1), row.getString(2), row.getString(3)))
                .stream().findFirst();
    }

    boolean create(String username, String passwordHash) {
        return jdbc.update("""
                INSERT INTO library_owner (id, username, password_hash) VALUES (1,?,?)
                ON CONFLICT(id) DO NOTHING
                """, username, passwordHash) == 1;
    }

    void setWritePath(String writePath) {
        jdbc.update("UPDATE library_owner SET write_path=? WHERE id=1", writePath);
    }

    record Owner(String username, String passwordHash, String writePath) {
    }
}
