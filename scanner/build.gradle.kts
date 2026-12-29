// Spring Boot app: exchange streams, detection, events, Telegram delivery.
plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":adapters"))
    implementation(project(":store"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":adapters")))
    testImplementation(testFixtures(project(":store")))
}

// Stands in for Binance in a load test: docs/load-tests.
// ./gradlew :scanner:loadSource --args='--pairs=3000 --rate=5000 --burst=20000 --minutes=15'
tasks.register<JavaExec>("loadSource") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.itwillf.scanner.load.LoadSource"
}

// Chooses and checks the settings of the detection with Binance's public archive: docs/tuning.
// ./gradlew :scanner:archiveDownload --args='--to=2026-12-27 --days=15 --dir=/tmp/archive'
tasks.register<JavaExec>("archiveDownload") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.itwillf.scanner.archive.ArchiveDownload"
    maxHeapSize = "4g"
}

// ./gradlew :scanner:archiveReplay --args='--dir=/tmp/archive --from=2026-12-13 --to=2026-12-23'
// One core and about 1 GB each, so that several can run at once.
tasks.register<JavaExec>("archiveReplay") {
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "com.itwillf.scanner.archive.ArchiveReplay"
    maxHeapSize = "1g"
    jvmArgs("-XX:+UseSerialGC")
}
