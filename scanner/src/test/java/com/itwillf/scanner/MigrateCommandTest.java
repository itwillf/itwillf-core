package com.itwillf.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.store.Database;
import com.itwillf.store.testing.TestDatabase;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the command as Fly does, in a process of its own. */
class MigrateCommandTest {

    private record Result(int exitCode, String output) {}

    @TempDir
    private Path directory;

    @Test
    void migratesAndExitsWithoutStartingTheApp() throws Exception {
        String url = emptyDatabase();

        Result result = migrate(url);

        assertEquals(0, result.exitCode, result.output);
        assertEquals("0", query(url, "select count(*) from bar_chunk"));
        assertFalse(result.output.contains("Tomcat"), result.output);
        assertSaysNothingOf(url, result);
    }

    @Test
    void withoutADatabaseThereIsNothingToDo() throws Exception {
        for (String url : new String[] {null, "", " "}) {
            Result result = migrate(url);

            assertEquals(0, result.exitCode, result.output);
            assertTrue(result.output.contains("No DATABASE_URL"), result.output);
        }
    }

    @Test
    void aFailedMigrationFailsTheDeploy() throws Exception {
        String url = emptyDatabase();
        execute(url, "create table bar_chunk (id int)");

        Result result = migrate(url);

        assertNotEquals(0, result.exitCode, result.output);
        assertTrue(result.output.contains("migration failed"), result.output);
        assertSaysNothingOf(url, result);
    }

    @Test
    void aBadUrlFailsWithoutRepeatingIt() throws Exception {
        for (String url : new String[] {"postgresql://me:s3cret word@db/x", "mysql://me:s3cret@db/x",
                "postgresql://me@db:99999/x?password=s3cret"}) {
            Result result = migrate(url);

            assertNotEquals(0, result.exitCode, result.output);
            assertFalse(result.output.contains("s3cret"), result.output);
            assertFalse(result.output.contains("jdbc:postgresql"), result.output);
        }
    }

    private static void assertSaysNothingOf(String url, Result result) {
        URI uri = URI.create(url);
        assertFalse(result.output.contains(uri.getAuthority().split("@")[1]), result.output);
        assertFalse(result.output.contains(uri.getUserInfo()), result.output);
    }

    private Result migrate(String url) throws IOException, InterruptedException {
        Path output = Files.createTempFile(directory, "migrate", ".log");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ScannerApplication.class.getName(), "migrate")
                .redirectErrorStream(true).redirectOutput(output.toFile());
        command.environment().remove("DATABASE_URL");
        if (url != null) {
            command.environment().put("DATABASE_URL", url);
        }
        Process process = command.start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "still running: " + Files.readString(output));
        } finally {
            process.destroyForcibly();
        }
        return new Result(process.exitValue(), Files.readString(output));
    }

    private static String emptyDatabase() throws SQLException {
        String url = TestDatabase.freshUrl();
        execute(url, "drop schema public cascade; create schema public");
        return url;
    }

    private static void execute(String url, String sql) throws SQLException {
        try (var connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String query(String url, String sql) throws SQLException {
        try (var connection = Database.connect(url); var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}
