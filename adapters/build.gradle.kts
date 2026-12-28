// Exchange collectors (Binance, Bybit), one subpackage per exchange.
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":core"))
    implementation("tools.jackson.core:jackson-core")

    // The root build adds the BOM to main and test only.
    testFixturesImplementation(platform(SpringBootPlugin.BOM_COORDINATES))
    testFixturesApi("org.junit.jupiter:junit-jupiter")
    testFixturesImplementation("org.eclipse.jetty.websocket:jetty-websocket-jetty-server")
    testFixturesImplementation("tools.jackson.core:jackson-core")
}
