# Build from the repository root: docker build -f deploy/scanner.Dockerfile .

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN ./gradlew :scanner:bootJar --no-daemon

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/scanner/build/libs/scanner-*.jar app.jar
EXPOSE 8081
# 60% of the memory for the heap; the rest is for what Java keeps outside it, and for the system.
# The serial collector takes the least CPU, which is what this machine is short of.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-XX:+UseSerialGC", "-jar", "/app/app.jar"]
