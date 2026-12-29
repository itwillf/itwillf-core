// Spring Boot app: public page, REST API and WebSocket. Serves the built UI from ui/dist.
plugins {
    id("org.springframework.boot")
}

dependencies {
    implementation(project(":core"))
    implementation("tools.jackson.core:jackson-databind")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-websocket")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // The events in their stored form, and samples. No test needs a database.
    testImplementation(project(":store"))
    testImplementation(testFixtures(project(":store")))
}

// Build the React page and package it as static resources, so page, API and
// WebSocket ship in one image and share one origin. With -PskipUi, npm is not
// run and whatever is already in ui/dist is packaged (the Docker build makes it
// in its own Node stage).
val uiDir = rootProject.layout.projectDirectory.dir("ui")
val skipUi = providers.gradleProperty("skipUi").isPresent
val npm = if (System.getProperty("os.name").lowercase().contains("windows")) "npm.cmd" else "npm"

val npmCi by tasks.registering(Exec::class) {
    workingDir = uiDir.asFile
    commandLine(npm, "ci")
    inputs.file(uiDir.file("package-lock.json"))
    outputs.dir(uiDir.dir("node_modules"))
}

val buildUi by tasks.registering(Exec::class) {
    dependsOn(npmCi)
    workingDir = uiDir.asFile
    commandLine(npm, "run", "build")
    inputs.dir(uiDir.dir("src"))
    inputs.dir(uiDir.dir("public"))
    inputs.files(
        uiDir.file("index.html"), uiDir.file("package.json"), uiDir.file("vite.config.ts"))
    outputs.dir(uiDir.dir("dist"))
}

val testUi by tasks.registering(Exec::class) {
    dependsOn(npmCi)
    workingDir = uiDir.asFile
    commandLine(npm, "test")
}

if (!skipUi) {
    tasks.check {
        dependsOn(testUi)
    }
}

tasks.processResources {
    if (!skipUi) {
        dependsOn(buildUi)
    }
    from(uiDir.dir("dist")) {
        into("static")
    }
}
