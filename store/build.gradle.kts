// PostgreSQL storage for events and price history, shared by the apps. Plain Java, no Spring.
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":core"))
    implementation("tools.jackson.core:jackson-databind")
    implementation("org.postgresql:postgresql")
    api("com.zaxxer:HikariCP") // Database.open returns its HikariDataSource
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    // The root build adds the BOM to main and test only.
    testFixturesImplementation(platform(SpringBootPlugin.BOM_COORDINATES))
    testFixturesImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}
