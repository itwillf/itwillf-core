// Exchange collectors (Binance, Bybit), one subpackage per exchange.
plugins {
    `java-library`
}

dependencies {
    api(project(":core"))
    implementation("tools.jackson.core:jackson-core")
}
