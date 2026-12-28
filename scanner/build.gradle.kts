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
